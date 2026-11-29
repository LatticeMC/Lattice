package com.latticemc.lattice.benchmark.equipment;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.nio.file.Path;
import java.security.ProtectionDomain;
import java.util.jar.JarFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.VarInsnNode;

/** 测试专用 agent；不进入服务端生产 jar，不替换方法实现或改变返回值。 */
public final class LeavesEquipmentCensusAgent {
    private static final String TARGET = "net/minecraft/world/entity/LivingEntity";
    private static final String ATTRIBUTES = "net/minecraft/world/entity/ai/attributes/AttributeMap";
    private static final String HOOK = "com/latticemc/lattice/benchmark/equipment/LeavesEquipmentCensusCollector";

    private LeavesEquipmentCensusAgent() {
    }

    public static void premain(String arguments, Instrumentation instrumentation) throws Exception {
        if (arguments != null && !arguments.isBlank()) {
            throw new IllegalArgumentException("Use -Dlattice.equipmentCensus.output/phase/phaseFile");
        }
        // Paperclip 使用自己的服务端 loader；bootstrap helper 只引用 JDK 类型，避免 loader 分裂。
        ClassFileTransformer transformer = new Transformer();
        Path jar = Path.of(LeavesEquipmentCensusAgent.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path helper = jar.resolveSibling("leaves-equipment-census-helper.jar");
        instrumentation.appendToBootstrapClassLoaderSearch(new JarFile(helper.toFile()));
        LeavesEquipmentCensusCollector.install();
        instrumentation.addTransformer(transformer);
    }

    private static final class Transformer implements ClassFileTransformer {
        @Override
        public byte[] transform(ClassLoader loader, String name, Class<?> redefined,
                                ProtectionDomain domain, byte[] bytes) {
            if (!TARGET.equals(name) && !ATTRIBUTES.equals(name)) return null;
            try {
                if (redefined != null) throw new IllegalStateException("Census supports startup transformation only");
                ClassNode type = new ClassNode(Opcodes.ASM9);
                new ClassReader(bytes).accept(type, 0);
                int detect = 0, collect = 0, attributes = 0;
                for (MethodNode method : type.methods) {
                    if (TARGET.equals(name) && method.name.equals("detectEquipmentUpdates") && method.desc.equals("()V")) {
                        instrument(method, true);
                        detect++;
                    } else if (TARGET.equals(name) && method.name.equals("collectEquipmentChanges") && method.desc.equals("()Ljava/util/Map;")) {
                        instrument(method, false);
                        collect++;
                    } else if (ATTRIBUTES.equals(name) && method.name.equals("getInstance")
                        && method.desc.equals("(Lnet/minecraft/core/Holder;)Lnet/minecraft/world/entity/ai/attributes/AttributeInstance;")) {
                        instrumentAttribute(method);
                        attributes++;
                    }
                }
                if (TARGET.equals(name) ? detect != 1 || collect != 1 : attributes != 1) {
                    throw new IllegalStateException("Unexpected census method counts: " + name + " " + detect + "/" + collect + "/" + attributes);
                }
                // 保留原有 frames；新增异常 handler 的共同局部变量只有 this，无需提前加载 MC 类。
                ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
                type.accept(writer);
                String source = domain == null || domain.getCodeSource() == null ? "unknown" : domain.getCodeSource().getLocation().toString();
                LeavesEquipmentCensusCollector.transformed(name, source);
                return writer.toByteArray();
            } catch (Throwable failure) {
                LeavesEquipmentCensusCollector.transformFailed(failure);
                // JVM 可能忽略 transformer 异常继续原类；collector status 明确 invalid，runner 必须拒收。
                return null;
            }
        }
    }

    private static void instrumentAttribute(MethodNode method) {
        LabelNode start = new LabelNode(), end = new LabelNode(), handler = new LabelNode();
        InsnList entry = new InsnList();
        entry.add(new VarInsnNode(Opcodes.ALOAD, 0));
        entry.add(new VarInsnNode(Opcodes.ALOAD, 1));
        entry.add(call("attributeEnter", "(Ljava/lang/Object;Ljava/lang/Object;)V"));
        entry.add(start);
        method.instructions.insert(entry);
        for (AbstractInsnNode instruction : method.instructions.toArray()) {
            if (instruction.getOpcode() == Opcodes.ARETURN) {
                InsnList exit = new InsnList();
                exit.add(new InsnNode(Opcodes.DUP));
                exit.add(new VarInsnNode(Opcodes.ALOAD, 0));
                exit.add(new InsnNode(Opcodes.SWAP));
                exit.add(call("attributeReturn", "(Ljava/lang/Object;Ljava/lang/Object;)V"));
                method.instructions.insertBefore(instruction, exit);
            }
        }
        method.instructions.add(end);
        method.instructions.add(handler);
        method.instructions.add(new FrameNode(Opcodes.F_FULL, 2,
            new Object[] {ATTRIBUTES, "net/minecraft/core/Holder"}, 1, new Object[] {"java/lang/Throwable"}));
        int throwable = method.maxLocals++;
        method.instructions.add(new VarInsnNode(Opcodes.ASTORE, throwable));
        method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        method.instructions.add(new VarInsnNode(Opcodes.ALOAD, throwable));
        method.instructions.add(call("attributeFailed", "(Ljava/lang/Object;Ljava/lang/Throwable;)V"));
        method.instructions.add(new VarInsnNode(Opcodes.ALOAD, throwable));
        method.instructions.add(new InsnNode(Opcodes.ATHROW));
        method.tryCatchBlocks.add(new TryCatchBlockNode(start, end, handler, null));
    }

    private static void instrument(MethodNode method, boolean detect) {
        LabelNode start = new LabelNode();
        LabelNode end = new LabelNode();
        LabelNode handler = new LabelNode();
        InsnList entry = new InsnList();
        entry.add(new VarInsnNode(Opcodes.ALOAD, 0));
        entry.add(call(detect ? "detectEnter" : "collectEnter", "(Ljava/lang/Object;)V"));
        entry.add(start);
        method.instructions.insert(entry);
        for (AbstractInsnNode instruction : method.instructions.toArray()) {
            if (detect && instruction.getOpcode() == Opcodes.RETURN) {
                InsnList exit = new InsnList();
                exit.add(new VarInsnNode(Opcodes.ALOAD, 0));
                exit.add(new InsnNode(Opcodes.ICONST_0));
                exit.add(call("detectExit", "(Ljava/lang/Object;Z)V"));
                method.instructions.insertBefore(instruction, exit);
            } else if (!detect && instruction.getOpcode() == Opcodes.ARETURN) {
                InsnList exit = new InsnList();
                exit.add(new InsnNode(Opcodes.DUP));
                exit.add(new VarInsnNode(Opcodes.ALOAD, 0));
                exit.add(new InsnNode(Opcodes.SWAP));
                exit.add(call("collectReturn", "(Ljava/lang/Object;Ljava/lang/Object;)V"));
                method.instructions.insertBefore(instruction, exit);
            }
        }
        method.instructions.add(end);
        method.instructions.add(handler);
        method.instructions.add(new FrameNode(Opcodes.F_FULL, 1, new Object[] {TARGET}, 1,
            new Object[] {"java/lang/Throwable"}));
        int throwable = method.maxLocals++;
        method.instructions.add(new VarInsnNode(Opcodes.ASTORE, throwable));
        method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        if (detect) {
            method.instructions.add(new InsnNode(Opcodes.ICONST_1));
            method.instructions.add(call("detectExit", "(Ljava/lang/Object;Z)V"));
        } else {
            method.instructions.add(call("collectFailed", "(Ljava/lang/Object;)V"));
        }
        method.instructions.add(new VarInsnNode(Opcodes.ALOAD, throwable));
        method.instructions.add(new InsnNode(Opcodes.ATHROW));
        method.tryCatchBlocks.add(new TryCatchBlockNode(start, end, handler, null));
    }

    private static MethodInsnNode call(String name, String descriptor) {
        return new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, name, descriptor, false);
    }
}

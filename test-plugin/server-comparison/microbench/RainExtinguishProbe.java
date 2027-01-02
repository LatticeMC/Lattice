package com.latticemc.microbench;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.InsideBlockEffectApplier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.phys.AABB;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import sun.misc.Unsafe;

/** 真实 Entity 入口的局部成本试验。空移动列表及最小晴天世界不代表实服。 */
public final class RainExtinguishProbe {
    private static final int BATCH_SIZE = 1024;
    private static final List<?> NO_MOVEMENT = List.of();
    private static final MethodHandle APPLY;

    static {
        try {
            APPLY = MethodHandles.privateLookupIn(Entity.class, MethodHandles.lookup())
                .findVirtual(Entity.class, "applyEffectsFromBlocks", MethodType.methodType(void.class, List.class));
        } catch (ReflectiveOperationException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    private RainExtinguishProbe() {}

    public static void main(String[] args) throws Throwable {
        if (args.length != 5) throw new IllegalArgumentException("variant scenario warmups samples durationMs");
        String variant = args[0];
        String scenario = args[1];
        if (!variant.equals("baseline") && !variant.equals("candidate")) {
            throw new IllegalArgumentException("Unknown variant " + variant);
        }
        int positiveEvery = switch (scenario) {
            case "dry-none", "control" -> 0;
            case "dry-burning" -> 1;
            case "dry-mixed" -> 64;
            default -> throw new IllegalArgumentException("Unknown scenario " + scenario);
        };
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Unsafe unsafe = unsafe();
        Level level = (Level) unsafe.allocateInstance(dryLevelClass());
        if (level.isRaining() || level.isClientSide()) throw new AssertionError("Expected a dry server Level");
        ProbeEntity[] entities = new ProbeEntity[BATCH_SIZE];
        int[] input = new int[BATCH_SIZE];
        long expected = 0;
        for (int index = 0; index < entities.length; index++) {
            ProbeEntity entity = (ProbeEntity) unsafe.allocateInstance(ProbeEntity.class);
            set(Entity.class, entity, "level", level);
            set(Entity.class, entity, "type", EntityType.PIG);
            set(Entity.class, entity, "insideEffectCollector", new InsideBlockEffectApplier.StepBasedCollector());
            set(Entity.class, entity, "visitedBlocks", new LongOpenHashSet());
            set(Entity.class, entity, "blockPosition", new BlockPos(index & 31, 64, index >>> 5));
            set(Entity.class, entity, "bb",
                new AABB(index & 31, 64, index >>> 5, (index & 31) + 0.9, 65.8, (index >>> 5) + 0.9));
            input[index] = positiveEvery != 0 && index % positiveEvery == 0 ? 80 : -20;
            expected += input[index];
            entities[index] = entity;
        }
        MicroProbeSupport.Batch work = scenario.equals("control")
            ? () -> control(entities, input) : () -> apply(entities, input);
        long actual = work.run();
        if (actual != expected) throw new AssertionError("Unexpected fire state " + actual + " expected " + expected);
        MicroProbeSupport.layout(String.format(java.util.Locale.ROOT,
            "{\"fixture\":\"real Entity.applyEffectsFromBlocks, empty movements, real dry weather short circuit\","
                + "\"entities\":%d,\"positiveEvery\":%d,\"expectedBatchChecksum\":%d,"
                + "\"limitations\":\"single entity class, minimal Level, no chunks or block effects, includes reset and checksum\"}",
            entities.length, positiveEvery, expected));
        MicroProbeSupport.run(variant, scenario, Integer.parseInt(args[2]), Integer.parseInt(args[3]),
            Long.parseLong(args[4]), BATCH_SIZE, work);
        org.apache.logging.log4j.LogManager.shutdown();
    }

    private static long apply(ProbeEntity[] entities, int[] input) throws Throwable {
        long sum = 0;
        for (int index = 0; index < entities.length; index++) {
            Entity entity = entities[index];
            entity.setRemainingFireTicks(input[index]);
            APPLY.invokeExact(entity, NO_MOVEMENT);
            sum += entity.getRemainingFireTicks();
        }
        return sum;
    }

    private static long control(ProbeEntity[] entities, int[] input) {
        long sum = 0;
        for (int index = 0; index < entities.length; index++) {
            Entity entity = entities[index];
            entity.setRemainingFireTicks(input[index]);
            sum += entity.getRemainingFireTicks();
        }
        return sum;
    }

    private static void set(Class<?> owner, Object target, String name, Object value) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static Unsafe unsafe() throws Exception {
        Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (Unsafe) field.get(null);
    }

    private static Class<?> dryLevelClass() throws Exception {
        // 跳过世界构造器，仅提供晴天查询所需的边界。意外调用抽象方法直接失败。
        String name = "com/latticemc/microbench/DryProbeLevel";
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, name, null, Type.getInternalName(Level.class), null);
        Set<String> emitted = new HashSet<>();
        for (Method method : Level.class.getMethods()) {
            if (Modifier.isAbstract(method.getModifiers())) emitUnavailable(writer, method, emitted);
        }
        for (Class<?> parent = Level.class; parent != null; parent = parent.getSuperclass()) {
            for (Method method : parent.getDeclaredMethods()) {
                if (Modifier.isAbstract(method.getModifiers())) emitUnavailable(writer, method, emitted);
            }
        }
        var canHaveWeather = writer.visitMethod(Opcodes.ACC_PUBLIC, "canHaveWeather", "()Z", null, null);
        canHaveWeather.visitCode();
        canHaveWeather.visitInsn(Opcodes.ICONST_1);
        canHaveWeather.visitInsn(Opcodes.IRETURN);
        canHaveWeather.visitMaxs(0, 0);
        canHaveWeather.visitEnd();
        writer.visitEnd();
        return MethodHandles.lookup().defineClass(writer.toByteArray());
    }

    private static void emitUnavailable(ClassWriter writer, Method method, Set<String> emitted) {
        String descriptor = Type.getMethodDescriptor(method);
        if (!emitted.add(method.getName() + descriptor)) return;
        var code = writer.visitMethod(Opcodes.ACC_PUBLIC, method.getName(), descriptor, null, null);
        code.visitCode();
        code.visitTypeInsn(Opcodes.NEW, "java/lang/UnsupportedOperationException");
        code.visitInsn(Opcodes.DUP);
        code.visitLdcInsn("Unexpected micro fixture call " + method.getName());
        code.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/UnsupportedOperationException", "<init>", "(Ljava/lang/String;)V", false);
        code.visitInsn(Opcodes.ATHROW);
        code.visitMaxs(0, 0);
        code.visitEnd();
    }

    public static final class ProbeEntity extends Entity {
        private ProbeEntity() { super(EntityType.PIG, null); }
        @Override protected void defineSynchedData(SynchedEntityData.Builder builder) {}
        @Override protected void readAdditionalSaveData(ValueInput input) {}
        @Override protected void addAdditionalSaveData(ValueOutput output) {}
        @Override public boolean hurtServer(ServerLevel level, DamageSource source, float amount) { return false; }
        @Override public int getTicksFrozen() { return 0; }
        @Override public int getFireImmuneTicks() { return 20; }
    }
}

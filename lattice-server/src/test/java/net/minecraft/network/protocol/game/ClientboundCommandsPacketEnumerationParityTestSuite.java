package net.minecraft.network.protocol.game;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;
import com.mojang.brigadier.tree.RootCommandNode;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;

class ClientboundCommandsPacketEnumerationParityTestSuite {
    @Test
    void enumerateNodesPreservesOriginalBreadthFirstIdsForSharedAndRedirectedNodes() throws Throwable {
        RootCommandNode<Object> root = new RootCommandNode<>();
        CommandNode<Object> alpha = literal("alpha");
        CommandNode<Object> beta = literal("beta");
        CommandNode<Object> shared = literal("shared");
        CommandNode<Object> redirectToRoot = LiteralArgumentBuilder.<Object>literal("redirect").redirect(root).build();
        CommandNode<Object> selfRedirect = new LiteralCommandNode<Object>("self", null, source -> true, null, null, false) {
            @Override
            public CommandNode<Object> getRedirect() {
                return this;
            }
        };

        alpha.addChild(shared);
        beta.addChild(shared);
        root.addChild(alpha);
        root.addChild(beta);
        root.addChild(redirectToRoot);
        root.addChild(selfRedirect);

        Object2IntMap<CommandNode<Object>> expected = enumerateNodesReference(root);
        Object2IntMap<CommandNode<Object>> actual = invokeEnumerateNodes(root);

        assertEquals(6, expected.size());
        assertEquals(expected.size(), actual.size());
        for (Map.Entry<CommandNode<Object>, Integer> entry : expected.entrySet()) {
            assertEquals(entry.getValue().intValue(), actual.getInt(entry.getKey()), () -> "incorrect id for " + entry.getKey().getName());
        }

        ClientboundCommandsPacket.NodeInspector<Object> inspector = new ClientboundCommandsPacket.NodeInspector<>() {
            @Override
            public Identifier suggestionId(ArgumentCommandNode<Object, ?> node) {
                return null;
            }

            @Override
            public boolean isExecutable(CommandNode<Object> node) {
                return false;
            }

            @Override
            public boolean isRestricted(CommandNode<Object> node) {
                return false;
            }
        };
        ByteBuf expectedSource = Unpooled.buffer();
        ByteBuf actualSource = Unpooled.buffer();
        try {
            writeReferencePacket(new FriendlyByteBuf(expectedSource), expected, root);
            ClientboundCommandsPacket.STREAM_CODEC.encode(new FriendlyByteBuf(actualSource), new ClientboundCommandsPacket(root, inspector));
            assertArrayEquals(ByteBufUtil.getBytes(expectedSource), ByteBufUtil.getBytes(actualSource));
        } finally {
            expectedSource.release();
            actualSource.release();
        }
    }

    private static void writeReferencePacket(
        FriendlyByteBuf buffer, Object2IntMap<CommandNode<Object>> ids, RootCommandNode<Object> root
    ) {
        List<CommandNode<Object>> nodes = new ArrayList<>(ids.size());
        for (int id = 0; id < ids.size(); id++) {
            nodes.add(null);
        }
        for (Map.Entry<CommandNode<Object>, Integer> entry : ids.entrySet()) {
            nodes.set(entry.getValue(), entry.getKey());
        }

        buffer.writeVarInt(nodes.size());
        for (CommandNode<Object> node : nodes) {
            int flags = node instanceof RootCommandNode ? 0 : 1;
            if (node.getRedirect() != null) {
                flags |= 8;
            }
            buffer.writeByte(flags);
            buffer.writeVarInt(node.getChildren().size());
            for (CommandNode<Object> child : node.getChildren()) {
                buffer.writeVarInt(ids.getInt(child));
            }
            if (node.getRedirect() != null) {
                buffer.writeVarInt(ids.getInt(node.getRedirect()));
            }
            if (node instanceof LiteralCommandNode<Object> literal) {
                buffer.writeUtf(literal.getLiteral());
            }
        }
        buffer.writeVarInt(ids.getInt(root));
    }

    private static CommandNode<Object> literal(String name) {
        return LiteralArgumentBuilder.<Object>literal(name).build();
    }

    private static Object2IntMap<CommandNode<Object>> enumerateNodesReference(RootCommandNode<Object> rootNode) {
        Object2IntMap<CommandNode<Object>> map = new Object2IntOpenHashMap<>();
        Queue<CommandNode<Object>> queue = new ArrayDeque<>();
        queue.add(rootNode);

        CommandNode<Object> commandNode;
        while ((commandNode = queue.poll()) != null) {
            if (!map.containsKey(commandNode)) {
                map.put(commandNode, map.size());
                queue.addAll(commandNode.getChildren());
                if (commandNode.getRedirect() != null) {
                    queue.add(commandNode.getRedirect());
                }
            }
        }

        return map;
    }

    @SuppressWarnings("unchecked")
    private static Object2IntMap<CommandNode<Object>> invokeEnumerateNodes(RootCommandNode<Object> rootNode) throws Throwable {
        MethodHandle enumerateNodes = MethodHandles.privateLookupIn(ClientboundCommandsPacket.class, MethodHandles.lookup()).findStatic(
            ClientboundCommandsPacket.class, "enumerateNodes", MethodType.methodType(Object2IntMap.class, RootCommandNode.class)
        );
        return (Object2IntMap<CommandNode<Object>>)enumerateNodes.invoke(rootNode);
    }
}

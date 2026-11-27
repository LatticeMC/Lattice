package net.minecraft.network.protocol.game;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.RootCommandNode;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.Queue;
import org.junit.jupiter.api.Test;

class ClientboundCommandsPacketEnumerationParityTestSuite {
    @Test
    void enumerateNodesPreservesOriginalBreadthFirstIdsForSharedAndRedirectedNodes() throws Throwable {
        RootCommandNode<Object> root = new RootCommandNode<>();
        CommandNode<Object> alpha = literal("alpha");
        CommandNode<Object> beta = literal("beta");
        CommandNode<Object> shared = literal("shared");
        CommandNode<Object> redirectToRoot = LiteralArgumentBuilder.<Object>literal("redirect").redirect(root).build();

        alpha.addChild(shared);
        beta.addChild(shared);
        root.addChild(alpha);
        root.addChild(beta);
        root.addChild(redirectToRoot);

        Object2IntMap<CommandNode<Object>> expected = enumerateNodesReference(root);
        Object2IntMap<CommandNode<Object>> actual = invokeEnumerateNodes(root);

        assertEquals(expected.size(), actual.size());
        for (Map.Entry<CommandNode<Object>, Integer> entry : expected.entrySet()) {
            assertEquals(entry.getValue().intValue(), actual.getInt(entry.getKey()), () -> "incorrect id for " + entry.getKey().getName());
        }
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

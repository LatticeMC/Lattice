package net.minecraft.server.level;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.entity.Entity;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.event.entity.EntityRemoveEvent;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import com.destroystokyo.paper.event.server.ServerExceptionEvent;

class GuardEntityTickLambdaParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        if (Bukkit.getServer() == null) {
            CraftServer bukkitServer = mock(CraftServer.class);
            when(bukkitServer.getLogger()).thenReturn(Logger.getLogger(GuardEntityTickLambdaParityTestSuite.class.getName()));
            when(bukkitServer.isPrimaryThread()).thenReturn(true);
            Bukkit.setServer(bukkitServer);
        }
    }

    @Test
    void productionTickCallbackMatchesGuardSuccessAndThrowablePaths() throws Exception {
        for (Throwable failure : new Throwable[] {null, new IllegalStateException("tick failed"), new AssertionError("tick error")}) {
            List<String> actual = new ArrayList<>();
            ServerLevel level = mock(ServerLevel.class);
            Entity entity = mock(Entity.class);
            TickRateManager tickRate = mock(TickRateManager.class);
            ProfilerFiller profiler = mock(ProfilerFiller.class);
            CraftServer server = mock(CraftServer.class);
            PluginManager plugins = mock(PluginManager.class);
            CraftWorld world = mock(CraftWorld.class);
            when(entity.level()).thenReturn(level);
            when(level.getWorld()).thenReturn(world);
            when(world.getName()).thenReturn("test-world");
            when(level.getCraftServer()).thenReturn(server);
            when(server.getPluginManager()).thenReturn(plugins);
            doAnswer(invocation -> {
                actual.add("tick");
                if (failure != null) {
                    throw failure;
                }
                return null;
            }).when(level).tickNonPassenger(entity);
            doAnswer(invocation -> {
                actual.add("midTick");
                return null;
            }).when(level).moonrise$midTickTasks();
            doAnswer(invocation -> {
                actual.add("discard:" + invocation.getArgument(0));
                return null;
            }).when(entity).discard(any(EntityRemoveEvent.Cause.class));
            doAnswer(invocation -> {
                ServerExceptionEvent event = invocation.getArgument(0);
                assertEquals(failure, event.getException().getCause());
                assertTrue(event.getException().getMessage().contains("test-world"));
                actual.add("exceptionEvent");
                return null;
            }).when(plugins).callEvent(any(ServerExceptionEvent.class));

            invokeProductionCallback(level, tickRate, profiler, entity);

            assertEquals(failure == null ? List.of("tick", "midTick")
                : List.of("tick", "exceptionEvent", "discard:DISCARD", "midTick"), actual);
            org.mockito.Mockito.verify(entity).checkDespawn();
            org.mockito.Mockito.verify(profiler, org.mockito.Mockito.times(2)).pop();
        }
    }

    @Test
    void removedFrozenAndMountedEntitiesDoNotEnterTheGuard() throws Exception {
        for (int scenario = 0; scenario < 3; scenario++) {
            ServerLevel level = mock(ServerLevel.class);
            Entity entity = mock(Entity.class);
            TickRateManager tickRate = mock(TickRateManager.class);
            ProfilerFiller profiler = mock(ProfilerFiller.class);
            when(entity.isRemoved()).thenReturn(scenario == 0);
            when(tickRate.isEntityFrozen(entity)).thenReturn(scenario == 1);
            if (scenario == 2) {
                Entity vehicle = mock(Entity.class);
                when(entity.getVehicle()).thenReturn(vehicle);
                when(vehicle.hasPassenger(entity)).thenReturn(true);
            }

            invokeProductionCallback(level, tickRate, profiler, entity);

            org.mockito.Mockito.verify(level, org.mockito.Mockito.never()).tickNonPassenger(any());
            org.mockito.Mockito.verify(level, org.mockito.Mockito.never()).moonrise$midTickTasks();
        }
    }

    private static void invokeProductionCallback(ServerLevel level, TickRateManager tickRate, ProfilerFiller profiler, Entity entity)
        throws Exception {
        ClassNode node = new ClassNode();
        try (InputStream bytecode = ServerLevel.class.getResourceAsStream("ServerLevel.class")) {
            new ClassReader(bytecode).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        }
        String callbackName = null;
        for (var method : node.methods) {
            if (!method.name.startsWith("lambda$tick$")) {
                continue;
            }
            for (var instruction : method.instructions) {
                if (instruction instanceof MethodInsnNode call && call.name.equals("tickNonPassenger")) {
                    callbackName = method.name;
                }
            }
        }
        org.junit.jupiter.api.Assertions.assertNotNull(callbackName, "production entity callback must contain the direct guard");
        for (Method method : ServerLevel.class.getDeclaredMethods()) {
            if (method.getName().equals(callbackName)) {
                method.setAccessible(true);
                Object[] args = new Object[method.getParameterCount()];
                Class<?>[] types = method.getParameterTypes();
                for (int i = 0; i < types.length; i++) {
                    args[i] = types[i] == TickRateManager.class ? tickRate : types[i] == ProfilerFiller.class ? profiler : entity;
                }
                method.invoke(level, args);
                return;
            }
        }
        throw new AssertionError("could not find production entity callback");
    }

    @Test
    void serverLevelInlinesTheExistingGuardSemanticsAtTheEntityTickCallSite() throws IOException {
        String source = Files.readString(findSource());

        assertFalse(source.contains("this.guardEntityTick(this::tickNonPassenger, entity);"));
        assertTrue(source.contains("this.tickNonPassenger(entity);"));
        assertTrue(source.contains("Entity threw exception at %s:%s,%s,%s"));
        assertTrue(source.contains("ServerExceptionEvent"));
        assertTrue(source.contains("entity.discard(org.bukkit.event.entity.EntityRemoveEvent.Cause.DISCARD);"));
        assertTrue(source.contains("this.moonrise$midTickTasks(); // Paper - rewrite chunk system"));
    }

    private static Path findSource() {
        Path current = Path.of("").toAbsolutePath();
        while (current != null) {
            Path source = current.resolve("lattice-server/src/minecraft/java/net/minecraft/server/level/ServerLevel.java");
            if (Files.isRegularFile(source)) {
                return source;
            }
            current = current.getParent();
        }
        throw new AssertionError("could not locate generated ServerLevel.java");
    }
}

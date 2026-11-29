package org.purpurmc.testplugin.activationbench;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import org.geysermc.mcprotocollib.network.event.session.SessionListener;
import org.geysermc.mcprotocollib.network.packet.Packet;
import org.geysermc.mcprotocollib.network.session.ClientNetworkSession;
import org.geysermc.mcprotocollib.protocol.MinecraftProtocol;
import org.geysermc.mcprotocollib.protocol.data.ProtocolState;
import org.geysermc.mcprotocollib.protocol.packet.common.serverbound.ServerboundClientInformationPacket;
import org.geysermc.mcprotocollib.protocol.packet.configuration.clientbound.ClientboundFinishConfigurationPacket;
import org.geysermc.mcprotocollib.protocol.packet.configuration.clientbound.ClientboundSelectKnownPacks;
import org.geysermc.mcprotocollib.protocol.packet.configuration.serverbound.ServerboundFinishConfigurationPacket;
import org.geysermc.mcprotocollib.protocol.packet.configuration.serverbound.ServerboundSelectKnownPacks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ActivationBenchHandshakeTest {
    @TempDir Path directory;

    @Test void configurationWritesPrecedeFinishAckAndPollingNeverWrites() throws Exception {
        Class<?> type = Class.forName(ActivationBenchBotRunner.class.getName() + "$BotState");
        Object config = parseConfig();
        var constructor = type.getDeclaredConstructor(String.class, CountDownLatch.class, config.getClass());
        constructor.setAccessible(true);
        Object state = constructor.newInstance("TestBot", new CountDownLatch(1), config);
        MinecraftProtocol protocol = new MinecraftProtocol("TestBot");
        protocol.setInboundState(ProtocolState.CONFIGURATION);
        protocol.setOutboundState(ProtocolState.CONFIGURATION);
        ClientNetworkSession session = mock(ClientNetworkSession.class);
        when(session.getPacketProtocol()).thenReturn(protocol);
        when(session.isConnected()).thenReturn(true);
        var field = type.getDeclaredField("session");
        field.setAccessible(true);
        field.set(state, session);

        Method await = ActivationBenchBotRunner.class.getDeclaredMethod("awaitGameState", List.class, long.class);
        await.setAccessible(true);
        assertEquals(false, await.invoke(null, List.of(state), 1L));
        verify(session, never()).send(any(Packet.class));

        List<Class<?>> writes = new ArrayList<>();
        doAnswer(call -> {
            assertEquals(ProtocolState.CONFIGURATION, protocol.getOutboundState());
            writes.add(call.getArgument(0).getClass());
            return null;
        }).when(session).send(any(Packet.class));
        doAnswer(call -> { call.getArgument(0, Runnable.class).run(); return null; })
            .when(session).switchInboundState(any(Runnable.class));
        doAnswer(call -> { call.getArgument(0, Runnable.class).run(); return null; })
            .when(session).switchOutboundState(any(Runnable.class));
        Method listenerMethod = type.getDeclaredMethod("listener");
        listenerMethod.setAccessible(true);
        SessionListener listener = (SessionListener) listenerMethod.invoke(state);
        listener.packetReceived(session, mock(ClientboundSelectKnownPacks.class));
        listener.packetReceived(session, mock(ClientboundSelectKnownPacks.class)); // No duplicate replies.
        listener.packetReceived(session, mock(ClientboundFinishConfigurationPacket.class));
        assertEquals(List.of(ServerboundClientInformationPacket.class, ServerboundSelectKnownPacks.class,
            ServerboundFinishConfigurationPacket.class), writes);
        assertEquals(ProtocolState.GAME, protocol.getInboundState());
        assertEquals(ProtocolState.GAME, protocol.getOutboundState());
        assertEquals(true, await.invoke(null, List.of(state), 1L));
        assertEquals(3, writes.size());
    }

    @Test void stopFileIsOptionalAndRequiresANonBlankPath() throws Exception {
        assertNull(field(parseConfig(), "stopFile"));
        Path stopFile = directory.resolve("stop request");
        assertEquals(stopFile, field(parseConfig("--stop-file", stopFile.toString()), "stopFile"));
        for (String[] args : new String[][]{{"--stop-file"}, {"--stop-file", " "}, {"--stop-file", "--bots", "2"}}) {
            InvocationTargetException error = assertThrows(InvocationTargetException.class, () -> parseConfig(args));
            assertInstanceOf(IllegalArgumentException.class, error.getCause());
            assertTrue(error.getCause().getMessage().startsWith("--stop-file"));
        }
    }

    @Test void stopFileEndsHealthyHoldWithoutClaimingRequestedDuration() throws Exception {
        Path stopFile = Files.createFile(directory.resolve("stop"));
        Object config = parseConfig("--stop-file", stopFile.toString(), "--hold-seconds", "3600", "--max-bot-failures", "0");
        ClientNetworkSession session = mock(ClientNetworkSession.class);
        when(session.isConnected()).thenReturn(true);
        Object state = healthyState(config, session);
        Object hold = awaitHold(config, state);
        assertEquals(true, field(hold, "healthy"));
        assertEquals(true, field(hold, "stopRequested"));
        String result = resultJson(config, hold);
        assertTrue(result.contains("\"success\":true"));
        assertTrue(result.contains("\"stopRequested\":true"));
        assertTrue(result.contains("\"heldForRequestedSeconds\":false"));
        verify(session, never()).send(any(Packet.class));
    }

    @Test void stopFileCannotOverrideDisconnectOrPacketFailure() throws Exception {
        Path stopFile = Files.createFile(directory.resolve("stop"));
        Object config = parseConfig("--stop-file", stopFile.toString(), "--hold-seconds", "3600", "--max-bot-failures", "0");
        for (boolean packetFailure : new boolean[]{false, true}) {
            ClientNetworkSession session = mock(ClientNetworkSession.class);
            when(session.isConnected()).thenReturn(packetFailure);
            Object state = healthyState(config, session);
            if (packetFailure) {
                Method recordError = state.getClass().getDeclaredMethod("recordError", String.class);
                recordError.setAccessible(true);
                recordError.invoke(state, "packet failure");
            }
            Object hold = awaitHold(config, state);
            assertEquals(false, field(hold, "healthy"));
            assertEquals(false, field(hold, "stopRequested"));
            assertTrue(resultJson(config, hold).contains("\"success\":false"));
        }
    }

    @Test void stopFileStillRequiresFinalHealthCheckAndLegacyZeroHoldCompletes() throws Exception {
        Path stopFile = Files.createFile(directory.resolve("stop"));
        Object config = parseConfig("--stop-file", stopFile.toString(), "--hold-seconds", "3600", "--max-bot-failures", "0");
        ClientNetworkSession session = mock(ClientNetworkSession.class);
        when(session.isConnected()).thenReturn(true, false);
        Object hold = awaitHold(config, healthyState(config, session));
        assertEquals(false, field(hold, "healthy"));
        assertEquals(true, field(hold, "stopRequested"));
        assertTrue(resultJson(config, hold).contains("\"success\":false"));

        Object legacy = parseConfig("--hold-seconds", "0", "--max-bot-failures", "0");
        when(session.isConnected()).thenReturn(true);
        Object completed = awaitHold(legacy, healthyState(legacy, session));
        assertEquals(true, field(completed, "healthy"));
        assertEquals(false, field(completed, "stopRequested"));
        assertTrue(resultJson(legacy, completed).contains("\"heldForRequestedSeconds\":true"));
    }

    private static Object parseConfig(String... args) throws Exception {
        Class<?> type = Class.forName(ActivationBenchBotRunner.class.getName() + "$Config");
        Method parse = type.getDeclaredMethod("parse", String[].class);
        parse.setAccessible(true);
        return parse.invoke(null, (Object) args);
    }

    private static Object field(Object target, String name) throws Exception {
        var field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static Object healthyState(Object config, ClientNetworkSession session) throws Exception {
        Class<?> type = Class.forName(ActivationBenchBotRunner.class.getName() + "$BotState");
        var constructor = type.getDeclaredConstructor(String.class, CountDownLatch.class, config.getClass());
        constructor.setAccessible(true);
        Object state = constructor.newInstance("TestBot", new CountDownLatch(1), config);
        MinecraftProtocol protocol = new MinecraftProtocol("TestBot");
        protocol.setInboundState(ProtocolState.GAME);
        protocol.setOutboundState(ProtocolState.GAME);
        when(session.getPacketProtocol()).thenReturn(protocol);
        var sessionField = type.getDeclaredField("session");
        sessionField.setAccessible(true);
        sessionField.set(state, session);
        var login = type.getDeclaredField("loginComplete");
        login.setAccessible(true);
        login.setBoolean(state, true);
        Class<?> coordinates = Class.forName(ActivationBenchBotRunner.class.getName() + "$Coordinates");
        var positionConstructor = coordinates.getDeclaredConstructor(double.class, double.class, double.class);
        positionConstructor.setAccessible(true);
        var position = type.getDeclaredField("latestCoordinates");
        position.setAccessible(true);
        position.set(state, positionConstructor.newInstance(0.0, 64.0, 0.0));
        return state;
    }

    private static Object awaitHold(Object config, Object state) throws Exception {
        Method hold = ActivationBenchBotRunner.class.getDeclaredMethod("awaitHold", List.class, config.getClass());
        hold.setAccessible(true);
        return hold.invoke(null, List.of(state), config);
    }

    private static String resultJson(Object config, Object hold) throws Exception {
        Class<?> type = Class.forName(ActivationBenchBotRunner.class.getName() + "$Result");
        var constructor = type.getDeclaredConstructor(boolean.class, String.class, String.class, List.class, List.class,
            boolean.class, boolean.class, boolean.class, boolean.class, boolean.class, boolean.class);
        constructor.setAccessible(true);
        boolean healthy = (boolean) field(hold, "healthy");
        Object result = constructor.newInstance(healthy, "started", "finished", List.of(), List.of(),
            true, true, true, true, healthy, field(hold, "stopRequested"));
        Method toJson = type.getDeclaredMethod("toJson", config.getClass());
        toJson.setAccessible(true);
        return (String) toJson.invoke(result, config);
    }
}

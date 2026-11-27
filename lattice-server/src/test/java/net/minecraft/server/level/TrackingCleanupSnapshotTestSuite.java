package net.minecraft.server.level;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ca.spottedleaf.moonrise.common.list.ReferenceList;
import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.network.ServerPlayerConnection;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class TrackingCleanupSnapshotTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void keepsObserversThatRemainInChunkList() throws Exception {
        Fixture fixture = new Fixture();
        ServerPlayer first = fixture.observe();
        ServerPlayer second = fixture.observe();
        fixture.players.add(first);
        fixture.players.add(second);
        fixture.tick();
        assertEquals(List.of(), fixture.removed);
        assertEquals(2, fixture.seenBy.size());
    }

    @Test
    void snapshotsAllObserversBeforeRemovalCallbacksChangeMembership() throws Exception {
        Fixture fixture = new Fixture();
        ServerPlayer first = fixture.observe();
        ServerPlayer second = fixture.observe();
        fixture.players.add(second);
        doAnswer(call -> {
            ServerPlayer player = call.getArgument(0);
            fixture.removed.add(player);
            fixture.seenBy.removeIf(connection -> connection.getPlayer() == player);
            if (player == first) {
                fixture.players.remove(second);
                fixture.observe(); // A newly tracked player is outside this cleanup snapshot.
            }
            return null;
        }).when(fixture.tracker).removePlayer(any());
        fixture.tick();
        assertEquals(List.of(first, second), fixture.removed);
        assertEquals(1, fixture.seenBy.size());
    }

    @Test
    void removalExceptionStopsFurtherCallbacksWithoutSwallowingIt() throws Exception {
        Fixture fixture = new Fixture();
        ServerPlayer first = fixture.observe();
        fixture.observe();
        RuntimeException failure = new IllegalStateException("removal callback failed");
        doAnswer(call -> {
            fixture.removed.add(call.getArgument(0));
            throw failure;
        }).when(fixture.tracker).removePlayer(any());
        assertSame(failure, assertThrows(RuntimeException.class, fixture::tick));
        assertEquals(List.of(first), fixture.removed);
    }

    private static final class Fixture {
        final ChunkMap.TrackedEntity tracker = mock(ChunkMap.TrackedEntity.class);
        final NearbyPlayers.TrackedChunk chunk = mock(NearbyPlayers.TrackedChunk.class);
        final ReferenceList<ServerPlayer> players = new ReferenceList<>(new ServerPlayer[0]);
        final Set<ServerPlayerConnection> seenBy = new LinkedHashSet<>();
        final List<ServerPlayer> removed = new ArrayList<>();

        Fixture() throws Exception {
            Field observers = ChunkMap.TrackedEntity.class.getDeclaredField("seenBy");
            observers.setAccessible(true);
            observers.set(this.tracker, this.seenBy);
            when(this.chunk.getPlayers(NearbyPlayers.NearbyMapType.VIEW_DISTANCE)).thenReturn(this.players);
            when(this.chunk.getUpdateCount()).thenReturn(1L);
            doCallRealMethod().when(this.tracker).moonrise$tick(any());
            doAnswer(call -> {
                ServerPlayer player = call.getArgument(0);
                this.removed.add(player);
                this.seenBy.removeIf(connection -> connection.getPlayer() == player);
                return null;
            }).when(this.tracker).removePlayer(any());
        }

        ServerPlayer observe() {
            ServerPlayer player = mock(ServerPlayer.class);
            ServerPlayerConnection connection = mock(ServerPlayerConnection.class);
            when(connection.getPlayer()).thenReturn(player);
            this.seenBy.add(connection);
            return player;
        }

        void tick() {
            this.tracker.moonrise$tick(this.chunk);
        }
    }
}

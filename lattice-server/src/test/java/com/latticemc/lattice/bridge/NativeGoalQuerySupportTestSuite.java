package com.latticemc.lattice.bridge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.latticemc.lattice.nativelib.NativeEntityQuery;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.targeting.TargetingConditions;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.EntityGetter;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.stubbing.Answer;

class NativeGoalQuerySupportTestSuite {
    private static final AABB AREA = new AABB(-10, -10, -10, 10, 10, 10);

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void nativeBranchesUseReverseColumnsAndRetainAllPostFilterCandidates() {
        for (Mode mode : Mode.values()) {
            for (int count : new int[] {8, 32}) {
                Fixture f = new Fixture(count);
                List<Player> filtered = new ArrayList<>();
                try (var query = mockQuery(true, call -> {
                    f.assertColumns(call.getArguments());
                    assertEquals(mode == Mode.SORT ? NativeEntityQuery.PredicateKind.NONE
                                    : mode == Mode.ENTITY ? NativeEntityQuery.PredicateKind.IS_ALIVE_NOT_SELF_NOT_SPEC
                                    : NativeEntityQuery.PredicateKind.IS_ALIVE_NOT_SPEC,
                            call.getArgument(14));
                    assertEquals(mode == Mode.ENTITY || mode == Mode.SORT ? 999 : -1,
                            (int) call.getArgument(15));
                    return f.ids.clone();
                })) {
                    Object result = mode.find(f, player -> {
                        filtered.add(player);
                        return player == f.players.get(count - 1);
                    });
                    if (mode == Mode.SORT) assertEquals(List.of(f.players.get(count - 1)), result);
                    else assertSame(f.players.get(count - 1), result);
                    assertEquals(f.players, filtered);
                }
            }
        }
    }

    @Test
    void fallbackThresholdAndPredicateDistanceOrderStayUnchanged() {
        for (Mode mode : Mode.values()) {
            for (boolean available : new boolean[] {false, true}) {
                for (int count : new int[] {0, 1, 7, 8}) {
                    if (available && count >= 8) continue;
                    Fixture f = new Fixture(count);
                    try (var query = mockQuery(available, call -> {
                        fail("fallback must not query columns");
                        return null;
                    })) {
                        Object result = mode.find(f, player -> {
                            int index = f.players.indexOf(player);
                            f.events.add("filter-" + index);
                            return index != 1;
                        });
                        if (mode == Mode.SORT) {
                            List<Player> expected = new ArrayList<>(f.players);
                            if (count > 1) expected.remove(1);
                            assertEquals(expected, result);
                            for (int i = 0; i < count; ++i) assertEquals("filter-" + i, f.events.get(i));
                            assertTrue(f.events.subList(count, f.events.size()).stream()
                                    .allMatch(event -> event.startsWith("distance-")));
                        } else {
                            assertSame(count == 0 ? null : f.players.get(0), result);
                            List<String> expected = new ArrayList<>();
                            for (int i = 0; i < count; ++i) {
                                expected.add("filter-" + i);
                                if (i != 1) expected.add("distance-" + i);
                            }
                            assertEquals(expected, f.events);
                        }
                        query.verify(NativeEntityQuery::isAvailable);
                        query.verifyNoMoreInteractions();
                    }
                }
            }
        }
    }

    @Test
    void columnsAreReusedAndSortedResultsBelongToEachInvocation() {
        Fixture f = new Fixture(8);
        List<Object[]> calls = new ArrayList<>();
        try (var query = mockQuery(true, call -> {
            calls.add(call.getArguments());
            return f.ids.clone();
        })) {
            @SuppressWarnings("unchecked")
            List<Player> first = (List<Player>) Mode.SORT.find(f, player -> true);
            @SuppressWarnings("unchecked")
            List<Player> second = (List<Player>) Mode.SORT.find(f, player -> true);
            for (int column = 6; column <= 11; ++column) {
                assertSame(calls.get(0)[column], calls.get(1)[column]);
            }
            assertSame(calls.get(0)[21], calls.get(1)[21]);
            assertSame(calls.get(0)[22], calls.get(1)[22]);
            assertNotSame(first, second);
            second.clear();
            assertEquals(f.players, first);
        }
    }

    @Test
    void reentrantPredicateKeepsOuterScratchAndResultOrder() {
        Fixture outer = new Fixture(8);
        Fixture inner = new Fixture(16);
        try (var query = mockQuery(true, call -> call.<Integer>getArgument(12) == 8
                ? outer.ids.clone() : inner.ids.clone())) {
            List<Player> observed = new ArrayList<>();
            Object result = Mode.SORT.find(outer, player -> {
                observed.add(player);
                if (player == outer.players.getFirst()) {
                    assertSame(inner.players.getFirst(), Mode.PLAYER.find(inner, candidate -> true));
                }
                return true;
            });
            assertEquals(outer.players, observed);
            assertEquals(outer.players, result);
        }
    }

    @Test
    void duplicateIdsRetainTheOriginalReverseMapOverwriteRule() {
        for (Mode mode : Mode.values()) {
            Fixture f = new Fixture(8);
            f.ids[7] = f.ids[0];
            try (var query = mockQuery(true, call -> new int[] {f.ids[0]})) {
                Object result = mode.find(f, player -> true);
                if (mode == Mode.SORT) assertEquals(List.of(f.players.get(0)), result);
                else assertSame(f.players.get(0), result);
            }
        }
    }

    @Test
    void shrinkingListDoesNotSubmitUnusedColumnRows() {
        Fixture f = new Fixture(8);
        List<Player> shrinking = new AbstractList<>() {
            private int sizeReads;

            @Override
            public Player get(int index) {
                return f.players.get(index);
            }

            @Override
            public int size() {
                return ++this.sizeReads == 1 ? 8 : 7;
            }
        };
        try (var query = mockQuery(true, call -> {
            assertEquals(7, (int) call.getArgument(12));
            assertArrayEquals(new int[] {f.ids[6], f.ids[5], f.ids[4], f.ids[3], f.ids[2], f.ids[1], f.ids[0]},
                    Arrays.copyOf(call.<int[]>getArgument(6), 7));
            return new int[] {f.ids[0]};
        })) {
            assertEquals(List.of(f.players.get(0)), NativeGoalQuerySupport.sortByDistance(
                    f.source, shrinking, AREA, 0, 0, 0, player -> true, NativeEntityQuery.PredicateKind.NONE));
        }
    }

    @Test
    void playerNativeAndFallbackKeepTheirDistanceAndFilterOrder() {
        for (boolean nativePath : new boolean[] {false, true}) {
            Fixture f = new Fixture(8);
            f.distances[0] = 100.0;
            f.distances[1] = 4.0;
            f.distances[2] = 4.0;
            try (var query = mockQuery(nativePath, call -> new int[] {f.ids[0], f.ids[1], f.ids[2]})) {
                assertSame(f.players.get(1), Mode.PLAYER.find(f, player -> {
                    f.events.add("filter-" + f.players.indexOf(player));
                    return true;
                }));
                if (nativePath) {
                    assertEquals(List.of("distance-0", "distance-1", "filter-1"),
                            f.events.subList(8 * 9, f.events.size()));
                } else {
                    List<String> expected = new ArrayList<>();
                    for (int i = 0; i < 8; ++i) {
                        expected.add("filter-" + i);
                        expected.add("distance-" + i);
                    }
                    assertEquals(expected, f.events);
                }
            }
        }
    }

    @Test
    void getterAndPredicateFailuresPropagateWithoutFurtherWork() {
        for (Mode mode : Mode.values()) {
            Fixture f = new Fixture(8);
            IllegalStateException getterFailure = new IllegalStateException("getter failed");
            when(f.players.get(7).getY()).thenThrow(getterFailure);
            f.events.clear();
            try (var query = mockQuery(true, call -> {
                fail("getter failure must prevent the query");
                return null;
            })) {
                assertSame(getterFailure, assertThrows(IllegalStateException.class,
                        () -> mode.find(f, player -> true)));
                assertEquals(List.of("box-7", "id-7", "id-7", "type-7", "x-7"), f.events);
                query.verify(NativeEntityQuery::isAvailable);
                query.verifyNoMoreInteractions();
            }

            for (boolean nativePath : new boolean[] {false, true}) {
                Fixture predicateFixture = new Fixture(8);
                IllegalArgumentException predicateFailure = new IllegalArgumentException("predicate failed");
                try (var query = mockQuery(nativePath, call -> predicateFixture.ids.clone())) {
                    assertSame(predicateFailure, assertThrows(IllegalArgumentException.class,
                            () -> mode.find(predicateFixture, player -> {
                                throw predicateFailure;
                            })));
                }
            }
        }
    }

    private static MockedStatic<NativeEntityQuery> mockQuery(boolean available, Answer<int[]> answer) {
        MockedStatic<NativeEntityQuery> query = mockStatic(NativeEntityQuery.class);
        query.when(NativeEntityQuery::isAvailable).thenReturn(available);
        query.when(() -> NativeEntityQuery.queryInto(
                anyDouble(), anyDouble(), anyDouble(), anyDouble(), anyDouble(), anyDouble(),
                any(int[].class), any(int[].class), any(double[].class), any(double[].class),
                any(boolean[].class), any(boolean[].class), anyInt(), isNull(int[].class),
                any(NativeEntityQuery.PredicateKind.class), anyInt(), eq(true), eq(0),
                eq(0.0), eq(0.0), eq(0.0), any(int[].class), any(double[].class))).thenAnswer(call -> {
                    int[] result = answer.answer(call);
                    System.arraycopy(result, 0, call.<int[]>getArgument(21), 0, result.length);
                    return result.length;
                });
        return query;
    }

    private enum Mode {
        ENTITY, ENTITY_WITHOUT_SOURCE, SORT, PLAYER;

        Object find(Fixture f, Predicate<Player> filter) {
            f.conditionFilter = filter;
            return switch (this) {
                case ENTITY -> NativeGoalQuerySupport.findNearestEntity(
                        f.source, f.level, f.players, f.conditions, AREA, 0, 0, 0);
                case ENTITY_WITHOUT_SOURCE -> NativeGoalQuerySupport.findNearestEntityNullableSource(
                        null, f.level, f.players, f.conditions, AREA, 0, 0, 0);
                case SORT -> NativeGoalQuerySupport.sortByDistance(
                        f.source, f.players, AREA, 0, 0, 0, filter, NativeEntityQuery.PredicateKind.NONE);
                case PLAYER -> NativeGoalQuerySupport.findNearestPlayer(f.getter, 0, 0, 0, 10, filter);
            };
        }
    }

    private static final class Fixture {
        final LivingEntity source = mock(LivingEntity.class);
        final ServerLevel level = mock(ServerLevel.class);
        final EntityGetter getter = mock(EntityGetter.class);
        final TargetingConditions conditions = mock(TargetingConditions.class);
        final List<Player> players = new ArrayList<>();
        final List<String> events = new ArrayList<>();
        final int[] ids;
        final double[] distances;
        Predicate<Player> conditionFilter = player -> true;

        Fixture(int count) {
            this.ids = new int[count];
            this.distances = new double[count];
            when(this.source.getId()).thenReturn(999);
            when(this.conditions.test(same(this.level), nullable(LivingEntity.class), any(LivingEntity.class)))
                    .thenAnswer(call -> this.conditionFilter.test(call.getArgument(2)));
            for (int i = 0; i < count; ++i) {
                final int index = i;
                this.ids[i] = 100 + i * 17;
                this.distances[i] = 9.0;
                Player player = mock(Player.class);
                when(player.getBoundingBox()).thenAnswer(call -> read(index, "box", box(index)));
                when(player.getId()).thenAnswer(call -> read(index, "id", this.ids[index]));
                doAnswer(call -> read(index, "type", EntityType.PLAYER)).when(player).getType();
                when(player.getX()).thenAnswer(call -> read(index, "x", index + 0.1));
                when(player.getY()).thenAnswer(call -> read(index, "y", index + 0.2));
                when(player.getZ()).thenAnswer(call -> read(index, "z", index + 0.3));
                when(player.isAlive()).thenAnswer(call -> read(index, "alive", index % 2 == 0));
                when(player.isSpectator()).thenAnswer(call -> read(index, "spectator", index % 3 == 0));
                when(player.distanceToSqr(0.0, 0.0, 0.0))
                        .thenAnswer(call -> read(index, "distance", this.distances[index]));
                this.players.add(player);
            }
            doReturn(this.players).when(this.getter).players();
            this.events.clear();
        }

        private <T> T read(int index, String name, T value) {
            this.events.add(name + "-" + index);
            return value;
        }

        private static AABB box(int index) {
            return new AABB(index + 0.25, index + 0.5, index + 0.75,
                    index + 1.25, index + 1.5, index + 1.75);
        }

        void assertColumns(Object[] args) {
            int count = this.players.size();
            int[] actualIds = (int[]) args[6];
            int[] typeIds = (int[]) args[7];
            double[] positions = (double[]) args[8];
            double[] aabbs = (double[]) args[9];
            boolean[] alive = (boolean[]) args[10];
            boolean[] spectator = (boolean[]) args[11];
            assertEquals(count, (int) args[12]);
            assertTrue(actualIds.length >= count);
            assertTrue(typeIds.length >= count);
            assertTrue(positions.length >= count * NativeEntityQuery.POSITION_STRIDE);
            assertTrue(aabbs.length >= count * NativeEntityQuery.AABB_STRIDE);
            assertTrue(alive.length >= count);
            assertTrue(spectator.length >= count);
            List<String> expectedEvents = new ArrayList<>();
            for (int row = 0; row < count; ++row) {
                int index = count - row - 1;
                for (String name : List.of("box", "id", "id", "type", "x", "y", "z", "alive", "spectator")) {
                    expectedEvents.add(name + "-" + index);
                }
                assertEquals(this.ids[index], actualIds[row]);
                assertEquals(BuiltInRegistries.ENTITY_TYPE.getId(EntityType.PLAYER), typeIds[row]);
                assertEquals(index + 0.1, positions[row * 3]);
                assertEquals(index + 0.2, positions[row * 3 + 1]);
                assertEquals(index + 0.3, positions[row * 3 + 2]);
                AABB box = box(index);
                assertArrayEquals(new double[] {box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ},
                        java.util.Arrays.copyOfRange(aabbs, row * 6, row * 6 + 6));
                assertEquals(index % 2 == 0, alive[row]);
                assertEquals(index % 3 == 0, spectator[row]);
            }
            assertEquals(expectedEvents, this.events);
        }
    }
}

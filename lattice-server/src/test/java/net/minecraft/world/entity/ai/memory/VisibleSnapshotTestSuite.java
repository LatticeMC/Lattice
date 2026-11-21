package net.minecraft.world.entity.ai.memory;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.sensing.Sensor;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class VisibleSnapshotTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void defersCacheAndMemoizesBothResultsAcrossAllQueries() throws Exception {
        final ServerLevel level = mock(ServerLevel.class);
        final LivingEntity observer = mock(LivingEntity.class);
        final LivingEntity hidden = mock(LivingEntity.class);
        final LivingEntity visible = mock(LivingEntity.class);
        final LivingEntity outsider = mock(LivingEntity.class);
        final List<LivingEntity> candidates = List.of(hidden, visible);
        final Field cache = NearestVisibleLivingEntities.class.getDeclaredField("lattice$visibilityCache");
        cache.setAccessible(true);
        try (var sensors = mockStatic(Sensor.class)) {
            sensors.when(() -> Sensor.isEntityTargetable(level, observer, hidden)).thenReturn(false);
            sensors.when(() -> Sensor.isEntityTargetable(level, observer, visible)).thenReturn(true);
            final var snapshot = new NearestVisibleLivingEntities(level, observer, candidates);
            assertNull(cache.get(snapshot));
            assertFalse(snapshot.contains(outsider));
            assertFalse(snapshot.contains(entity -> false));
            assertNull(cache.get(snapshot));
            sensors.verifyNoInteractions();
            assertFalse(snapshot.isVisible(hidden));
            assertFalse(snapshot.isVisible(hidden));
            assertSame(visible, snapshot.findClosest(entity -> true).orElseThrow());
            assertEquals(List.of(visible), snapshot.find(entity -> true).toList());
            final List<LivingEntity> found = new ArrayList<>();
            snapshot.findAll(entity -> true).forEach(found::add);
            assertEquals(List.of(visible), found);
            assertTrue(snapshot.contains(visible));
            assertTrue(snapshot.contains(entity -> true));
            sensors.verify(() -> Sensor.isEntityTargetable(level, observer, hidden), times(1));
            sensors.verify(() -> Sensor.isEntityTargetable(level, observer, visible), times(1));
        }
    }

    @Test
    void oldSnapshotsStayIndependentAndInternalQueriesIgnorePublicOverrides() {
        final LivingEntity entity = mock(LivingEntity.class);
        try (var sensors = mockStatic(Sensor.class)) {
            sensors.when(() -> Sensor.isEntityTargetable(null, null, entity)).thenReturn(true);
            final var old = new NearestVisibleLivingEntities(null, null, List.of(entity));
            assertTrue(old.isVisible(entity));
            sensors.when(() -> Sensor.isEntityTargetable(null, null, entity)).thenReturn(false);
            final var current = new NearestVisibleLivingEntities(null, null, List.of(entity));
            assertFalse(current.isVisible(entity));
            assertTrue(old.isVisible(entity));
            assertSame(entity, old.nearbyEntities().iterator().next());
            sensors.when(() -> Sensor.isEntityTargetable(null, null, entity)).thenReturn(true);
            final var subclass = new NearestVisibleLivingEntities(null, null, List.of(entity)) {
                @Override
                public boolean isVisible(final LivingEntity target) { return false; }
            };
            assertFalse(subclass.isVisible(entity));
            assertTrue(subclass.contains(entity));
            assertSame(entity, subclass.findClosest(target -> true).orElseThrow());
            assertFalse(NearestVisibleLivingEntities.empty().isVisible(entity));
        }
    }
}

package net.minecraft.world.entity.ai.sensing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class SensorStreamParityTestSuite {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void golemSensorStopsAfterFirstMatchingEntityInEncounterOrder() {
        LivingEntity owner = mock(LivingEntity.class);
        @SuppressWarnings("unchecked")
        Brain<LivingEntity> brain = mock(Brain.class);
        doReturn(brain).when(owner).getBrain();

        LivingEntity nonGolem = mock(LivingEntity.class);
        LivingEntity golem = mock(LivingEntity.class);
        LivingEntity later = mock(LivingEntity.class);
        doReturn(EntityType.PIG).when(nonGolem).getType();
        doReturn(EntityType.IRON_GOLEM).when(golem).getType();
        doReturn(EntityType.PIG).when(later).getType();
        doReturn(Optional.of(List.of(nonGolem, golem, later)))
            .when(brain)
            .getMemory(MemoryModuleType.NEAREST_LIVING_ENTITIES);

        GolemSensor.checkForNearbyGolem(owner);

        verify(nonGolem).getType();
        verify(golem).getType();
        verify(later, never()).getType();
        verify(brain).setMemoryWithExpiry(MemoryModuleType.GOLEM_DETECTED_RECENTLY, true, 599L);
    }

    @Test
    void mobSensorEvaluatesEncounterOrderAndStopsAfterFirstMatch() {
        LivingEntity owner = mock(LivingEntity.class);
        @SuppressWarnings("unchecked")
        Brain<LivingEntity> brain = mock(Brain.class);
        doReturn(brain).when(owner).getBrain();

        LivingEntity first = mock(LivingEntity.class);
        LivingEntity match = mock(LivingEntity.class);
        LivingEntity later = mock(LivingEntity.class);
        doReturn(Optional.of(List.of(first, match, later)))
            .when(brain)
            .getMemory(MemoryModuleType.NEAREST_LIVING_ENTITIES);

        AtomicInteger calls = new AtomicInteger();
        MobSensor<LivingEntity> sensor = new MobSensor<>(
            20,
            (ignored, candidate) -> {
                calls.incrementAndGet();
                return candidate == match;
            },
            ignored -> true,
            MemoryModuleType.GOLEM_DETECTED_RECENTLY,
            40
        );

        sensor.checkForMobsNearby(owner);

        assertEquals(2, calls.get());
        verify(brain).setMemoryWithExpiry(MemoryModuleType.GOLEM_DETECTED_RECENTLY, true, 40L);
    }

    @Test
    void temptingSensorClearsMemoryWhenNoEligiblePlayerExists() {
        ServerLevel level = mock(ServerLevel.class);
        when(level.players()).thenReturn(List.of());
        LivingEntity owner = mock(LivingEntity.class);
        @SuppressWarnings("unchecked")
        Brain<LivingEntity> brain = mock(Brain.class);
        doReturn(brain).when(owner).getBrain();

        // The sensor only needs PathfinderMob behavior after the empty player scan.
        net.minecraft.world.entity.PathfinderMob mob = mock(net.minecraft.world.entity.PathfinderMob.class);
        @SuppressWarnings("unchecked")
        Brain<?> mobBrain = mock(Brain.class);
        doReturn(mobBrain).when(mob).getBrain();

        new TemptingSensor(stack -> false).doTick(level, mob);

        verify(mobBrain).eraseMemory(MemoryModuleType.TEMPTING_PLAYER);
    }
}

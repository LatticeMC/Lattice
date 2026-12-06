package net.minecraft.world.entity.ai.behavior;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

import com.mojang.datafixers.util.Pair;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.SharedConstants;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class VillagerAiStreamParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void gateChecksChildStatusesAfterEveryRunningChildTicks() {
        ServerLevel level = mock(ServerLevel.class);
        LivingEntity owner = mock(LivingEntity.class);
        @SuppressWarnings("unchecked")
        BehaviorControl<LivingEntity> first = mock(BehaviorControl.class);
        @SuppressWarnings("unchecked")
        BehaviorControl<LivingEntity> last = mock(BehaviorControl.class);
        var firstStatus = new AtomicReference<>(Behavior.Status.RUNNING);
        when(first.getStatus()).thenAnswer(call -> firstStatus.get());
        when(last.getStatus()).thenReturn(Behavior.Status.RUNNING, Behavior.Status.RUNNING, Behavior.Status.STOPPED);
        doAnswer(call -> {
            firstStatus.set(Behavior.Status.STOPPED);
            return null;
        }).when(first).tickOrStop(level, owner, 1);
        doAnswer(call -> {
            firstStatus.set(Behavior.Status.RUNNING);
            return null;
        }).when(last).tickOrStop(level, owner, 1);
        var gate = new GateBehavior<LivingEntity>(Map.of(), Set.of(),
                GateBehavior.OrderPolicy.ORDERED, GateBehavior.RunningPolicy.TRY_ALL,
                List.of(Pair.of(first, 1), Pair.of(last, 1)));

        assertTrue(gate.tryStart(level, owner, 0));
        gate.tickOrStop(level, owner, 1);
        assertEquals(Behavior.Status.RUNNING, gate.getStatus());
        verify(first).tickOrStop(level, owner, 1);
        verify(last).tickOrStop(level, owner, 1);

        firstStatus.set(Behavior.Status.STOPPED);
        gate.tickOrStop(level, owner, 2);
        assertEquals(Behavior.Status.STOPPED, gate.getStatus());
    }

    @Test
    void closestVillageSectionPreservesOriginalCubeTieOrder() {
        ServerLevel level = mock(ServerLevel.class);
        SectionPos center = SectionPos.of(0, 0, 0);
        SectionPos first = SectionPos.of(1, -1, -1);
        SectionPos last = SectionPos.of(-1, -1, 1);
        when(level.sectionsToVillage(any())).thenAnswer(call -> {
            SectionPos pos = call.getArgument(0);
            return pos.equals(first) || pos.equals(last) ? 1 : 2;
        });
        assertEquals(first, BehaviorUtils.findSectionClosestToVillage(level, center, 1));
        assertSame(center, BehaviorUtils.findSectionClosestToVillage(level, center, 0));
    }
}

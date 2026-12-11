package net.minecraft.world.entity.ai.behavior;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

import com.google.common.collect.ImmutableList;
import com.mojang.datafixers.util.Pair;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.memory.ExpirableValue;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerData;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.pathfinder.Path;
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

    @Test
    void poiCompetitionReadsRegisteredMemoryAndChecksProfessionOnlyOnAMatch() throws Exception {
        List<MemoryModuleType<?>> types = List.of(MemoryModuleType.JOB_SITE);
        Brain<Villager> brain = new Brain<>(types, List.of(), ImmutableList.of(), () -> Brain.codec(types, List.of()));
        Villager villager = mock(Villager.class);
        when(villager.getBrain()).thenReturn(brain);
        VillagerData data = mock(VillagerData.class);
        VillagerProfession profession = mock(VillagerProfession.class);
        when(data.profession()).thenReturn(Holder.direct(profession));
        when(villager.getVillagerData()).thenReturn(data);
        Holder<PoiType> poi = Holder.direct(mock(PoiType.class));
        when(profession.heldJobSite()).thenReturn(candidate -> candidate == poi);
        GlobalPos site = GlobalPos.of(Level.OVERWORLD, BlockPos.ZERO);
        var competes = PoiCompetitorScan.class.getDeclaredMethod(
                "competesForSameJobsite", GlobalPos.class, Holder.class, Villager.class);
        competes.setAccessible(true);

        assertFalse((boolean) competes.invoke(null, site, poi, villager));
        brain.setMemory(MemoryModuleType.JOB_SITE, GlobalPos.of(Level.NETHER, BlockPos.ZERO));
        assertFalse((boolean) competes.invoke(null, site, poi, villager));
        verify(villager, never()).getVillagerData();

        brain.setMemoryWithExpiry(MemoryModuleType.JOB_SITE, site, 1);
        assertSame(site, brain.getMemoryValueOrNull(MemoryModuleType.JOB_SITE));
        assertTrue((boolean) competes.invoke(null, site, poi, villager));
        verify(villager).getVillagerData();
        brain.eraseMemory(MemoryModuleType.JOB_SITE);
        assertFalse((boolean) competes.invoke(null, site, poi, villager));
        assertEquals(assertThrows(IllegalStateException.class, () -> brain.getMemory(MemoryModuleType.HOME)).getMessage(),
                assertThrows(IllegalStateException.class, () -> brain.getMemoryValueOrNull(MemoryModuleType.HOME)).getMessage());
    }

    @Test
    void poiCompetitionHonorsAnOverriddenMemoryRead() throws Exception {
        List<MemoryModuleType<?>> types = List.of(MemoryModuleType.JOB_SITE);
        Brain<Villager> brain = new Brain<>(types, List.of(), ImmutableList.of(), () -> Brain.codec(types, List.of())) {
            @Override
            public <U> Optional<U> getMemory(MemoryModuleType<U> type) {
                return (MemoryModuleType<?>) type == MemoryModuleType.JOB_SITE ? Optional.empty() : super.getMemory(type);
            }
        };
        GlobalPos site = GlobalPos.of(Level.OVERWORLD, BlockPos.ZERO);
        brain.setMemory(MemoryModuleType.JOB_SITE, site);
        assertTrue(brain.hasMemoryValue(MemoryModuleType.JOB_SITE));
        Villager villager = mock(Villager.class);
        when(villager.getBrain()).thenReturn(brain);
        var competes = PoiCompetitorScan.class.getDeclaredMethod(
                "competesForSameJobsite", GlobalPos.class, Holder.class, Villager.class);
        competes.setAccessible(true);
        assertFalse((boolean) competes.invoke(null, site, Holder.direct(mock(PoiType.class)), villager));
        verify(villager, never()).getVillagerData();
    }

    @Test
    void jobSiteReadingMatchesCopyClearAndChangesThroughTheDebugMap() {
        List<MemoryModuleType<?>> types = List.of(MemoryModuleType.JOB_SITE);
        Brain<Villager> brain = new Brain<>(types, List.of(), ImmutableList.of(), () -> Brain.codec(types, List.of()));
        assertNull(brain.getMemoryValueOrNull(MemoryModuleType.JOB_SITE));
        GlobalPos first = GlobalPos.of(Level.OVERWORLD, BlockPos.ZERO);
        brain.setMemoryWithExpiry(MemoryModuleType.JOB_SITE, first, 3);
        Brain<Villager> copy = brain.copyWithoutBehaviors();
        assertSame(first, copy.getMemoryValueOrNull(MemoryModuleType.JOB_SITE));
        brain.clearMemories();
        assertNull(brain.getMemoryValueOrNull(MemoryModuleType.JOB_SITE));
        assertSame(first, copy.getMemoryValueOrNull(MemoryModuleType.JOB_SITE));

        GlobalPos second = GlobalPos.of(Level.NETHER, BlockPos.ZERO);
        Map<MemoryModuleType<?>, Optional<? extends ExpirableValue<?>>> debug = brain.getMemories();
        debug.put(MemoryModuleType.JOB_SITE, Optional.of(ExpirableValue.of(second)));
        assertSame(second, brain.getMemoryValueOrNull(MemoryModuleType.JOB_SITE));
        assertSame(second, brain.copyWithoutBehaviors().getMemoryValueOrNull(MemoryModuleType.JOB_SITE));
        debug.remove(MemoryModuleType.JOB_SITE);
        assertThrows(IllegalStateException.class, () -> brain.getMemoryValueOrNull(MemoryModuleType.JOB_SITE));
    }

    @Test
    void yieldJobSiteChecksListModificationBeforeErasingMemory() {
        GlobalPos site = GlobalPos.of(Level.OVERWORLD, BlockPos.ZERO);
        List<MemoryModuleType<?>> ownerTypes = List.of(MemoryModuleType.JOB_SITE, MemoryModuleType.POTENTIAL_JOB_SITE,
                MemoryModuleType.NEAREST_LIVING_ENTITIES, MemoryModuleType.WALK_TARGET, MemoryModuleType.LOOK_TARGET);
        Brain<Villager> ownerBrain = new Brain<>(ownerTypes, List.of(), ImmutableList.of(), () -> Brain.codec(ownerTypes, List.of()));
        Villager owner = mock(Villager.class);
        when(owner.getBrain()).thenReturn(ownerBrain);
        VillagerData ownerData = mock(VillagerData.class);
        when(ownerData.profession()).thenReturn(BuiltInRegistries.VILLAGER_PROFESSION.getOrThrow(VillagerProfession.NONE));
        when(owner.getVillagerData()).thenReturn(ownerData);

        PoiType type = mock(PoiType.class);
        when(type.validRange()).thenReturn(1);
        Holder<PoiType> poi = Holder.direct(type);
        PoiManager manager = mock(PoiManager.class);
        when(manager.getType(site.pos())).thenReturn(Optional.of(poi));
        ServerLevel level = mock(ServerLevel.class);
        when(level.getPoiManager()).thenReturn(manager);

        List<MemoryModuleType<?>> candidateTypes = List.of(MemoryModuleType.JOB_SITE, MemoryModuleType.POTENTIAL_JOB_SITE);
        Brain<Villager> candidateBrain = new Brain<>(candidateTypes, List.of(), ImmutableList.of(), () -> Brain.codec(candidateTypes, List.of()));
        Villager candidate = mock(Villager.class);
        when(candidate.getBrain()).thenReturn(candidateBrain);
        when(candidate.isAlive()).thenReturn(true);
        VillagerData candidateData = mock(VillagerData.class);
        VillagerProfession profession = mock(VillagerProfession.class);
        when(profession.heldJobSite()).thenReturn(value -> value == poi);
        when(candidateData.profession()).thenReturn(Holder.direct(profession));
        when(candidate.getVillagerData()).thenReturn(candidateData);
        PathNavigation navigation = mock(PathNavigation.class);
        when(candidate.getNavigation()).thenReturn(navigation);
        Path path = mock(Path.class);
        when(path.canReach()).thenReturn(true);

        List<LivingEntity> nearby = new ArrayList<>(List.of(candidate));
        when(navigation.createPath(site.pos(), 1)).thenAnswer(call -> {
            nearby.add(owner);
            return path;
        });
        ownerBrain.setMemory(MemoryModuleType.POTENTIAL_JOB_SITE, site);
        ownerBrain.setMemory(MemoryModuleType.NEAREST_LIVING_ENTITIES, nearby);

        assertThrows(ConcurrentModificationException.class, () -> YieldJobSite.create(0.5F).tryStart(level, owner, 0));
        verify(navigation).createPath(site.pos(), 1);
        assertSame(site, ownerBrain.getMemory(MemoryModuleType.POTENTIAL_JOB_SITE).orElseThrow());
        assertTrue(candidateBrain.getMemory(MemoryModuleType.POTENTIAL_JOB_SITE).isEmpty());
    }
}

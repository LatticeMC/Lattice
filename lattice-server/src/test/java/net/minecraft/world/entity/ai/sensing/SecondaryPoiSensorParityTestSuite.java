package net.minecraft.world.entity.ai.sensing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableSet;
import java.lang.reflect.Field;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.Holder;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerData;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.purpurmc.purpur.PurpurWorldConfig;

class SecondaryPoiSensorParityTestSuite {
    private static final BlockPos ORIGIN = new BlockPos(13, 64, -7);

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void emptySecondaryPoiErasesOldMemoryWithoutReadingBlocks() throws ReflectiveOperationException {
        SensorContext context = context(ImmutableSet.of(), false, false);

        new SecondaryPoiSensor().doTick(context.level(), context.villager());

        verify(context.brain()).eraseMemory(MemoryModuleType.SECONDARY_JOB_SITE);
        verify(context.level(), never()).getBlockState(any(BlockPos.class));
        verify(context.brain(), never()).setMemory(eq(MemoryModuleType.SECONDARY_JOB_SITE), ArgumentMatchers.<List<GlobalPos>>any());
    }

    @Test
    void disabledClericOptionStillErasesMemoryWithoutScanning() throws ReflectiveOperationException {
        SensorContext context = context(ImmutableSet.of(Blocks.SOUL_SAND), true, false);

        new SecondaryPoiSensor().doTick(context.level(), context.villager());

        verify(context.brain()).eraseMemory(MemoryModuleType.SECONDARY_JOB_SITE);
        verify(context.level(), never()).getBlockState(any(BlockPos.class));
        verify(context.brain(), never()).setMemory(eq(MemoryModuleType.SECONDARY_JOB_SITE), ArgumentMatchers.<List<GlobalPos>>any());
    }

    @Test
    void enabledClericOptionScansNonEmptySecondaryPoisInVanillaOrder() throws ReflectiveOperationException {
        SensorContext context = context(ImmutableSet.of(Blocks.SOUL_SAND), true, true);
        BlockPos first = ORIGIN.offset(-4, -2, -4);
        BlockPos middle = ORIGIN.offset(-1, 0, 2);
        BlockPos last = ORIGIN.offset(4, 2, 4);
        BlockState nonMatch = mock(BlockState.class);
        BlockState match = mock(BlockState.class);
        when(nonMatch.getBlock()).thenReturn(Blocks.AIR);
        when(match.getBlock()).thenReturn(Blocks.SOUL_SAND);
        when(context.level().dimension()).thenReturn(Level.OVERWORLD);
        when(context.level().getBlockState(any(BlockPos.class))).thenReturn(nonMatch);
        when(context.level().getBlockState(first)).thenReturn(match);
        when(context.level().getBlockState(middle)).thenReturn(match);
        when(context.level().getBlockState(last)).thenReturn(match);

        new SecondaryPoiSensor().doTick(context.level(), context.villager());

        verify(context.level(), times(405)).getBlockState(any(BlockPos.class));
        verify(context.professionHolder(), times(1)).value();
        verify(context.profession(), times(1)).secondaryPoi();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<GlobalPos>> sites = ArgumentCaptor.forClass(List.class);
        verify(context.brain()).setMemory(eq(MemoryModuleType.SECONDARY_JOB_SITE), sites.capture());
        assertEquals(
            List.of(GlobalPos.of(Level.OVERWORLD, first), GlobalPos.of(Level.OVERWORLD, middle), GlobalPos.of(Level.OVERWORLD, last)),
            sites.getValue()
        );
        verify(context.brain(), never()).eraseMemory(MemoryModuleType.SECONDARY_JOB_SITE);
    }

    private static SensorContext context(ImmutableSet<Block> secondaryPoi, boolean cleric, boolean clericsFarmWarts)
        throws ReflectiveOperationException {
        ServerLevel level = mock(ServerLevel.class);
        PurpurWorldConfig config = mock(PurpurWorldConfig.class);
        config.villagerClericsFarmWarts = clericsFarmWarts;
        Field configField = Level.class.getDeclaredField("purpurConfig");
        configField.setAccessible(true);
        configField.set(level, config);

        Villager villager = mock(Villager.class);
        @SuppressWarnings("unchecked")
        Brain<Villager> brain = mock(Brain.class);
        @SuppressWarnings("unchecked")
        Holder<VillagerProfession> professionHolder = mock(Holder.class);
        VillagerProfession profession = mock(VillagerProfession.class);
        when(professionHolder.value()).thenReturn(profession);
        when(professionHolder.is(VillagerProfession.CLERIC)).thenReturn(cleric);
        when(profession.secondaryPoi()).thenReturn(secondaryPoi);
        doReturn(brain).when(villager).getBrain();
        when(villager.getVillagerData()).thenReturn(new VillagerData(null, professionHolder, 1));
        when(villager.blockPosition()).thenReturn(ORIGIN);
        return new SensorContext(level, villager, brain, professionHolder, profession);
    }

    private record SensorContext(
        ServerLevel level,
        Villager villager,
        Brain<Villager> brain,
        Holder<VillagerProfession> professionHolder,
        VillagerProfession profession
    ) {
    }
}

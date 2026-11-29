package net.minecraft.world.level.block.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.Bootstrap;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionBrewing;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BrewingStandBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import org.bukkit.craftbukkit.block.CraftBlock;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.event.block.BrewingStartEvent;
import org.bukkit.event.inventory.BrewingStandFuelEvent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

/** Exercises the production serverTick, including plugin callbacks and mutable state boundaries. */
class LeavesBrewingBottleStateParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void initialAndAllEightBottleStatesSynchronizeExactlyOnce() throws ReflectiveOperationException {
        Fixture fixture = new Fixture();
        assertEquals(-1, snapshot(fixture.stand));
        for (int mask = 0; mask < 8; mask++) {
            for (int slot = 0; slot < 3; slot++) {
                fixture.stand.getItems().set(slot, (mask & (1 << slot)) == 0 ? ItemStack.EMPTY : new ItemStack(Items.GLASS_BOTTLE));
            }
            int before = fixture.updates.size();
            fixture.tick();
            assertEquals(before + 1, fixture.updates.size(), "mask=" + mask);
            assertEquals(mask, snapshot(fixture.stand));
            for (int slot = 0; slot < 3; slot++) {
                assertEquals((mask & (1 << slot)) != 0, fixture.state.getValue(BrewingStandBlock.HAS_BOTTLE[slot]));
            }
            fixture.tick();
            assertEquals(before + 1, fixture.updates.size());
            assertEquals(mask, snapshot(fixture.stand));
        }
        // The optimization keeps the recipe access in the original production order.
        verify(fixture.level, times(16)).potionBrewing();
    }

    @Test
    void countResurrectionComponentsAndInventoryReplacementAreObservedWithoutSubscriptions() throws ReflectiveOperationException {
        Fixture fixture = new Fixture();
        ItemStack bottle = new ItemStack(Items.GLASS_BOTTLE);
        fixture.stand.setItem(0, bottle);
        fixture.tick();
        assertEquals(1, snapshot(fixture.stand));
        bottle.setCount(0);
        fixture.tick();
        assertEquals(0, snapshot(fixture.stand));
        assertEquals(2, fixture.updates.size());
        bottle.set(DataComponents.MAX_STACK_SIZE, 16);
        fixture.tick();
        assertEquals(0, snapshot(fixture.stand));
        assertEquals(2, fixture.updates.size());
        bottle.setCount(1);
        fixture.tick();
        assertEquals(1, snapshot(fixture.stand));
        assertEquals(3, fixture.updates.size());
        NonNullList<ItemStack> replacement = NonNullList.withSize(5, ItemStack.EMPTY);
        replacement.set(2, new ItemStack(Items.STONE));
        fixture.stand.setItems(replacement);
        fixture.tick();
        assertEquals(4, snapshot(fixture.stand));
        assertEquals(4, fixture.updates.size());
    }

    @Test
    void bottleSlotsAreReadOnceInOrderEveryTickAndReadFailuresPropagate() throws ReflectiveOperationException {
        Fixture fixture = new Fixture();
        List<Integer> reads = new ArrayList<>();
        ItemStack[] bottles = new ItemStack[]{mock(ItemStack.class), mock(ItemStack.class), mock(ItemStack.class)};
        for (int slot = 0; slot < bottles.length; slot++) {
            int observedSlot = slot;
            when(bottles[slot].isEmpty()).thenAnswer(invocation -> {
                reads.add(observedSlot);
                return observedSlot == 1;
            });
            fixture.stand.getItems().set(slot, bottles[slot]);
        }
        fixture.tick();
        fixture.tick();
        assertEquals(List.of(0, 1, 2, 0, 1, 2), reads);
        assertEquals(5, snapshot(fixture.stand));
        assertEquals(1, fixture.updates.size());

        reads.clear();
        IllegalStateException failure = new IllegalStateException("bottle read failed");
        doAnswer(invocation -> {
            reads.add(1);
            throw failure;
        }).when(bottles[1]).isEmpty();
        assertSame(failure, assertThrows(IllegalStateException.class, fixture::tick));
        assertEquals(List.of(0, 1), reads);
        assertEquals(5, snapshot(fixture.stand));
        assertEquals(1, fixture.updates.size());
    }

    @Test
    void mutableBottlePropertiesKeepTheirSetValueOrderAndFailureAfterSnapshot() throws ReflectiveOperationException {
        Fixture fixture = new Fixture();
        fixture.stand.getItems().set(0, new ItemStack(Items.GLASS_BOTTLE));
        fixture.stand.getItems().set(2, new ItemStack(Items.GLASS_BOTTLE));
        BooleanProperty[] original = BrewingStandBlock.HAS_BOTTLE.clone();
        BlockState first = mock(BlockState.class);
        BlockState second = mock(BlockState.class);
        IllegalArgumentException failure = new IllegalArgumentException("invalid bottle property");
        try {
            BrewingStandBlock.HAS_BOTTLE[0] = original[2];
            BrewingStandBlock.HAS_BOTTLE[1] = null;
            when(first.getBlock()).thenReturn(Blocks.BREWING_STAND);
            when(first.setValue(original[2], true)).thenReturn(second);
            when(second.setValue(BrewingStandBlock.HAS_BOTTLE[1], false)).thenThrow(failure);

            assertSame(failure, assertThrows(IllegalArgumentException.class, () ->
                BrewingStandBlockEntity.serverTick(fixture.level, fixture.pos, first, fixture.stand)));
            InOrder order = inOrder(first, second);
            order.verify(first).getBlock();
            order.verify(first).setValue(original[2], true);
            order.verify(second).setValue((BooleanProperty)null, false);
            verifyNoMoreInteractions(first, second);
            assertEquals(5, snapshot(fixture.stand));
            assertEquals(0, fixture.updates.size());
        } finally {
            System.arraycopy(original, 0, BrewingStandBlock.HAS_BOTTLE, 0, original.length);
        }
    }

    @Test
    void publicTimerExtremesAndRecipeReplacementRetainTheOriginalTickBehavior() {
        for (int timer : new int[]{Integer.MIN_VALUE, -1, 0, 1, Integer.MAX_VALUE}) {
            Fixture fixture = new Fixture();
            fixture.tick();
            fixture.stand.brewTime = timer;
            PotionBrewing replacement = mock(PotionBrewing.class);
            when(fixture.level.potionBrewing()).thenReturn(replacement);
            fixture.tick();
            assertEquals(timer > 0 ? 0 : timer, fixture.stand.brewTime);
            verify(fixture.level, times(2)).potionBrewing();
        }
    }

    @Test
    void canceledFuelEventIsRetriedEveryTickAndDoesNotSynchronizeBottleState() {
        Fixture fixture = new Fixture();
        ItemStack fuel = mock(ItemStack.class);
        when(fuel.is(ItemTags.BREWING_FUEL)).thenReturn(true);
        fixture.stand.getItems().set(4, fuel);
        fixture.stand.fuel = 0;
        try (
            MockedStatic<CraftBlock> blocks = mockStatic(CraftBlock.class);
            MockedStatic<CraftItemStack> stacks = mockStatic(CraftItemStack.class);
            MockedConstruction<BrewingStandFuelEvent> events = mockConstruction(BrewingStandFuelEvent.class, (event, context) ->
                when(event.callEvent()).thenReturn(false))
        ) {
            fixture.tick();
            fixture.tick();
            assertEquals(2, events.constructed().size());
            assertEquals(0, fixture.stand.fuel);
            assertEquals(0, fixture.updates.size());
            verify(fixture.level, times(0)).potionBrewing();
            verify(fuel, times(2)).is(ItemTags.BREWING_FUEL);
            for (BrewingStandFuelEvent event : events.constructed()) {
                verify(event).callEvent();
            }
        }
    }

    @Test
    void fuelCallbackBottleAndIngredientChangesAreReadLaterInTheSameTick() throws ReflectiveOperationException {
        Fixture fixture = new Fixture();
        fixture.tick();
        ItemStack fuel = mock(ItemStack.class);
        when(fuel.is(ItemTags.BREWING_FUEL)).thenReturn(true);
        fixture.stand.getItems().set(4, fuel);
        fixture.stand.fuel = 0;
        PotionBrewing brewing = mock(PotionBrewing.class);
        when(fixture.level.potionBrewing()).thenReturn(brewing);
        try (
            MockedStatic<CraftBlock> blocks = mockStatic(CraftBlock.class);
            MockedStatic<CraftItemStack> stacks = mockStatic(CraftItemStack.class);
            MockedConstruction<BrewingStandFuelEvent> events = mockConstruction(BrewingStandFuelEvent.class, (event, context) -> {
                when(event.callEvent()).thenAnswer(invocation -> {
                    fixture.stand.getItems().set(0, new ItemStack(Items.GLASS_BOTTLE));
                    fixture.stand.getItems().set(3, new ItemStack(Items.NETHER_WART));
                    return true;
                });
                when(event.getFuelPower()).thenReturn(20);
                when(event.isConsuming()).thenReturn(true);
            })
        ) {
            fixture.tick();
            assertEquals(1, events.constructed().size());
            assertEquals(20, fixture.stand.fuel);
            assertEquals(1, snapshot(fixture.stand));
            verify(brewing).isIngredient(fixture.stand.getItem(3));
            verify(fuel).shrink(1);
            assertEquals(2, fixture.updates.size());
        }
    }

    @Test
    void brewingStartAndActiveTicksKeepTheirEventsTimersAndCallbackBottleChanges() throws ReflectiveOperationException {
        Fixture fixture = new Fixture();
        PotionBrewing brewing = mock(PotionBrewing.class);
        when(brewing.isIngredient(any(ItemStack.class))).thenReturn(true);
        when(brewing.hasMix(any(ItemStack.class), any(ItemStack.class))).thenReturn(true);
        when(fixture.level.potionBrewing()).thenReturn(brewing);
        fixture.stand.getItems().set(0, new ItemStack(Items.POTION));
        fixture.stand.getItems().set(3, new ItemStack(Items.NETHER_WART));
        fixture.stand.fuel = 3;
        try (
            MockedStatic<CraftBlock> blocks = mockStatic(CraftBlock.class);
            MockedStatic<CraftItemStack> stacks = mockStatic(CraftItemStack.class);
            MockedConstruction<BrewingStartEvent> events = mockConstruction(BrewingStartEvent.class, (event, context) -> {
                when(event.callEvent()).thenAnswer(invocation -> {
                    fixture.stand.getItems().set(2, new ItemStack(Items.GLASS_BOTTLE));
                    return true;
                });
                when(event.getRecipeBrewTime()).thenReturn(7);
                when(event.getBrewingTime()).thenReturn(4);
            })
        ) {
            fixture.tick();
            assertEquals(1, events.constructed().size());
            assertEquals(4, fixture.stand.brewTime);
            assertEquals(7, fixture.stand.recipeBrewTime);
            assertEquals(2, fixture.stand.fuel);
            assertEquals(5, snapshot(fixture.stand));
            assertEquals(1, fixture.updates.size());
            fixture.tick();
            assertEquals(3, fixture.stand.brewTime);
            assertEquals(5, snapshot(fixture.stand));
            assertEquals(1, fixture.updates.size());
            assertEquals(1, events.constructed().size());
            fixture.stand.getItem(3).setCount(0);
            fixture.tick();
            assertEquals(0, fixture.stand.brewTime);
            assertEquals(1, events.constructed().size());
        }
    }

    @Test
    void changedBottleBitsRetainTheOriginalNonBrewingBlockEarlyReturn() throws ReflectiveOperationException {
        Fixture fixture = new Fixture();
        fixture.stand.getItems().set(0, new ItemStack(Items.STONE));
        BrewingStandBlockEntity.serverTick(fixture.level, fixture.pos, Blocks.STONE.defaultBlockState(), fixture.stand);
        assertEquals(1, snapshot(fixture.stand));
        assertEquals(0, fixture.updates.size());
    }

    private static int snapshot(BrewingStandBlockEntity stand) throws ReflectiveOperationException {
        Field field = BrewingStandBlockEntity.class.getDeclaredField("lastPotionCount");
        field.setAccessible(true);
        return field.getInt(stand);
    }

    private static final class Fixture {
        final Level level = mock(Level.class);
        final BlockPos pos = new BlockPos(1, 64, 2);
        final BrewingStandBlockEntity stand = new BrewingStandBlockEntity(this.pos, Blocks.BREWING_STAND.defaultBlockState());
        final List<BlockState> updates = new ArrayList<>();
        BlockState state = Blocks.BREWING_STAND.defaultBlockState();

        Fixture() {
            this.stand.setLevel(this.level);
            this.stand.fuel = 1;
            when(this.level.potionBrewing()).thenReturn(PotionBrewing.EMPTY);
            doAnswer(invocation -> {
                assertEquals(Block.UPDATE_CLIENTS, invocation.<Integer>getArgument(2).intValue());
                this.state = invocation.getArgument(1);
                this.updates.add(this.state);
                return true;
            }).when(this.level).setBlock(eq(this.pos), any(BlockState.class), anyInt());
        }

        void tick() {
            BrewingStandBlockEntity.serverTick(this.level, this.pos, this.state, this.stand);
        }
    }
}

package net.minecraft.world.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.latticemc.lattice.util.change_tracking.ChangeSubscriber;
import io.papermc.paper.event.entity.EntityEquipmentChangedEvent;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.component.PatchedDataComponentMap;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.attributes.AttributeMap;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import org.bukkit.craftbukkit.entity.CraftLivingEntity;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedConstruction;
import org.purpurmc.purpur.PurpurWorldConfig;

/** 使用真实物品和装备容器；Mock 世界、网络和事件分发，验证现有可见行为边界。 */
class LeavesEquipmentTrackingParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void unchangedEmptyEquipmentBecomesCleanAfterItsFirstScan() {
        EntityEquipment equipment = activeEquipment();
        consumeDirty(equipment);
        assertFalse(equipment.lattice$beginEquipmentScan());
    }

    @Test
    void notificationsReadTheCompletedCountAndComponentWrites() {
        ItemStack stack = new ItemStack(Items.STONE, 8);
        AtomicInteger observedCount = new AtomicInteger();
        List<Component> observedNames = new ArrayList<>();
        stack.lattice$subscribe((publisher, slot) -> {
            observedCount.set(publisher.getCount());
            observedNames.add(publisher.get(DataComponents.CUSTOM_NAME));
        }, 0);

        stack.setCount(7);
        Component name = Component.literal("after-write");
        stack.set(DataComponents.CUSTOM_NAME, name);

        assertEquals(7, observedCount.get());
        assertEquals(2, observedNames.size());
        assertEquals(name, observedNames.getLast());
    }

    @Test
    void subscriberPairsAreIdempotentAndDispatchUsesASnapshot() {
        ItemStack stack = new ItemStack(Items.STONE, 8);
        List<Integer> observed = new ArrayList<>();
        ChangeSubscriber<ItemStack> later = (publisher, slot) -> observed.add(slot);
        ChangeSubscriber<ItemStack> first = (publisher, slot) -> {
            observed.add(slot);
            publisher.lattice$unsubscribe(later, 2);
        };
        stack.lattice$subscribe(first, 1);
        stack.lattice$subscribe(later, 2);
        stack.lattice$subscribe(later, 2);
        stack.lattice$subscribe(later, 3);

        stack.setCount(7);
        assertEquals(List.of(1, 2, 3), observed);
        observed.clear();
        stack.setCount(6);
        assertEquals(List.of(1, 3), observed);
    }

    @ParameterizedTest
    @ValueSource(ints = {63, 1, 0, -1, Integer.MIN_VALUE})
    void countChangesKeepTheirSlotSubscriptionIncludingZeroAndNegativeCounts(int count) {
        EntityEquipment equipment = activeEquipment();
        ItemStack stack = new ItemStack(Items.STONE, 64);
        equipment.set(EquipmentSlot.MAINHAND, stack);
        consumeDirty(equipment);

        stack.setCount(count);
        consumeDirty(equipment);
        stack.setCount(32);
        consumeDirty(equipment);
        stack.set(DataComponents.CUSTOM_NAME, Component.literal("still-owned"));
        consumeDirty(equipment);
    }

    @Test
    void initiallyZeroCountStackCanBecomeNonemptyWithoutReplacingItsSlot() {
        EntityEquipment equipment = activeEquipment();
        ItemStack stack = new ItemStack(Items.STONE, 0);
        equipment.set(EquipmentSlot.MAINHAND, stack);
        consumeDirty(equipment);

        stack.setCount(5);
        assertEquals(5, stack.getCount());
        consumeDirty(equipment);
        CraftItemStack mirror = CraftItemStack.asCraftMirror(stack);
        mirror.setAmount(0);
        consumeDirty(equipment);
        mirror.setAmount(6);
        consumeDirty(equipment);
    }

    @Test
    void canonicalEmptyStackDoesNotGainOwnershipSubscribers() throws Exception {
        AtomicInteger changes = new AtomicInteger();
        ItemStack.EMPTY.lattice$subscribe((publisher, slot) -> changes.incrementAndGet(), 0);
        assertSame(null, field(ItemStack.class, "latticeSubscriber").get(ItemStack.EMPTY));
        assertEquals(0, changes.get());
    }

    @Test
    void oneStackInMultipleSlotsRetainsItsOtherSlotWhenOneIsReplaced() {
        EntityEquipment equipment = activeEquipment();
        ItemStack shared = new ItemStack(Items.STONE, 4);
        equipment.set(EquipmentSlot.MAINHAND, shared);
        equipment.set(EquipmentSlot.OFFHAND, shared);
        consumeDirty(equipment);

        equipment.set(EquipmentSlot.MAINHAND, ItemStack.EMPTY);
        consumeDirty(equipment);
        shared.setCount(3);
        consumeDirty(equipment);
        equipment.set(EquipmentSlot.OFFHAND, ItemStack.EMPTY);
        consumeDirty(equipment);
        shared.setCount(2);
        assertFalse(equipment.lattice$beginEquipmentScan());
    }

    @Test
    void equalReferenceReplacementAndClearKeepTheOwnershipBoundary() {
        EntityEquipment equipment = activeEquipment();
        ItemStack stack = new ItemStack(Items.STONE, 4);
        equipment.set(EquipmentSlot.MAINHAND, stack);
        consumeDirty(equipment);
        equipment.set(EquipmentSlot.MAINHAND, stack);
        consumeDirty(equipment);
        stack.setCount(3);
        consumeDirty(equipment);

        equipment.clear();
        consumeDirty(equipment);
        stack.setCount(2);
        stack.set(DataComponents.CUSTOM_NAME, Component.literal("detached"));
        assertFalse(equipment.lattice$beginEquipmentScan());
        assertTrue(equipment.has(EquipmentSlot.MAINHAND));
        assertSame(ItemStack.EMPTY, equipment.get(EquipmentSlot.MAINHAND));
    }

    @Test
    void setAllDetachesOldSlotsAndSubscribesEveryReplacementSlot() {
        EntityEquipment equipment = activeEquipment();
        EntityEquipment replacement = activeEquipment();
        ItemStack old = new ItemStack(Items.STONE, 4);
        ItemStack next = new ItemStack(Items.DIRT, 4);
        equipment.set(EquipmentSlot.MAINHAND, old);
        replacement.set(EquipmentSlot.HEAD, next);
        replacement.set(EquipmentSlot.OFFHAND, next);
        consumeDirty(equipment);

        equipment.setAll(replacement);
        consumeDirty(equipment);
        old.setCount(3);
        assertFalse(equipment.lattice$beginEquipmentScan());
        next.setCount(3);
        consumeDirty(equipment);
        equipment.set(EquipmentSlot.HEAD, ItemStack.EMPTY);
        consumeDirty(equipment);
        next.setCount(2);
        consumeDirty(equipment);
    }

    @Test
    void decodedEquipmentWaitsForOwnerBeforeSubscribing() throws Exception {
        ItemStack stack = new ItemStack(Items.STONE, 4);
        EnumMap<EquipmentSlot, ItemStack> slots = new EnumMap<>(EquipmentSlot.class);
        slots.put(EquipmentSlot.HEAD, stack);
        Constructor<EntityEquipment> constructor = EntityEquipment.class.getDeclaredConstructor(EnumMap.class);
        constructor.setAccessible(true);
        EntityEquipment equipment = constructor.newInstance(slots);
        assertSame(null, field(ItemStack.class, "latticeSubscriber").get(stack));
        equipment.lattice$setTracking(true);
        consumeDirty(equipment);

        stack.setCount(3);
        consumeDirty(equipment);
    }

    @Test
    void temporaryEquipmentDoesNotRemainSubscribedAfterLoadingIntoTheEntityOwner() throws Exception {
        EntityEquipment decoded = new EntityEquipment();
        ItemStack stack = new ItemStack(Items.STONE, 4);
        decoded.set(EquipmentSlot.MAINHAND, stack);
        assertSame(null, field(ItemStack.class, "latticeSubscriber").get(stack));
        EntityEquipment owner = activeEquipment();
        owner.setAll(decoded);
        consumeDirty(owner);

        owner.clear();
        assertSame(stack, decoded.get(EquipmentSlot.MAINHAND));
        assertSame(null, field(ItemStack.class, "latticeSubscriber").get(stack));
        assertSame(null, field(PatchedDataComponentMap.class, "latticeSubscriber")
            .get(field(ItemStack.class, "components").get(stack)));
    }

    @Test
    void nullEntriesKeepTheOriginalSetAndContainerFailureTiming() throws Exception {
        EntityEquipment equipment = activeEquipment();
        ItemStack stack = new ItemStack(Items.STONE);
        assertSame(ItemStack.EMPTY, equipment.set(EquipmentSlot.MAINHAND, stack));
        assertSame(stack, equipment.set(EquipmentSlot.MAINHAND, null));
        assertSame(null, equipment.get(EquipmentSlot.MAINHAND));
        assertTrue(equipment.has(EquipmentSlot.MAINHAND));
        assertThrows(NullPointerException.class, equipment::isEmpty);
        consumeDirty(equipment);
        stack.setCount(2);
        assertFalse(equipment.lattice$beginEquipmentScan());

        EnumMap<EquipmentSlot, ItemStack> slots = new EnumMap<>(EquipmentSlot.class);
        slots.put(EquipmentSlot.HEAD, null);
        Constructor<EntityEquipment> constructor = EntityEquipment.class.getDeclaredConstructor(EnumMap.class);
        constructor.setAccessible(true);
        EntityEquipment decoded = constructor.newInstance(slots);
        equipment.setAll(decoded);
        assertSame(null, equipment.get(EquipmentSlot.HEAD));
        equipment.clear();
        assertSame(ItemStack.EMPTY, equipment.get(EquipmentSlot.HEAD));
    }

    @Test
    void setAllWithItselfRetainsTheOriginalClearBehaviorAndDetachesTheStack() {
        EntityEquipment equipment = activeEquipment();
        ItemStack stack = new ItemStack(Items.STONE, 4);
        equipment.set(EquipmentSlot.MAINHAND, stack);
        consumeDirty(equipment);

        equipment.setAll(equipment);
        assertTrue(equipment.isEmpty());
        assertFalse(equipment.has(EquipmentSlot.MAINHAND));
        consumeDirty(equipment);
        stack.setCount(3);
        assertFalse(equipment.lattice$beginEquipmentScan());
    }

    @Test
    void failedSetAllPreservesTheOriginalClearAndInvalidatesItsNextScan() {
        EntityEquipment equipment = activeEquipment();
        ItemStack stack = new ItemStack(Items.STONE, 4);
        equipment.set(EquipmentSlot.MAINHAND, stack);
        consumeDirty(equipment);

        assertThrows(NullPointerException.class, () -> equipment.setAll(null));
        assertTrue(equipment.isEmpty());
        consumeDirty(equipment);
        stack.setCount(3);
        assertFalse(equipment.lattice$beginEquipmentScan());
    }

    @Test
    void componentSetRemoveRestoreClearAndSetAllInvalidateAfterWriting() {
        PatchedDataComponentMap components = new PatchedDataComponentMap(DataComponentMap.EMPTY);
        List<Component> values = new ArrayList<>();
        components.lattice$subscribe((publisher, slot) -> values.add(publisher.get(DataComponents.CUSTOM_NAME)), 0);
        Component name = Component.literal("component");
        DataComponentPatch patch = DataComponentPatch.builder().set(DataComponents.CUSTOM_NAME, name).build();

        components.set(DataComponents.CUSTOM_NAME, name);
        components.remove(DataComponents.CUSTOM_NAME);
        components.restorePatch(patch);
        components.clearPatch();
        components.applyPatch(patch);
        components.setAll(DataComponentMap.builder().set(DataComponents.CUSTOM_NAME, name).build());

        assertEquals(6, values.size());
        assertEquals(name, values.get(0));
        assertSame(null, values.get(1));
        assertEquals(name, values.get(2));
        assertSame(null, values.get(3));
        assertEquals(name, values.get(4));
        assertEquals(name, values.get(5));
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void partiallyAppliedComponentFailureStillInvalidatesItsObservers() {
        PatchedDataComponentMap components = new PatchedDataComponentMap(DataComponentMap.EMPTY);
        AtomicInteger changes = new AtomicInteger();
        components.lattice$subscribe((publisher, slot) -> changes.incrementAndGet(), 0);
        DataComponentType<Object> wrongType = (DataComponentType) DataComponents.MAX_STACK_SIZE;

        assertThrows(ClassCastException.class, () -> components.set(wrongType, "wrong-value-type"));
        assertEquals("wrong-value-type", components.get(wrongType));
        assertEquals(1, changes.get());
    }

    @Test
    void componentChangesReachEquipmentThroughEveryItemStackMutationEntry() {
        EntityEquipment equipment = activeEquipment();
        ItemStack stack = new ItemStack(Items.STONE);
        equipment.set(EquipmentSlot.MAINHAND, stack);
        consumeDirty(equipment);
        Component name = Component.literal("item");

        stack.set(DataComponents.CUSTOM_NAME, name);
        consumeDirty(equipment);
        stack.remove(DataComponents.CUSTOM_NAME);
        consumeDirty(equipment);
        stack.applyComponents(DataComponentPatch.builder().set(DataComponents.CUSTOM_NAME, name).build());
        consumeDirty(equipment);
        stack.restorePatch(DataComponentPatch.EMPTY);
        consumeDirty(equipment);
    }

    @Test
    @SuppressWarnings("deprecation")
    void setItemRebindsTheComponentPublisherAndLeavesOldMapDetached() throws Exception {
        EntityEquipment equipment = activeEquipment();
        ItemStack stack = new ItemStack(Items.STONE, 3);
        equipment.set(EquipmentSlot.MAINHAND, stack);
        PatchedDataComponentMap oldMap = (PatchedDataComponentMap) field(ItemStack.class, "components").get(stack);
        consumeDirty(equipment);

        stack.setItem(Items.DIRT);
        consumeDirty(equipment);
        assertSame(Items.DIRT, stack.getItem());
        assertEquals(3, stack.getCount());
        oldMap.set(DataComponents.CUSTOM_NAME, Component.literal("old-map"));
        assertFalse(equipment.lattice$beginEquipmentScan());
        stack.set(DataComponents.CUSTOM_NAME, Component.literal("new-map"));
        consumeDirty(equipment);
    }

    @Test
    void copiedStacksDoNotCopySubscriberOwnership() {
        EntityEquipment equipment = activeEquipment();
        ItemStack stack = new ItemStack(Items.STONE, 3);
        equipment.set(EquipmentSlot.MAINHAND, stack);
        ItemStack copy = stack.copy();
        consumeDirty(equipment);

        copy.setCount(2);
        copy.set(DataComponents.CUSTOM_NAME, Component.literal("copy"));
        assertFalse(equipment.lattice$beginEquipmentScan());
        stack.setCount(2);
        consumeDirty(equipment);
    }

    @Test
    void leavingAndReenteringTheLevelRebuildsTheCurrentSubscriptions() throws Exception {
        Fixture<LivingEntity> fixture = fixture(LivingEntity.class);
        ItemStack stack = new ItemStack(Items.STONE, 3);
        fixture.equipment.set(EquipmentSlot.MAINHAND, stack);
        consumeDirty(fixture.equipment);

        when(fixture.entity.moonrise$getSectionX()).thenReturn(Integer.MIN_VALUE);
        Class<?> noOpType = Class.forName("ca.spottedleaf.moonrise.patches.chunk_system.level.entity.EntityLookup$NoOpCallback");
        Field noOpInstance = field(noOpType, "INSTANCE");
        fixture.entity.setLevelCallback((EntityInLevelCallback) noOpInstance.get(null));
        consumeDirty(fixture.equipment);
        stack.setCount(2);
        assertFalse(field(EntityEquipment.class, "latticeEquipmentDirty").getBoolean(fixture.equipment));
        when(fixture.entity.moonrise$getSectionX()).thenReturn(0);
        fixture.entity.setLevelCallback(mock(EntityInLevelCallback.class));
        consumeDirty(fixture.equipment);
        stack.setCount(1);
        consumeDirty(fixture.equipment);
    }

    @Test
    void playersRetainTheirInventoryBackedEquipmentPath() throws Exception {
        Fixture<Player> fixture = fixture(Player.class);
        fixture.entity.setLevelCallback(mock(EntityInLevelCallback.class));
        assertFalse(field(EntityEquipment.class, "latticeTracking").getBoolean(fixture.equipment));
        consumeDirty(fixture.equipment);
        assertTrue(fixture.equipment.lattice$beginEquipmentScan());
        fixture.equipment.lattice$endEquipmentScan(true);
    }

    @Test
    void scansKeepExistingEventAndPacketPathsAndSkipAnUnchangedSecondScan() throws Exception {
        Fixture<LivingEntity> fixture = fixture(LivingEntity.class);
        fixture.equipment.set(EquipmentSlot.MAINHAND, new ItemStack(Items.STONE, 3));
        try (MockedConstruction<EntityEquipmentChangedEvent> events = events(() -> {})) {
            fixture.entity.detectEquipmentUpdates();
            assertEquals(1, events.constructed().size());
            verify(fixture.chunkSource).sendToTrackingPlayers(any(), any());

            clearInvocations(fixture.entity, fixture.chunkSource);
            fixture.entity.detectEquipmentUpdates();
            verify(fixture.entity, never()).getItemBySlot(any());
            verify(fixture.chunkSource, never()).sendToTrackingPlayers(any(), any());
            assertEquals(1, events.constructed().size());
        }
    }

    @Test
    void swappingHandsKeepsTheExistingSinglePacketAndSnapshots() throws Exception {
        Fixture<LivingEntity> fixture = fixture(LivingEntity.class);
        ItemStack mainHand = new ItemStack(Items.STONE, 3);
        ItemStack offHand = new ItemStack(Items.DIRT, 2);
        fixture.equipment.set(EquipmentSlot.MAINHAND, mainHand);
        fixture.equipment.set(EquipmentSlot.OFFHAND, offHand);
        try (MockedConstruction<EntityEquipmentChangedEvent> events = events(() -> {})) {
            fixture.entity.detectEquipmentUpdates();
            clearInvocations(fixture.chunkSource);
            fixture.equipment.set(EquipmentSlot.MAINHAND, offHand);
            fixture.equipment.set(EquipmentSlot.OFFHAND, mainHand);

            fixture.entity.detectEquipmentUpdates();
            fixture.entity.detectEquipmentUpdates();
            verify(fixture.chunkSource).sendToTrackingPlayers(any(), any());
            assertEquals(2, events.constructed().size());
            assertTrue(ItemStack.matches(offHand, fixture.lastEquipment.get(EquipmentSlot.MAINHAND)));
            assertTrue(ItemStack.matches(mainHand, fixture.lastEquipment.get(EquipmentSlot.OFFHAND)));
        }
    }

    @Test
    void eventCallbackChangesToAnEarlierSlotAreDetectedOnTheFollowingScan() throws Exception {
        Fixture<LivingEntity> fixture = fixture(LivingEntity.class);
        fixture.equipment.set(EquipmentSlot.HEAD, new ItemStack(Items.STONE));
        AtomicBoolean once = new AtomicBoolean();
        try (MockedConstruction<EntityEquipmentChangedEvent> events = events(() -> {
            if (once.compareAndSet(false, true)) {
                fixture.equipment.set(EquipmentSlot.MAINHAND, new ItemStack(Items.DIRT));
            }
        })) {
            fixture.entity.detectEquipmentUpdates();
            fixture.entity.detectEquipmentUpdates();
            fixture.entity.detectEquipmentUpdates();
            assertEquals(2, events.constructed().size());
            verify(fixture.chunkSource, times(2)).sendToTrackingPlayers(any(), any());
            assertSame(Items.DIRT, fixture.lastEquipment.get(EquipmentSlot.MAINHAND).getItem());
        }
    }

    @Test
    void nestedEquipmentScansKeepANeededFollowupScan() throws Exception {
        Fixture<LivingEntity> fixture = fixture(LivingEntity.class);
        fixture.equipment.set(EquipmentSlot.HEAD, new ItemStack(Items.STONE));
        AtomicBoolean once = new AtomicBoolean();
        try (MockedConstruction<EntityEquipmentChangedEvent> events = events(() -> {
            if (once.compareAndSet(false, true)) {
                fixture.equipment.set(EquipmentSlot.MAINHAND, new ItemStack(Items.DIRT));
                fixture.entity.detectEquipmentUpdates();
            }
        })) {
            fixture.entity.detectEquipmentUpdates();
            assertTrue(field(EntityEquipment.class, "latticeEquipmentDirty").getBoolean(fixture.equipment));
            fixture.entity.detectEquipmentUpdates();
            assertFalse(fixture.equipment.lattice$beginEquipmentScan());
            assertEquals(2, events.constructed().size());
            assertSame(Items.DIRT, fixture.lastEquipment.get(EquipmentSlot.MAINHAND).getItem());
        }
    }

    @Test
    void failedScansPreserveTheOriginalExceptionAndRemainDirty() throws Exception {
        Fixture<LivingEntity> fixture = fixture(LivingEntity.class);
        IllegalStateException failure = new IllegalStateException("equipment-test-failure");
        doThrow(failure).when(fixture.entity).equipmentHasChanged(any(), any());
        assertSame(failure, assertThrows(IllegalStateException.class, fixture.entity::detectEquipmentUpdates));
        doReturn(false).when(fixture.entity).equipmentHasChanged(any(), any());
        clearInvocations(fixture.entity);

        fixture.entity.detectEquipmentUpdates();
        verify(fixture.entity, times(EquipmentSlot.VALUES.size())).getItemBySlot(any());
        assertFalse(fixture.equipment.lattice$beginEquipmentScan());
    }

    @Test
    void noTickArmorStandKeepsItsExistingDirtyGateAndCallbackUpdates() throws Exception {
        Fixture<ArmorStand> fixture = fixture(ArmorStand.class);
        field(Level.class, "purpurConfig").set(fixture.level, mock(PurpurWorldConfig.class));
        fixture.entity.canTick = false;
        doCallRealMethod().when(fixture.entity).tick();
        doCallRealMethod().when(fixture.entity).setItemSlot(any(), any(), anyBoolean());
        fixture.entity.setItemSlot(EquipmentSlot.HEAD, new ItemStack(Items.STONE), true);
        AtomicBoolean once = new AtomicBoolean();
        try (MockedConstruction<EntityEquipmentChangedEvent> events = events(() -> {
            if (once.compareAndSet(false, true)) {
                fixture.entity.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.DIRT), true);
            }
        })) {
            fixture.entity.tick();
            fixture.entity.tick();
            fixture.entity.tick();
            assertEquals(2, events.constructed().size());
            verify(fixture.chunkSource, times(2)).sendToTrackingPlayers(any(), any());
            assertFalse(field(ArmorStand.class, "noTickEquipmentDirty").getBoolean(fixture.entity));
        }
    }

    private static EntityEquipment activeEquipment() {
        EntityEquipment equipment = new EntityEquipment();
        equipment.lattice$setTracking(true);
        return equipment;
    }

    private static void consumeDirty(EntityEquipment equipment) {
        assertTrue(equipment.lattice$beginEquipmentScan());
        equipment.lattice$endEquipmentScan(true);
    }

    private static Field field(Class<?> type, String name) throws Exception {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static MockedConstruction<EntityEquipmentChangedEvent> events(Runnable callback) {
        return mockConstruction(EntityEquipmentChangedEvent.class, (event, context) -> {
            when(event.callEvent()).thenAnswer(invocation -> {
                callback.run();
                return true;
            });
        });
    }

    private static <T extends LivingEntity> Fixture<T> fixture(Class<T> type) throws Exception {
        T entity = mock(type);
        EntityEquipment equipment = activeEquipment();
        EnumMap<EquipmentSlot, ItemStack> lastEquipment = new EnumMap<>(EquipmentSlot.class);
        for (EquipmentSlot slot : EquipmentSlot.VALUES) {
            lastEquipment.put(slot, ItemStack.EMPTY);
        }
        ServerLevel level = mock(ServerLevel.class);
        ServerChunkCache chunkSource = mock(ServerChunkCache.class);
        AttributeMap attributes = mock(AttributeMap.class);
        field(LivingEntity.class, "equipment").set(entity, equipment);
        field(LivingEntity.class, "lastEquipmentItems").set(entity, lastEquipment);
        field(LivingEntity.class, "attributes").set(entity, attributes);
        when(entity.level()).thenReturn(level);
        when(level.getChunkSource()).thenReturn(chunkSource);
        when(entity.getAttributes()).thenReturn(attributes);
        when(entity.getBukkitLivingEntity()).thenReturn(mock(CraftLivingEntity.class));
        when(entity.getItemBySlot(any())).thenAnswer(invocation -> equipment.get(invocation.getArgument(0)));
        doCallRealMethod().when(entity).equipmentHasChanged(any(), any());
        doCallRealMethod().when(entity).detectEquipmentUpdates();
        doCallRealMethod().when(entity).lattice$setEquipmentTracking(anyBoolean());
        doCallRealMethod().when(entity).setLevelCallback(any());
        return new Fixture<>(entity, equipment, lastEquipment, level, chunkSource);
    }

    private record Fixture<T extends LivingEntity>(T entity, EntityEquipment equipment,
                                                   EnumMap<EquipmentSlot, ItemStack> lastEquipment,
                                                   ServerLevel level, ServerChunkCache chunkSource) {
    }
}

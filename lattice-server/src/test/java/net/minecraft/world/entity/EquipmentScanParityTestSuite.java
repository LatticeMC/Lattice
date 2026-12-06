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

import io.papermc.paper.event.entity.EntityEquipmentChangedEvent;
import java.lang.reflect.Field;
import java.util.EnumMap;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.SharedConstants;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.attributes.AttributeMap;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import org.bukkit.craftbukkit.entity.CraftLivingEntity;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;
import org.purpurmc.purpur.PurpurWorldConfig;

/** 使用真实物品和装备容器；Mock 世界、网络和事件分发，验证现有可见行为边界。 */
class EquipmentScanParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void unchangedEquipmentDoesNotPublishAnotherEventOrPacket() throws Exception {
        Fixture<LivingEntity> fixture = fixture(LivingEntity.class);
        fixture.equipment.set(EquipmentSlot.MAINHAND, new ItemStack(Items.STONE, 3));
        try (MockedConstruction<EntityEquipmentChangedEvent> events = events(() -> {})) {
            fixture.entity.detectEquipmentUpdates();
            assertEquals(1, events.constructed().size());
            verify(fixture.chunkSource).sendToTrackingPlayers(any(), any());

            clearInvocations(fixture.entity, fixture.chunkSource);
            fixture.entity.detectEquipmentUpdates();
            verify(fixture.chunkSource, never()).sendToTrackingPlayers(any(), any());
            assertEquals(1, events.constructed().size());
        }
    }

    @Test
    void inPlaceCountAndComponentChangesUpdateSnapshotsAndSendPackets() throws Exception {
        Fixture<LivingEntity> fixture = fixture(LivingEntity.class);
        ItemStack stack = new ItemStack(Items.STONE, 3);
        fixture.equipment.set(EquipmentSlot.MAINHAND, stack);
        try (MockedConstruction<EntityEquipmentChangedEvent> events = events(() -> {})) {
            fixture.entity.detectEquipmentUpdates();
            stack.setCount(4);
            fixture.entity.detectEquipmentUpdates();
            assertEquals(4, fixture.lastEquipment.get(EquipmentSlot.MAINHAND).getCount());

            stack.set(DataComponents.CUSTOM_NAME, Component.literal("new name"));
            fixture.entity.detectEquipmentUpdates();
            fixture.entity.detectEquipmentUpdates();
            assertTrue(ItemStack.matches(stack, fixture.lastEquipment.get(EquipmentSlot.MAINHAND)));
            assertEquals(3, events.constructed().size());
            verify(fixture.chunkSource, times(3)).sendToTrackingPlayers(any(), any());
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
    void failedScansPreserveTheOriginalExceptionAndCanRetry() throws Exception {
        Fixture<LivingEntity> fixture = fixture(LivingEntity.class);
        IllegalStateException failure = new IllegalStateException("equipment-test-failure");
        doThrow(failure).when(fixture.entity).equipmentHasChanged(any(), any());
        assertSame(failure, assertThrows(IllegalStateException.class, fixture.entity::detectEquipmentUpdates));
        doReturn(false).when(fixture.entity).equipmentHasChanged(any(), any());
        clearInvocations(fixture.entity);

        fixture.entity.detectEquipmentUpdates();
        verify(fixture.entity, times(EquipmentSlot.VALUES.size())).getItemBySlot(any());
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
        EntityEquipment equipment = new EntityEquipment();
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
        return new Fixture<>(entity, equipment, lastEquipment, level, chunkSource);
    }

    private record Fixture<T extends LivingEntity>(T entity, EntityEquipment equipment,
                                                   EnumMap<EquipmentSlot, ItemStack> lastEquipment,
                                                   ServerLevel level, ServerChunkCache chunkSource) {
    }
}

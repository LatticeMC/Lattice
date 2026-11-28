package net.minecraft.advancements.criterion;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.minecraft.SharedConstants;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class InventoryChangeTriggerListenerGateParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void absentAndEmptyListenersNeverReadInventory() throws ReflectiveOperationException {
        InventoryChangeTrigger trigger = new InventoryChangeTrigger();
        ServerPlayer player = mock(ServerPlayer.class);
        PlayerAdvancements advancements = mock(PlayerAdvancements.class);
        when(player.getAdvancements()).thenReturn(advancements);
        Map<SimpleCriterionTrigger<?>, Set<CriterionTrigger.Listener<?>>> data = new IdentityHashMap<>();
        Field field = PlayerAdvancements.class.getDeclaredField("criterionData");
        field.setAccessible(true);
        field.set(advancements, data);
        Inventory inventory = mock(Inventory.class);
        ItemStack stack = mock(ItemStack.class);

        trigger.trigger(player, inventory, stack);
        data.put(trigger, Set.of());
        trigger.trigger(player, inventory, stack);

        verify(player, times(2)).getAdvancements();
        verifyNoInteractions(inventory, stack);
    }

    @Test
    void registeredListenerReceivesOriginalSlotCountsWithOneAdvancementLookup() throws ReflectiveOperationException {
        InventoryChangeTrigger trigger = new InventoryChangeTrigger();
        ServerPlayer player = mock(ServerPlayer.class);
        PlayerAdvancements advancements = mock(PlayerAdvancements.class);
        when(player.getAdvancements()).thenReturn(advancements);
        Map<SimpleCriterionTrigger<?>, Set<CriterionTrigger.Listener<?>>> data = new IdentityHashMap<>();
        Field field = PlayerAdvancements.class.getDeclaredField("criterionData");
        field.setAccessible(true);
        field.set(advancements, data);
        InventoryChangeTrigger.TriggerInstance instance = mock(InventoryChangeTrigger.TriggerInstance.class);
        when(instance.player()).thenReturn(Optional.empty());
        Inventory inventory = mock(Inventory.class);
        ItemStack full = mock(ItemStack.class);
        ItemStack partial = mock(ItemStack.class);
        when(full.getCount()).thenReturn(64);
        when(full.getMaxStackSize()).thenReturn(64);
        when(partial.getCount()).thenReturn(3);
        when(partial.getMaxStackSize()).thenReturn(64);
        when(inventory.getContainerSize()).thenReturn(3);
        when(inventory.getItem(0)).thenReturn(ItemStack.EMPTY);
        when(inventory.getItem(1)).thenReturn(full);
        when(inventory.getItem(2)).thenReturn(partial);
        when(instance.matches(inventory, partial, 1, 1, 2)).thenReturn(true);
        data.put(trigger, Set.of(new CriterionTrigger.Listener<>(instance, null, "slot-counts")));

        trigger.trigger(player, inventory, partial);

        verify(player).getAdvancements();
        verify(inventory, times(3)).getItem(anyInt());
        verify(instance).matches(inventory, partial, 1, 1, 2);
        verify(advancements).award(null, "slot-counts");
    }

    @Test
    void listenerGatePrecedesTheInventorySlotScanAndReusesTheLookup() throws IOException {
        String inventoryTrigger = readGeneratedSource("net/minecraft/advancements/criterion/InventoryChangeTrigger.java");
        String simpleTrigger = readGeneratedSource("net/minecraft/advancements/criterion/SimpleCriterionTrigger.java");

        int listenerLookup = inventoryTrigger.indexOf("this.getListeners(advancements)");
        int emptyGate = inventoryTrigger.indexOf("if (listeners == null || listeners.isEmpty())");
        int scan = inventoryTrigger.indexOf("inventory.getContainerSize()");
        assertTrue(listenerLookup >= 0 && emptyGate > listenerLookup && scan > emptyGate);
        assertTrue(inventoryTrigger.contains("PlayerAdvancements advancements = player.getAdvancements();"));
        assertTrue(inventoryTrigger.contains("this.trigger(player, advancements, inventory, stack, i, i1, i2, listeners);"));
        assertTrue(
            inventoryTrigger.contains(
                "this.trigger(player, advancements, instance -> instance.matches(inventory, stack, full, empty, occupied), listeners);"
            )
        );
        assertTrue(simpleTrigger.contains("protected final Set<CriterionTrigger.Listener<T>> getListeners(PlayerAdvancements advancements)"));
        assertTrue(simpleTrigger.contains("this.trigger(player, advancements, testTrigger, this.getListeners(advancements));"));
    }

    private static String readGeneratedSource(String relativePath) throws IOException {
        Path current = Path.of("").toAbsolutePath();
        while (current != null) {
            Path source = current.resolve("lattice-server/src/minecraft/java").resolve(relativePath);
            if (Files.isRegularFile(source)) {
                return Files.readString(source);
            }
            current = current.getParent();
        }
        throw new AssertionError("could not locate generated " + relativePath);
    }
}

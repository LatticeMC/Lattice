package net.minecraft.advancements.criterion;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class InventoryChangeTriggerListenerGateParityTestSuite {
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

package org.bukkit.craftbukkit;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class OptimizedCollectionsParityTestSuite {
    @Test
    void privateCraftBukkitLookupTablesUseEnumOrIdentityMaps() throws IOException {
        assertContains("block/CraftBlockStates.java", "new java.util.EnumMap<>(Material.class)");
        assertContains("block/CraftBlockStates.java", "new java.util.IdentityHashMap<>()");
        assertContains("boss/CraftBossBar.java", "new java.util.EnumMap<>(BarFlag.class)");
        assertContains("entity/CraftEntityTypes.java", "new java.util.IdentityHashMap<>()");
        assertContains("entity/CraftEntityTypes.java", "new java.util.EnumMap<>(EntityType.class)");
        assertContains("inventory/util/CraftInventoryCreator.java", "new java.util.EnumMap<>(InventoryType.class)");
    }

    private static void assertContains(String relativePath, String expected) throws IOException {
        Path source = findPaperServer().resolve("src/main/java/org/bukkit/craftbukkit").resolve(relativePath);
        assertTrue(Files.readString(source).contains(expected), () -> source + " should contain " + expected);
    }

    private static Path findPaperServer() {
        Path current = Path.of("").toAbsolutePath();
        while (current != null) {
            Path paperServer = current.resolve("paper-server");
            if (Files.isDirectory(paperServer)) {
                return paperServer;
            }
            current = current.getParent();
        }
        throw new AssertionError("could not locate generated paper-server");
    }
}

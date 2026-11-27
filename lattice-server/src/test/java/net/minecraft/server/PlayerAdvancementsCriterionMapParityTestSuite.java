package net.minecraft.server;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import it.unimi.dsi.fastutil.objects.Reference2ReferenceOpenHashMap;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PlayerAdvancementsCriterionMapParityTestSuite {
    @Test
    void criterionDataUsesReferenceIdentityForEqualButDistinctKeys() {
        Map<EqualKey, Object> criterionData = new Reference2ReferenceOpenHashMap<>();
        EqualKey first = new EqualKey("inventory_changed");
        EqualKey equalButDistinct = new EqualKey("inventory_changed");
        Object listeners = new Object();

        criterionData.put(first, listeners);

        assertSame(listeners, criterionData.get(first));
        assertFalse(criterionData.containsKey(equalButDistinct));
        assertTrue(first.equals(equalButDistinct));
    }

    @Test
    void playerAdvancementsConstructsTheReferenceMap() throws IOException {
        String source = Files.readString(findSource());

        assertTrue(source.contains("new it.unimi.dsi.fastutil.objects.Reference2ReferenceOpenHashMap<>()"));
        assertFalse(source.contains("criterionData = new java.util.IdentityHashMap<>()"));
    }

    private static Path findSource() {
        Path current = Path.of("").toAbsolutePath();
        while (current != null) {
            Path source = current.resolve("lattice-server/src/minecraft/java/net/minecraft/server/PlayerAdvancements.java");
            if (Files.isRegularFile(source)) {
                return source;
            }
            current = current.getParent();
        }
        throw new AssertionError("could not locate generated PlayerAdvancements.java");
    }

    private record EqualKey(String value) {}
}

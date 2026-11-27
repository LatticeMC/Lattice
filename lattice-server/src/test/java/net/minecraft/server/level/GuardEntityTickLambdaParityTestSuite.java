package net.minecraft.server.level;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class GuardEntityTickLambdaParityTestSuite {
    @Test
    void serverLevelInlinesTheExistingGuardSemanticsAtTheEntityTickCallSite() throws IOException {
        String source = Files.readString(findSource());

        assertFalse(source.contains("this.guardEntityTick(this::tickNonPassenger, entity);"));
        assertTrue(source.contains("this.tickNonPassenger(entity);"));
        assertTrue(source.contains("Entity threw exception at %s:%s,%s,%s"));
        assertTrue(source.contains("ServerExceptionEvent"));
        assertTrue(source.contains("entity.discard(org.bukkit.event.entity.EntityRemoveEvent.Cause.DISCARD);"));
        assertTrue(source.contains("this.moonrise$midTickTasks(); // Paper - rewrite chunk system"));
    }

    private static Path findSource() {
        Path current = Path.of("").toAbsolutePath();
        while (current != null) {
            Path source = current.resolve("lattice-server/src/minecraft/java/net/minecraft/server/level/ServerLevel.java");
            if (Files.isRegularFile(source)) {
                return source;
            }
            current = current.getParent();
        }
        throw new AssertionError("could not locate generated ServerLevel.java");
    }
}

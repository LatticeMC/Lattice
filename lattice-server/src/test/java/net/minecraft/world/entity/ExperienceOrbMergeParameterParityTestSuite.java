package net.minecraft.world.entity;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ExperienceOrbMergeParameterParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void cachedParametersPreserveMergeGroupingAndValueChecks() throws ReflectiveOperationException {
        ExperienceOrb matching = mock(ExperienceOrb.class);
        when(matching.isRemoved()).thenReturn(false);
        when(matching.getId()).thenReturn(26);
        when(matching.getValue()).thenReturn(7);

        ExperienceOrb wrongGroup = mock(ExperienceOrb.class);
        when(wrongGroup.isRemoved()).thenReturn(false);
        when(wrongGroup.getId()).thenReturn(27);
        when(wrongGroup.getValue()).thenReturn(7);

        ExperienceOrb wrongValue = mock(ExperienceOrb.class);
        when(wrongValue.isRemoved()).thenReturn(false);
        when(wrongValue.getId()).thenReturn(26);
        when(wrongValue.getValue()).thenReturn(3);

        ExperienceOrb removed = mock(ExperienceOrb.class);
        when(removed.isRemoved()).thenReturn(true);

        assertTrue(canMerge(matching, 2, 7, 8));
        assertFalse(canMerge(wrongGroup, 2, 7, 8));
        assertFalse(canMerge(wrongValue, 2, 7, 8));
        assertFalse(canMerge(removed, 2, 7, 8));
    }

    @Test
    void cachedConfigurationPreservesTheSingleRandomDrawBeforeTheEntityQuery() throws IOException {
        String source = Files.readString(findSource());

        assertTrue(source.contains("int groupsPerArea = io.papermc.paper.configuration.GlobalConfiguration.get().misc.xpOrbGroupsPerArea.or(ORB_GROUPS_PER_AREA);"));
        assertTrue(source.contains("int randomInt = level.getRandom().nextInt(groupsPerArea);"));
        assertTrue(source.contains("canMerge(experienceOrb1, randomInt, amount, groupsPerArea)"));
        assertFalse(source.contains("level.getRandom().nextInt(io.papermc.paper.configuration.GlobalConfiguration.get()"));
    }

    private static boolean canMerge(ExperienceOrb orb, int id, int value, int groupsPerArea) throws ReflectiveOperationException {
        Method method = ExperienceOrb.class.getDeclaredMethod("canMerge", ExperienceOrb.class, int.class, int.class, int.class);
        method.setAccessible(true);
        return (boolean)method.invoke(null, orb, id, value, groupsPerArea);
    }

    private static Path findSource() {
        Path current = Path.of("").toAbsolutePath();
        while (current != null) {
            Path source = current.resolve("lattice-server/src/minecraft/java/net/minecraft/world/entity/ExperienceOrb.java");
            if (Files.isRegularFile(source)) {
                return source;
            }
            current = current.getParent();
        }
        throw new AssertionError("could not locate generated ExperienceOrb.java");
    }
}

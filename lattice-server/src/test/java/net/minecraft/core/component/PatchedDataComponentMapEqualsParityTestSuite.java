package net.minecraft.core.component;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.SharedConstants;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class PatchedDataComponentMapEqualsParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void equalMapsRemainEqualWhenTheyShareCopyOnWritePatch() {
        PatchedDataComponentMap original = new PatchedDataComponentMap(DataComponentMap.EMPTY);
        original.set(DataComponents.CUSTOM_NAME, Component.literal("name"));
        PatchedDataComponentMap copy = original.copy();

        assertTrue(original.equals(copy));
        assertTrue(copy.equals(original));
        assertEquals(original.hashCode(), copy.hashCode());
    }

    @Test
    void patchSizeAndContentRemainPartOfEquality() {
        PatchedDataComponentMap empty = new PatchedDataComponentMap(DataComponentMap.EMPTY);
        PatchedDataComponentMap named = new PatchedDataComponentMap(DataComponentMap.EMPTY);
        named.set(DataComponents.CUSTOM_NAME, Component.literal("name"));
        PatchedDataComponentMap differentName = new PatchedDataComponentMap(DataComponentMap.EMPTY);
        differentName.set(DataComponents.CUSTOM_NAME, Component.literal("other"));

        assertFalse(empty.equals(named));
        assertFalse(named.equals(empty));
        assertFalse(named.equals(differentName));
        assertFalse(named.equals("not a component map"));
    }
}

package org.bukkit.craftbukkit.inventory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.papermc.paper.persistence.PaperPersistentDataContainerView;
import java.lang.reflect.Method;
import net.minecraft.SharedConstants;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import org.bukkit.NamespacedKey;
import org.bukkit.persistence.PersistentDataType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class CraftItemStackPdcViewParityTestSuite {
    private static Method getPdcTag;

    @BeforeAll
    static void bootstrap() throws ReflectiveOperationException {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        getPdcTag = CraftItemStack.class.getDeclaredMethod("getPdcTag");
        getPdcTag.setAccessible(true);
    }

    @Test
    void missingPdcKeepsTheEmptyViewContractWithoutBackingTagAllocation() throws ReflectiveOperationException {
        final CraftItemStack stack = CraftItemStack.asCraftMirror(new net.minecraft.world.item.ItemStack(Items.STONE));
        final PaperPersistentDataContainerView view = (PaperPersistentDataContainerView) stack.getPersistentDataContainer();
        final NamespacedKey key = new NamespacedKey("lattice", "missing");

        assertNull(getPdcTag.invoke(stack));
        assertEquals(0, view.getSize());
        assertTrue(view.isEmpty());
        assertTrue(view.getKeys().isEmpty());
        assertFalse(view.has(key));
        assertNull(view.get(key, PersistentDataType.INTEGER));
        assertTrue(view.toTagCompound().isEmpty());
    }

    @Test
    void existingPdcRemainsReadableThroughTheView() throws ReflectiveOperationException {
        final CompoundTag pdc = new CompoundTag();
        pdc.putInt("lattice:value", 42);
        final CompoundTag customData = new CompoundTag();
        customData.put(CraftItemStack.PDC_CUSTOM_DATA_KEY, pdc);

        final net.minecraft.world.item.ItemStack handle = new net.minecraft.world.item.ItemStack(Items.STONE);
        handle.set(DataComponents.CUSTOM_DATA, CustomData.of(customData));
        final CraftItemStack stack = CraftItemStack.asCraftMirror(handle);
        final PaperPersistentDataContainerView view = (PaperPersistentDataContainerView) stack.getPersistentDataContainer();
        final NamespacedKey key = new NamespacedKey("lattice", "value");

        assertNotNull(getPdcTag.invoke(stack));
        assertEquals(1, view.getSize());
        assertFalse(view.isEmpty());
        assertTrue(view.has(key, PersistentDataType.INTEGER));
        assertEquals(42, view.get(key, PersistentDataType.INTEGER));
        assertEquals(42, view.toTagCompound().getInt("lattice:value").orElseThrow());
    }
}

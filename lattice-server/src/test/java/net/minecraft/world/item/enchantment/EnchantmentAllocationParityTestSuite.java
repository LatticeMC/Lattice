package net.minecraft.world.item.enchantment;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertIterableEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import it.unimi.dsi.fastutil.objects.Object2IntAVLTreeMap;
import java.util.ArrayList;
import java.util.Comparator;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class EnchantmentAllocationParityTestSuite {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void skipsDamageContextWhenNoDamageImmunityEffectsExist() {
        Entity entity = mock(Entity.class);
        DamageSource damageSource = mock(DamageSource.class);

        assertFalse(emptyEffectsEnchantment().isImmuneToDamage(null, 1, entity, damageSource));

        verifyNoInteractions(entity, damageSource);
    }

    @Test
    void skipsEntityContextWhenNoTickEffectsExist() {
        Entity entity = mock(Entity.class);

        emptyEffectsEnchantment().tick(null, 1, null, entity);

        verifyNoInteractions(entity);
    }

    @Test
    void helperEntrySetUsesBackingSortedViewWhilePublicEntrySetRemainsReadOnly() {
        Object2IntAVLTreeMap<Holder<Enchantment>> entries = new Object2IntAVLTreeMap<>(Comparator.comparing(Holder::getRegisteredName));
        @SuppressWarnings("unchecked")
        Holder<Enchantment> holder = mock(Holder.class);
        when(holder.getRegisteredName()).thenReturn("test:allocation_parity");
        entries.put(holder, 1);
        ItemEnchantments enchantments = new ItemEnchantments(entries);

        assertSame(entries.object2IntEntrySet(), enchantments.lattice$entrySet());
        assertIterableEquals(new ArrayList<>(enchantments.entrySet()), new ArrayList<>(enchantments.lattice$entrySet()));
        assertThrows(UnsupportedOperationException.class, () -> enchantments.entrySet().clear());
    }

    private static Enchantment emptyEffectsEnchantment() {
        return new Enchantment(null, null, null, DataComponentMap.EMPTY);
    }
}

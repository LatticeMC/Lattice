package net.minecraft.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.serialization.Lifecycle;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.TagKey;
import net.minecraft.tags.TagLoader;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.material.Fluid;
import org.junit.jupiter.api.Test;

class HolderTagLookupTest {
    @Test
    void referenceTagLookupPreservesMembershipSemantics() {
        ResourceKey<Registry<Object>> registryKey = ResourceKey.createRegistryKey(Identifier.withDefaultNamespace("lattice_test_registry"));
        HolderOwner<Object> owner = new HolderOwner<>() {};
        Holder.Reference<Object> holder = Holder.Reference.createIntrusive(owner, new Object());
        TagKey<Object> member = TagKey.create(registryKey, Identifier.withDefaultNamespace("lattice_test_member"));
        TagKey<Object> absent = TagKey.create(registryKey, Identifier.withDefaultNamespace("lattice_test_absent"));

        holder.bindTags(List.of(member));

        assertTrue(holder.is(member));
        assertFalse(holder.is(absent));
        assertTrue(holder.tags().anyMatch(member::equals));
    }

    @Test
    void movementTagsTrackTheCurrentBlockBinding() {
        Holder.Reference<Block> holder = standalone(Registries.BLOCK);
        assertEquals("Tags not bound", assertThrows(IllegalStateException.class, () -> holder.is(BlockTags.FENCES)).getMessage());

        holder.bindTags(List.of(BlockTags.FENCES, BlockTags.CLIMBABLE, BlockTags.BEDS));
        assertTrue(holder.is(BlockTags.FENCES));
        assertFalse(holder.is(BlockTags.WALLS));
        assertTrue(holder.is(BlockTags.CLIMBABLE));
        assertTrue(holder.is(BlockTags.BEDS));
        assertEquals(Set.of(BlockTags.FENCES, BlockTags.CLIMBABLE, BlockTags.BEDS), Set.copyOf(holder.tags().toList()));

        holder.bindTags(List.of(BlockTags.WALLS));
        assertFalse(holder.is(BlockTags.FENCES));
        assertTrue(holder.is(BlockTags.WALLS));
        assertFalse(holder.is(BlockTags.CLIMBABLE));
        assertFalse(holder.is(BlockTags.BEDS));
        assertEquals(List.of(BlockTags.WALLS), holder.tags().toList());
    }

    @Test
    void waterTagTracksTheCurrentFluidBinding() {
        Holder.Reference<Fluid> holder = standalone(Registries.FLUID);
        holder.bindTags(List.of(FluidTags.LAVA));
        assertFalse(holder.is(FluidTags.WATER));
        assertTrue(holder.is(FluidTags.LAVA));

        holder.bindTags(List.of(FluidTags.WATER));
        assertTrue(holder.is(FluidTags.WATER));
        assertFalse(holder.is(FluidTags.LAVA));
        assertEquals(List.of(FluidTags.WATER), holder.tags().toList());

        holder.bindTags(List.of());
        assertFalse(holder.is(FluidTags.WATER));
        assertEquals(0, holder.tags().count());
    }

    @Test
    @SuppressWarnings("deprecation")
    void movementTagLookupStillUsesKeyIdentity() {
        Holder.Reference<Block> holder = standalone(Registries.BLOCK);
        TagKey<Block> distinctFences = new TagKey<>(Registries.BLOCK, BlockTags.FENCES.location());
        assertEquals(BlockTags.FENCES, distinctFences);

        holder.bindTags(List.of(distinctFences));
        assertFalse(holder.is(BlockTags.FENCES));
        assertTrue(holder.is(distinctFences));
    }

    @Test
    void registryReloadPublishesMovementTagsOnApply() {
        // Use the block registry key with local test values to exercise the real tag binding path.
        ResourceKey<Registry<Object>> key = ResourceKey.createRegistryKey(Registries.BLOCK.identifier());
        TagKey<Object> fences = TagKey.create(key, BlockTags.FENCES.location());
        TagKey<Object> walls = TagKey.create(key, BlockTags.WALLS.location());
        assertSame(BlockTags.FENCES, fences);
        assertSame(BlockTags.WALLS, walls);
        MappedRegistry<Object> registry = new MappedRegistry<>(key, Lifecycle.stable());
        Holder.Reference<Object> first = registry.register(
            ResourceKey.create(key, Identifier.withDefaultNamespace("lattice_test_first")), new Object(), RegistrationInfo.BUILT_IN
        );
        Holder.Reference<Object> second = registry.register(
            ResourceKey.create(key, Identifier.withDefaultNamespace("lattice_test_second")), new Object(), RegistrationInfo.BUILT_IN
        );
        registry.bindTag(fences, List.of(first));
        registry.bindTag(walls, List.of());
        registry.freeze();

        Registry.PendingTags<Object> pending = registry.prepareTagReload(new TagLoader.LoadResult<>(key, Map.of(walls, List.of(second))));
        assertTrue(first.is(fences));
        assertFalse(second.is(walls));

        pending.apply();
        assertFalse(first.is(fences));
        assertEquals(0, first.tags().count());
        assertTrue(second.is(walls));
        assertSame(walls, second.tags().toList().getFirst());
    }

    private static <T> Holder.Reference<T> standalone(ResourceKey<Registry<T>> registry) {
        return Holder.Reference.createStandAlone(
            new HolderOwner<>() {}, ResourceKey.create(registry, Identifier.withDefaultNamespace("lattice_test_value"))
        );
    }
}

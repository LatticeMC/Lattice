package org.bukkit.craftbukkit.block.data;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.properties.Property;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class CraftBlockDataStateStringParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void stateStringPreservesTheNormalBlockStateFormat() {
        final CraftBlockData stone = CraftBlockData.fromData(Blocks.STONE.defaultBlockState());
        final CraftBlockData chest = CraftBlockData.fromData(
            Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, net.minecraft.core.Direction.EAST)
        );

        assertEquals("minecraft:stone", stone.getAsString());
        assertEquals("minecraft:chest[facing=east,type=single,waterlogged=false]", chest.getAsString());
    }

    @Test
    void stateStringUsesTheProvidedMapIterationOrder() {
        final net.minecraft.world.level.block.state.BlockState state = Blocks.CHEST.defaultBlockState()
            .setValue(ChestBlock.FACING, net.minecraft.core.Direction.EAST);
        final CraftBlockData craft = CraftBlockData.fromData(state);
        final List<Map.Entry<Property<?>, Comparable<?>>> entries = new ArrayList<>(state.getValues().entrySet());
        final Map<Property<?>, Comparable<?>> reversed = new LinkedHashMap<>();

        Collections.reverse(entries);
        for (final Map.Entry<Property<?>, Comparable<?>> entry : entries) {
            reversed.put(entry.getKey(), entry.getValue());
        }

        assertEquals("minecraft:chest[waterlogged=false,type=single,facing=east]", craft.toString(reversed));
    }
}

package net.minecraft.world.level.block.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import net.minecraft.SharedConstants;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class BlockEntityTypeValidityParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void directBlockOwnerLookupMatchesDeclaredValidBlocks() {
        for (BlockEntityType<?> type : BuiltInRegistries.BLOCK_ENTITY_TYPE) {
            for (Block block : BuiltInRegistries.BLOCK) {
                assertEquals(
                    type.validBlocks.contains(block),
                    type.isValid(block.defaultBlockState()),
                    () -> "Block entity type validity differs for " + BuiltInRegistries.BLOCK.getKey(block)
                );
            }

            for (Block block : type.validBlocks) {
                assertSame(type, block.blockEntityType, () -> "Block owner differs for " + BuiltInRegistries.BLOCK.getKey(block));
            }
        }
    }
}

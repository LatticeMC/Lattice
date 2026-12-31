package net.minecraft.world.level.block;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Method;
import java.util.Collection;
import java.util.List;
import java.util.OptionalInt;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.server.Bootstrap;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class LeavesDistanceParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void allRegisteredStatesKeepTheirOriginalDistances() throws ReflectiveOperationException {
        Method neighborDistance = LeavesBlock.class.getDeclaredMethod("getDistanceAt", BlockState.class);
        neighborDistance.setAccessible(true);
        for (BlockState state : Block.BLOCK_STATE_REGISTRY) {
            OptionalInt expected = state.is(BlockTags.LOGS) ? OptionalInt.of(0)
                : state.hasProperty(LeavesBlock.DISTANCE) ? OptionalInt.of(state.getValue(LeavesBlock.DISTANCE)) : OptionalInt.empty();
            assertEquals(expected, LeavesBlock.getOptionalDistanceAt(state), state::toString);
            assertEquals(expected.orElse(-1), LeavesBlock.lattice$distanceOrMissing(state), state::toString);
            assertEquals(expected.orElse(7), (int) neighborDistance.invoke(null, state), state::toString);
        }
    }

    @Test
    void logMembershipTakesPrecedenceAndIsReadAgainAfterRebinding() throws ReflectiveOperationException {
        BlockState state = Blocks.OAK_LEAVES.defaultBlockState().setValue(LeavesBlock.DISTANCE, 5);
        Holder.Reference<Block> holder = Blocks.OAK_LEAVES.builtInRegistryHolder();
        List<TagKey<Block>> original = holder.tags().toList();
        Method bind = Holder.Reference.class.getDeclaredMethod("bindTags", Collection.class);
        bind.setAccessible(true);
        try {
            bind.invoke(holder, List.of(BlockTags.LOGS));
            assertEquals(0, LeavesBlock.lattice$distanceOrMissing(state));
            assertEquals(OptionalInt.of(0), LeavesBlock.getOptionalDistanceAt(state));
            bind.invoke(holder, List.of());
            assertEquals(5, LeavesBlock.lattice$distanceOrMissing(state));
        } finally {
            bind.invoke(holder, original);
        }
    }

    @Test
    void treePropagationCanDistinguishMissingDistanceFromSeven() {
        assertEquals(-1, LeavesBlock.lattice$distanceOrMissing(Blocks.STONE.defaultBlockState()));
        BlockState leaves = Blocks.OAK_LEAVES.defaultBlockState().setValue(LeavesBlock.DISTANCE, 7);
        assertEquals(7, LeavesBlock.lattice$distanceOrMissing(leaves));
    }
}

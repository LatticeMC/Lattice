package net.minecraft.world.level;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyFloat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

class LeavesExplosionResistanceParityTestSuite {
    private static final BlockPos ORIGIN = new BlockPos(4, 65, -3);

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void emptyResistanceSkipsTheSourceAndResistanceGetters() {
        Context context = context(true, true, 4.0F, 8.0F);

        assertTrue(resistance(context).isEmpty());
        verifyNoInteractions(context.source());
        verify(context.state(), never()).getBlock();
        verify(context.fluid(), never()).getExplosionResistance();
        verify(context.block(), never()).getExplosionResistance();
        verify(context.fluid()).isEmpty();

        EntityBasedExplosionDamageCalculator nullSource = new EntityBasedExplosionDamageCalculator(null);
        assertTrue(nullSource.getBlockExplosionResistance(
            context.explosion(), context.level(), ORIGIN, context.state(), context.fluid()).isEmpty());
    }

    @Test
    void presentResistanceRetainsSuperclassEvaluationOrderAndFluidShortCircuit() {
        Context context = context(false, false, 4.0F, 8.0F);
        when(context.source().getBlockExplosionResistance(
            context.explosion(), context.level(), ORIGIN, context.state(), context.fluid(), 8.0F)).thenReturn(12.0F);

        assertEquals(12.0F, resistance(context).orElseThrow());
        InOrder order = inOrder(context.state(), context.block(), context.fluid(), context.source());
        order.verify(context.state()).isAir();
        order.verify(context.state()).getBlock();
        order.verify(context.block()).getExplosionResistance();
        order.verify(context.fluid()).getExplosionResistance();
        order.verify(context.source()).getBlockExplosionResistance(
            context.explosion(), context.level(), ORIGIN, context.state(), context.fluid(), 8.0F);
        verify(context.fluid(), never()).isEmpty();
    }

    @Test
    void sourceRunsOnEveryPresentCallAndResultsRemainFreshForUnchangedValues() {
        Context context = context(true, false, 16.0F, 8.0F);
        when(context.source().getBlockExplosionResistance(
            context.explosion(), context.level(), ORIGIN, context.state(), context.fluid(), 16.0F)).thenReturn(16.0F);

        Optional<Float> first = resistance(context);
        Optional<Float> second = resistance(context);
        assertEquals(16.0F, first.orElseThrow());
        assertEquals(16.0F, second.orElseThrow());
        assertNotSame(first, second);
        assertNotSame(first.orElseThrow(), second.orElseThrow());
        verify(context.source(), times(2)).getBlockExplosionResistance(
            context.explosion(), context.level(), ORIGIN, context.state(), context.fluid(), 16.0F);
        verify(context.fluid(), times(2)).isEmpty();
    }

    @Test
    void signedZeroNanAndInfiniteSourceResultsAreReturnedWithoutValueComparison() {
        float[] values = {0.0F, -0.0F, Float.intBitsToFloat(0x7fc01234), Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, -4.0F};
        for (float base : values) {
            for (float effective : values) {
                Context context = context(false, false, base, base);
                when(context.source().getBlockExplosionResistance(any(), any(), any(), any(), any(), anyFloat()))
                    .thenReturn(effective);

                float actual = resistance(context).orElseThrow();
                assertEquals(Float.floatToRawIntBits(effective), Float.floatToRawIntBits(actual),
                    "base=" + base + ", effective=" + effective);
                verify(context.source()).getBlockExplosionResistance(
                    context.explosion(), context.level(), ORIGIN, context.state(), context.fluid(), Math.max(base, base));
            }
        }
    }

    @Test
    void superclassAndSourceExceptionsPropagateWithoutSkippingOrRepeatingCalls() {
        Context context = context(false, false, 4.0F, 8.0F);
        IllegalStateException sourceFailure = new IllegalStateException("source failure");
        when(context.source().getBlockExplosionResistance(
            context.explosion(), context.level(), ORIGIN, context.state(), context.fluid(), 8.0F)).thenThrow(sourceFailure);

        assertSame(sourceFailure, assertThrows(IllegalStateException.class, () -> resistance(context)));
        verify(context.source()).getBlockExplosionResistance(
            context.explosion(), context.level(), ORIGIN, context.state(), context.fluid(), 8.0F);

        Context failingSuper = context(false, false, 4.0F, 8.0F);
        IllegalArgumentException superFailure = new IllegalArgumentException("block failure");
        when(failingSuper.block().getExplosionResistance()).thenThrow(superFailure);
        assertSame(superFailure, assertThrows(IllegalArgumentException.class, () -> resistance(failingSuper)));
        verifyNoInteractions(failingSuper.source());
        verify(failingSuper.fluid(), never()).getExplosionResistance();
    }

    @Test
    void reentrantSourceCallsRetainIndependentResultsAndInvocationCounts() {
        Context context = context(false, false, 4.0F, 8.0F);
        AtomicInteger calls = new AtomicInteger();
        when(context.source().getBlockExplosionResistance(
            context.explosion(), context.level(), ORIGIN, context.state(), context.fluid(), 8.0F)).thenAnswer(invocation -> {
                if (calls.incrementAndGet() == 1) {
                    assertEquals(3.0F, resistance(context).orElseThrow());
                    return 7.0F;
                }
                return 3.0F;
            });

        assertEquals(7.0F, resistance(context).orElseThrow());
        assertEquals(2, calls.get());
        verify(context.block(), times(2)).getExplosionResistance();
        verify(context.fluid(), times(2)).getExplosionResistance();
    }

    private static Optional<Float> resistance(Context context) {
        return context.calculator().getBlockExplosionResistance(
            context.explosion(), context.level(), ORIGIN, context.state(), context.fluid());
    }

    private static Context context(boolean air, boolean emptyFluid, float blockResistance, float fluidResistance) {
        Entity source = mock(Entity.class);
        Explosion explosion = mock(Explosion.class);
        BlockGetter level = mock(BlockGetter.class);
        BlockState state = mock(BlockState.class);
        FluidState fluid = mock(FluidState.class);
        Block block = mock(Block.class);
        when(state.isAir()).thenReturn(air);
        when(state.getBlock()).thenReturn(block);
        when(block.getExplosionResistance()).thenReturn(blockResistance);
        when(fluid.isEmpty()).thenReturn(emptyFluid);
        when(fluid.getExplosionResistance()).thenReturn(fluidResistance);
        return new Context(source, explosion, level, state, fluid, block, new EntityBasedExplosionDamageCalculator(source));
    }

    private record Context(Entity source, Explosion explosion, BlockGetter level, BlockState state, FluidState fluid,
                           Block block, EntityBasedExplosionDamageCalculator calculator) {}
}

package com.latticemc.lattice.nativelib;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.DensityFunction;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class NativeDensityColumnDispatchTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private final NativeDensityFunction.Foreign foreign = mock(NativeDensityFunction.Foreign.class);
    private final NativeCacheAllInCellAccess cache = mock(NativeCacheAllInCellAccess.class);
    private final DensityFunction root = mock(DensityFunction.class);
    private final DensityFunction.ContextProvider provider = mock(DensityFunction.ContextProvider.class);
    private final double[] cell = new double[128];

    NativeDensityColumnDispatchTestSuite() {
        when(cache.lattice$noiseFiller()).thenReturn(root);
        when(cache.lattice$values()).thenReturn(cell);
    }

    private int fill() {
        return NativeDensityFunction.fillForeignColumn(foreign, cache, provider, -2, 128, false);
    }

    @Test
    void reuseChoosesFirstAdequateBufferWithoutDroppingSmallerOnes() {
        double[] large = new double[256];
        double[] small = new double[64];
        NativeDensityFunction.releaseDirectCellColumnBuffer(large);
        NativeDensityFunction.releaseDirectCellColumnBuffer(small);
        assertSame(large, NativeDensityFunction.acquireDirectCellColumnBuffer(128));
        assertSame(small, NativeDensityFunction.acquireDirectCellColumnBuffer(64));
        assertNotSame(small, NativeDensityFunction.acquireDirectCellColumnBuffer(64));
    }

    @Test
    void unavailableOrUnmatchedLeavesExistingDispatchUntouched() {
        when(foreign.column(root, cache)).thenReturn(false);
        assertEquals(NativeDensityFunction.CELL_COLUMNS_UNHANDLED, fill());
        verify(cache, never()).lattice$setColumnCellX(anyInt());
        verify(root, never()).fillArray(any(), any());
    }

    @Test
    void publishesOnlyAfterCopyingTheSelectedCell() {
        double[] column = new double[256];
        column[128] = 12.5;
        column[255] = -0.0;
        when(cache.lattice$columnValues()).thenReturn(column);
        when(foreign.column(root, cache)).thenReturn(true);
        doAnswer(call -> {
            assertEquals(12.5, cell[0]);
            assertEquals(-0.0, cell[127]);
            return null;
        }).when(cache).lattice$setColumnCellX(-2);
        assertEquals(1, fill());
        verify(cache).lattice$setColumnCellX(-2);
        verify(root, never()).fillArray(any(), any());
    }

    @Test
    void failureInvalidatesTheColumnAndFillsOnceInJava() {
        when(foreign.column(root, cache)).thenThrow(new IllegalStateException("test downcall failure"));
        assertEquals(1, fill());
        var order = inOrder(cache, root);
        order.verify(cache).lattice$setColumnCellX(Integer.MIN_VALUE);
        order.verify(root).fillArray(cell, provider);
        verify(cache, never()).lattice$setColumnCellX(-2);
    }

    @Test
    void fallbackExceptionIsNotRetriedOrHidden() {
        when(foreign.column(root, cache)).thenThrow(new UnsatisfiedLinkError("test symbol failure"));
        RuntimeException original = new IllegalArgumentException("test Java failure");
        doThrow(original).when(root).fillArray(cell, provider);
        assertSame(original, assertThrows(IllegalArgumentException.class, this::fill));
        verify(root).fillArray(cell, provider);
    }
}

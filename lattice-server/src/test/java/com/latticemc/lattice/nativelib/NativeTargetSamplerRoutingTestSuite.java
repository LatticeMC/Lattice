package com.latticemc.lattice.nativelib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;

import org.junit.jupiter.api.Test;

class NativeTargetSamplerRoutingTestSuite {
    private static final double[] CANDIDATES = {0, 0, 0, 2, 0, 0, 4, 0, 0};

    @Test
    void belowThresholdUsesJavaWithoutLoadingOrWarning() {
        try (var gate = mockStatic(NativeTargetSamplerGate.class);
             var nativeLibrary = mockStatic(LatticeNative.class)) {
            gate.when(() -> NativeTargetSamplerGate.shouldUseNative(3, 0)).thenReturn(false);
            assertEquals(NativeApproachTargetSampler.javaSampleApproachTarget(
                    CANDIDATES, 3, 0, 0, 0, 5, 0, 0, null, 0, 1, 0.25), approach());
            assertEquals(NativeFleeTargetSampler.javaSampleFleeTarget(
                    CANDIDATES, 3, 0, 0, 0, 5, 0, 0, null, 0, 0.25), flee());
            gate.verify(() -> NativeTargetSamplerGate.shouldUseNative(3, 0), times(2));
            nativeLibrary.verifyNoInteractions();
        }
    }

    @Test
    void eligibleButUnavailableKeepsEachModuleWarningAndJavaResult() {
        try (var gate = mockStatic(NativeTargetSamplerGate.class);
             var nativeLibrary = mockStatic(LatticeNative.class)) {
            gate.when(() -> NativeTargetSamplerGate.shouldUseNative(3, 0)).thenReturn(true);
            nativeLibrary.when(LatticeNative::isLoaded).thenReturn(false);
            assertEquals(NativeApproachTargetSampler.javaSampleApproachTarget(
                    CANDIDATES, 3, 0, 0, 0, 5, 0, 0, null, 0, 1, 0.25), approach());
            assertEquals(NativeFleeTargetSampler.javaSampleFleeTarget(
                    CANDIDATES, 3, 0, 0, 0, 5, 0, 0, null, 0, 0.25), flee());
            nativeLibrary.verify(LatticeNative::ensureLoaded, times(2));
            nativeLibrary.verify(() -> LatticeNative.logFallbackOnce(
                    "approach_target_sampler", "native approach target sampler unavailable"));
            nativeLibrary.verify(() -> LatticeNative.logFallbackOnce(
                    "flee_target_sampler", "native flee target sampler unavailable"));
        }
    }

    @Test
    void invalidInputsFailBeforeRoutingOrLoading() {
        try (var gate = mockStatic(NativeTargetSamplerGate.class);
             var nativeLibrary = mockStatic(LatticeNative.class)) {
            assertThrows(IllegalArgumentException.class, () ->
                    NativeApproachTargetSampler.sampleApproachTarget(
                            new double[0], 1, 0, 0, 0, 0, 0, 0, null, 0, 1, 0.25));
            assertThrows(IllegalArgumentException.class, () ->
                    NativeFleeTargetSampler.sampleFleeTarget(
                            null, 0, 0, 0, 0, 0, 0, 0, new double[0], 1, 0.25));
            gate.verifyNoInteractions();
            nativeLibrary.verifyNoInteractions();
        }
    }

    private static int approach() {
        return NativeApproachTargetSampler.sampleApproachTarget(
                CANDIDATES, 3, 0, 0, 0, 5, 0, 0, null, 0, 1, 0.25);
    }

    private static int flee() {
        return NativeFleeTargetSampler.sampleFleeTarget(
                CANDIDATES, 3, 0, 0, 0, 5, 0, 0, null, 0, 0.25);
    }
}

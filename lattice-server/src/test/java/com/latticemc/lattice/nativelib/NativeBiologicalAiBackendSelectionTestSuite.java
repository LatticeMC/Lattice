package com.latticemc.lattice.nativelib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;

import com.latticemc.lattice.nativelib.NativeBiologicalAi.Action;
import com.latticemc.lattice.nativelib.NativeBiologicalAi.Decision;
import com.latticemc.lattice.nativelib.NativeBiologicalAi.ForeignDecision;
import com.latticemc.lattice.nativelib.NativeBiologicalAi.Profile;
import com.latticemc.lattice.nativelib.NativeBiologicalAi.Species;
import com.latticemc.lattice.nativelib.NativeBiologicalAi.Stimulus;
import com.latticemc.lattice.nativelib.NativeBiologicalAi.StimulusKind;
import java.lang.reflect.Field;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

class NativeBiologicalAiBackendSelectionTestSuite {
    private static final Stimulus[] STIMULI = {
            new Stimulus(StimulusKind.PREY, 3, 0.75F, true, true)
    };
    private static final Profile CUSTOM = new Profile(
            0.17F, 0.83F, 0.63F, 0.71F, 0.29F, 0.57F, 0.13F, 0.37F, 3.25F, 1.75F);
    private static final Decision FFM = new Decision(Action.INVESTIGATE, 0, 0.7F, 0.6F, 1);
    private static final Decision JNI_CUSTOM = new Decision(Action.EAT, 0, 0.5F, 0.2F, 0);
    private static final Decision JNI_SPECIES = new Decision(Action.FLEE, 0, 0.9F, 1, 8);

    @Test
    void availableFfmPrecedesEveryJniCacheStateWithoutProbingOrChangingIt() {
        try (Backend backend = new Backend()) {
            backend.available = true;
            backend.abiFailure = new UnsatisfiedLinkError("JNI ABI must not be queried");
            for (boolean checked : new boolean[] {false, true}) {
                for (boolean compatible : new boolean[] {false, true}) {
                    flag("nativeChecked", checked);
                    flag("nativeCompatible", compatible);
                    assertTrue(NativeBiologicalAi.isAvailable());
                    assertTrue(NativeBiologicalAi.isAvailable());
                    assertEquals(checked, flag("nativeChecked"));
                    assertEquals(compatible, flag("nativeCompatible"));
                }
            }
            assertEquals(0, backend.abiCalls);
            backend.library.verify(() -> LatticeNative.logFallbackOnce(
                    org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString()), times(0));
        }
    }

    @Test
    void bothPublicOverloadsUseAvailableFfmAndTheirResolvedProfiles() {
        try (Backend backend = new Backend()) {
            backend.available = true;
            backend.abiFailure = new UnsatisfiedLinkError("JNI ABI must not be queried");
            assertSame(FFM, customDecision(CUSTOM));
            assertSame(CUSTOM, backend.lastProfile);
            assertNull(backend.lastSpecies);
            assertSame(STIMULI, backend.lastStimuli);

            assertSame(FFM, speciesDecision(null));
            assertSame(BiologicalAiProfiles.WOLF, backend.lastProfile);
            assertNull(backend.lastSpecies);
            assertSame(STIMULI, backend.lastStimuli);
            assertSame(FFM, speciesDecision(CUSTOM));
            assertSame(CUSTOM, backend.lastProfile);

            assertEquals(3, backend.foreignCalls);
            assertEquals(0, backend.abiCalls);
            assertEquals(0, backend.jniCustomCalls);
            assertEquals(0, backend.jniSpeciesCalls);
            assertFalse(flag("nativeChecked"));
            assertFalse(flag("nativeCompatible"));
        }
    }

    @Test
    void nonNullForeignWrapperWithMissingSymbolUsesCachedAbi5AndBothJniOverloads() {
        try (Backend backend = new Backend()) {
            assertTrue(NativeBiologicalAi.isAvailable());
            assertTrue(NativeBiologicalAi.isAvailable());
            assertSame(JNI_CUSTOM, customDecision(CUSTOM));
            assertSame(JNI_SPECIES, speciesDecision(null));
            assertEquals(1, backend.abiCalls);
            assertEquals(2, backend.foreignCalls);
            assertEquals(1, backend.jniCustomCalls);
            assertEquals(1, backend.jniSpeciesCalls);
            assertTrue(flag("nativeChecked"));
            assertTrue(flag("nativeCompatible"));
        }
    }

    @Test
    void absentForeignWrapperStillUsesOriginalJniAbiProbe() {
        try (Backend backend = new Backend()) {
            backend.foreign = null;
            assertTrue(NativeBiologicalAi.isAvailable());
            assertSame(JNI_CUSTOM, customDecision(CUSTOM));
            assertSame(JNI_SPECIES, speciesDecision(null));
            assertEquals(1, backend.abiCalls);
            assertEquals(0, backend.availabilityCalls);
        }
    }

    @Test
    void wrongJniAbiCachesFailureLogsOnceAndBothOverloadsUseJava() {
        try (Backend backend = new Backend()) {
            backend.abiVersion = 4;
            assertFalse(NativeBiologicalAi.isAvailable());
            assertFalse(NativeBiologicalAi.isAvailable());
            assertJavaDecisions();
            assertEquals(1, backend.abiCalls);
            assertTrue(flag("nativeChecked"));
            assertFalse(flag("nativeCompatible"));
            assertEquals(0, backend.foreignCalls);
            assertEquals(0, backend.jniCustomCalls);
            assertEquals(0, backend.jniSpeciesCalls);
            backend.library.verify(() -> LatticeNative.logFallbackOnce(
                    "biological_ai", "native ABI mismatch: expected 5, got 4"), times(1));
        }
    }

    @Test
    void unavailableJniAbiCachesLinkAndRuntimeFailuresWithOriginalMessages() {
        for (Throwable failure : new Throwable[] {
                new UnsatisfiedLinkError("missing ABI symbol"),
                new IllegalStateException("ABI probe failed")
        }) {
            try (Backend backend = new Backend()) {
                backend.abiFailure = failure;
                assertFalse(NativeBiologicalAi.isAvailable());
                assertFalse(NativeBiologicalAi.isAvailable());
                assertJavaDecisions();
                assertEquals(1, backend.abiCalls);
                assertTrue(flag("nativeChecked"));
                assertFalse(flag("nativeCompatible"));
                assertEquals(0, backend.foreignCalls);
                assertEquals(0, backend.jniCustomCalls);
                assertEquals(0, backend.jniSpeciesCalls);
                backend.library.verify(() -> LatticeNative.logFallbackOnce(
                        "biological_ai", "native ABI unavailable: " + failure.getMessage()), times(1));
            }
        }
    }

    @Test
    void unloadedOrDisabledWinsBeforeForeignCapabilityAndPositiveJniCache() {
        for (boolean loaded : new boolean[] {false, true}) {
            try (Backend backend = new Backend()) {
                backend.loaded = loaded;
                backend.available = true;
                flag("nativeDisabled", loaded);
                flag("nativeChecked", true);
                flag("nativeCompatible", true);
                assertFalse(NativeBiologicalAi.isAvailable());
                assertJavaDecisions();
                assertEquals(0, backend.foreignLookups);
                assertEquals(0, backend.availabilityCalls);
                assertEquals(0, backend.abiCalls);
                assertEquals(0, backend.foreignCalls);
                assertEquals(0, backend.jniCustomCalls);
                assertEquals(0, backend.jniSpeciesCalls);
                assertTrue(flag("nativeChecked"));
                assertTrue(flag("nativeCompatible"));
            }
        }
    }

    @Test
    void gateStillPrecedesLoadingAndBackendSelectionForBothOverloads() {
        try (Backend backend = new Backend()) {
            backend.useNative = false;
            backend.available = true;
            assertJavaDecisions();
            assertEquals(0, backend.foreignLookups);
            assertEquals(0, backend.abiCalls);
            backend.library.verifyNoInteractions();
        }
    }

    private static Decision customDecision(Profile profile) {
        return NativeBiologicalAi.decide(1, 1, 1, 2,
                false, true, true, 0, false, true, true, STIMULI, profile);
    }

    private static Decision speciesDecision(Profile profile) {
        return NativeBiologicalAi.decide(Species.WOLF, 1, 1, 1, 2,
                false, true, true, 0, false, true, true, STIMULI, profile);
    }

    private static void assertJavaDecisions() {
        assertEquals(NativeBiologicalAi.javaDecide(1, 1, 1, 2,
                false, true, true, 0, false, true, true, STIMULI, CUSTOM), customDecision(CUSTOM));
        assertEquals(NativeBiologicalAi.javaDecide(1, 1, 1, 2,
                false, true, true, 0, false, true, true, STIMULI, BiologicalAiProfiles.WOLF),
                speciesDecision(null));
    }

    private static boolean flag(String name) {
        try {
            Field field = NativeBiologicalAi.class.getDeclaredField(name);
            field.setAccessible(true);
            return field.getBoolean(null);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private static void flag(String name, boolean value) {
        try {
            Field field = NativeBiologicalAi.class.getDeclaredField(name);
            field.setAccessible(true);
            field.setBoolean(null, value);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private static final class Backend implements AutoCloseable {
        private final boolean savedChecked = flag("nativeChecked");
        private final boolean savedCompatible = flag("nativeCompatible");
        private final boolean savedDisabled = flag("nativeDisabled");
        private final MockedStatic<LatticeNative> library = mockStatic(LatticeNative.class);
        private final MockedStatic<NativeBiologicalAi> biological;
        private boolean loaded = true;
        private boolean available;
        private boolean useNative = true;
        private int abiVersion = 5;
        private Throwable abiFailure;
        private int abiCalls;
        private int availabilityCalls;
        private int foreignLookups;
        private int foreignCalls;
        private int jniCustomCalls;
        private int jniSpeciesCalls;
        private Species lastSpecies;
        private Profile lastProfile;
        private Stimulus[] lastStimuli;
        private ForeignDecision foreign = mock(ForeignDecision.class, invocation -> {
            return switch (invocation.getMethod().getName()) {
                case "isAvailable" -> {
                    ++availabilityCalls;
                    yield available;
                }
                case "decide" -> {
                    ++foreignCalls;
                    lastSpecies = invocation.getArgument(0);
                    lastProfile = invocation.getArgument(1);
                    lastStimuli = invocation.getArgument(13);
                    yield available ? FFM : null;
                }
                default -> org.mockito.Answers.RETURNS_DEFAULTS.answer(invocation);
            };
        });

        private Backend() {
            flag("nativeChecked", false);
            flag("nativeCompatible", false);
            flag("nativeDisabled", false);
            library.when(LatticeNative::isLoaded).thenAnswer(invocation -> loaded);
            // Selection and FFM forwarding execute real code; backend boundaries and the gate are mocked.
            biological = mockStatic(NativeBiologicalAi.class, invocation -> {
                return switch (invocation.getMethod().getName()) {
                    case "foreignDecision" -> {
                        ++foreignLookups;
                        yield foreign;
                    }
                    case "probeNativeAbiVersion" -> {
                        ++abiCalls;
                        if (abiFailure != null) throw abiFailure;
                        yield abiVersion;
                    }
                    case "shouldUseNative" -> invocation.getMethod().getParameterCount() == 1
                            ? useNative : invocation.callRealMethod();
                    case "nativeDecideWrapper" -> {
                        ++jniCustomCalls;
                        yield JNI_CUSTOM;
                    }
                    case "nativeDecideForSpeciesWrapper" -> {
                        ++jniSpeciesCalls;
                        yield JNI_SPECIES;
                    }
                    default -> invocation.callRealMethod();
                };
            });
        }

        @Override
        public void close() {
            try {
                biological.close();
            } finally {
                try {
                    library.close();
                } finally {
                    flag("nativeChecked", savedChecked);
                    flag("nativeCompatible", savedCompatible);
                    flag("nativeDisabled", savedDisabled);
                }
            }
        }
    }
}

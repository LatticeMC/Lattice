package com.latticemc.lattice.nativelib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.latticemc.lattice.nativelib.NativeBiologicalAi.Action;
import com.latticemc.lattice.nativelib.NativeBiologicalAi.Decision;
import com.latticemc.lattice.nativelib.NativeBiologicalAi.Profile;
import com.latticemc.lattice.nativelib.NativeBiologicalAi.Species;
import com.latticemc.lattice.nativelib.NativeBiologicalAi.Stimulus;
import com.latticemc.lattice.nativelib.NativeBiologicalAi.StimulusKind;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;

@EnabledForJreRange(min = JRE.JAVA_25)
class NativeBiologicalAiFfmParityTestSuite {
    private static final Stimulus[] EMPTY = new Stimulus[0];
    private static final State HEALTHY = new State(1, 1, 1, 2);
    private static final Profile CUSTOM =
            new Profile(0.17F, 0.83F, 0.63F, 0.71F, 0.29F, 0.57F, 0.13F, 0.37F, 3.25F, 1.75F);

    @BeforeAll
    static void requireRealLibraryAndFfmSymbol() {
        assertTrue(LatticeNative.isEntityFfmAllowed(), "Entity FFM must be enabled with native access");
        LatticeNative.ensureLoaded();
        assertTrue(LatticeNative.isLoaded(), LatticeNative::failureReason);
        assertTrue(NativeBiologicalAi.isAvailable(), "Biological AI native ABI must be available");
        assertDecision(new Decision(Action.IDLE, -1, 0.1F, 0, 0),
                ffm(new Route(null, null), HEALTHY, EMPTY), "FFM symbol probe");
        check(new Route(Species.GENERIC, null), HEALTHY, EMPTY, Action.IDLE, -1);
    }

    @Test
    void everySpeciesIncludingGenericAndCustomProfilesCoverEveryAction() {
        for (Route route : routes()) {
            var actions = EnumSet.noneOf(Action.class);
            actions.add(check(route, HEALTHY, EMPTY, Action.IDLE, -1).action());
            actions.add(check(route, HEALTHY.flags(false, true, true, false, false, true),
                    EMPTY, Action.WANDER, -1).action());
            actions.add(check(route, new State(1, 0, 0, 2), EMPTY, Action.REST, -1).action());
            actions.add(check(route, HEALTHY.flags(true, true, true, true, true, true),
                    EMPTY, Action.FLEE, -1).action());
            actions.add(check(route, HEALTHY, one(StimulusKind.PREY, 3, 0.75F),
                    Action.PURSUE, 0).action());
            actions.add(check(route, new State(1, 0, 0, 2), one(StimulusKind.FOOD, 1, 0.75F),
                    Action.EAT, 0).action());
            actions.add(check(route, HEALTHY, one(StimulusKind.CURIOSITY, 3, 0.75F),
                    Action.INVESTIGATE, 0).action());
            assertEquals(EnumSet.allOf(Action.class), actions, route.toString());

            check(route, new State(1, 0, 0, 2), one(StimulusKind.FOOD, 12, 0.75F),
                    Action.PURSUE, 0);
            Stimulus[] competing = {
                    stimulus(StimulusKind.FOOD, 1, 0.8F),
                    stimulus(StimulusKind.PREY, 2, 0.8F),
                    stimulus(StimulusKind.CURIOSITY, 1, 0.8F),
                    stimulus(StimulusKind.THREAT, 2, 0.8F)
            };
            check(route, new State(0.1F, 0, 1, 2), competing, Action.FLEE, 3);
            competing[3] = new Stimulus(StimulusKind.THREAT, 2, 0.8F, false, false);
            check(route, HEALTHY, competing, Action.PURSUE, 1);
            check(route, new State(1, 0, 1, 2), competing, Action.EAT, 0);
        }
    }

    @Test
    void allProfileFieldsAndInclusiveThresholdsMatchIndependentReferences() {
        for (Route route : routes()) {
            Profile p = effectiveProfile(route);
            State quiet = HEALTHY.flags(false, true, true, false, false, true);
            Stimulus[] distantThreat = one(StimulusKind.THREAT, p.closeThreatDistance() + 10, 0.1F);
            for (float health : around(p.fleeHealthThreshold())) {
                check(route, new State(health, 1, 0, 2), distantThreat,
                        health <= p.fleeHealthThreshold() ? Action.FLEE : Action.WANDER,
                        health <= p.fleeHealthThreshold() ? 0 : -1);
            }
            for (float danger : around(p.fleeDangerThreshold())) {
                check(route, quiet.danger(danger), distantThreat,
                        danger >= p.fleeDangerThreshold() ? Action.FLEE : Action.WANDER,
                        danger >= p.fleeDangerThreshold() ? 0 : -1);
            }
            for (float strength : around(p.fleeThreatStrength())) {
                check(route, quiet, one(StimulusKind.THREAT, p.closeThreatDistance(), strength),
                        strength >= p.fleeThreatStrength() ? Action.FLEE : Action.WANDER,
                        strength >= p.fleeThreatStrength() ? 0 : -1);
            }
            for (float distance : around(p.closeThreatDistance())) {
                check(route, quiet, one(StimulusKind.THREAT, distance, 1),
                        distance <= p.closeThreatDistance() ? Action.FLEE : Action.WANDER,
                        distance <= p.closeThreatDistance() ? 0 : -1);
            }
            for (float health : around(p.attackHealthThreshold())) {
                State state = new State(health, 1, 1, 2).flags(false, true, false, false, false, false);
                check(route, state, one(StimulusKind.PREY, 3, 0.5F),
                        health >= p.attackHealthThreshold() ? Action.PURSUE : Action.WANDER,
                        health >= p.attackHealthThreshold() ? 0 : -1);
            }
            for (float energy : around(p.attackEnergyThreshold())) {
                State state = new State(1, energy, 1, 2).flags(false, true, false, false, false, false);
                check(route, state, one(StimulusKind.PREY, 3, 0.5F),
                        energy >= p.attackEnergyThreshold() ? Action.PURSUE : Action.WANDER,
                        energy >= p.attackEnergyThreshold() ? 0 : -1);
            }
            for (float energy : around(p.seekFoodEnergyThreshold())) {
                State state = new State(1, energy, 0, 2).flags(false, false, true, false, false, true);
                check(route, state, one(StimulusKind.FOOD, 1, 0.5F),
                        energy <= p.seekFoodEnergyThreshold() ? Action.EAT : Action.WANDER,
                        energy <= p.seekFoodEnergyThreshold() ? 0 : -1);
            }
            for (float energy : around(p.restEnergyThreshold())) {
                Decision result = check(route, new State(1, energy, 0, 2), EMPTY, Action.REST, -1);
                float urgency = energy <= p.restEnergyThreshold() ? 1 - energy : 0.4F - energy;
                assertBits(urgency, result.urgency(), route + " rest threshold/fallback");
            }
            for (float strength : around(p.curiosityStrengthThreshold())) {
                check(route, quiet, one(StimulusKind.CURIOSITY, 3, strength),
                        strength >= p.curiosityStrengthThreshold() ? Action.INVESTIGATE : Action.WANDER,
                        strength >= p.curiosityStrengthThreshold() ? 0 : -1);
            }
            for (float distance : around(p.closeFoodDistance())) {
                check(route, new State(1, 0.5F, 0, 2), one(StimulusKind.FOOD, distance, 0.5F),
                        distance <= p.closeFoodDistance() ? Action.EAT : Action.PURSUE, 0);
            }
        }
    }

    @Test
    void fixedHealthAggressionRangeAndRestBoundariesKeepTheirStrictness() {
        Route route = new Route(null, null);
        for (float health : around(0.5F)) {
            check(route, new State(health, 1, 0, 2), one(StimulusKind.THREAT, 3, 0.1F),
                    health < 0.5F ? Action.FLEE : Action.WANDER, health < 0.5F ? 0 : -1);
        }
        for (float aggression : around(0.5F)) {
            check(route, new State(1, 1, aggression, 2), one(StimulusKind.PREY, 3, 0.5F),
                    aggression >= 0.5F ? Action.PURSUE : Action.WANDER, aggression >= 0.5F ? 0 : -1);
        }
        for (float distance : around(2)) {
            Decision result = check(route, HEALTHY, one(StimulusKind.PREY, distance, 0.5F),
                    Action.PURSUE, 0);
            assertBits(distance <= 2 ? 0.8F : 1, result.moveSpeed(), "attack range boundary");
        }
        for (float energy : around(0.4F)) {
            check(route, new State(1, energy, 0, 2), EMPTY,
                    energy < 0.4F ? Action.REST : Action.IDLE, -1);
        }
    }

    @Test
    void stateFlagsAndStimulusVisibilityReachabilityAreIndependent() {
        Stimulus[] competing = {
                new Stimulus(StimulusKind.THREAT, 10, 0.1F, true, false),
                stimulus(StimulusKind.PREY, 3, 0.7F),
                stimulus(StimulusKind.FOOD, 1, 0.7F),
                stimulus(StimulusKind.CURIOSITY, 2, 0.7F)
        };
        for (int bits = 0; bits < 64; ++bits) {
            for (float energy : new float[] {0.15F, 0.8F}) {
                State state = new State(0.9F, energy, 0.9F, 2,
                        (bits & 1) != 0, (bits & 2) != 0, (bits & 4) != 0, 0.2F,
                        (bits & 8) != 0, (bits & 16) != 0, (bits & 32) != 0);
                check(new Route(null, CUSTOM), state, competing);
                check(new Route(Species.GENERIC, null), state, competing);
            }
        }
        for (StimulusKind kind : StimulusKind.values()) {
            State state = switch (kind) {
                case THREAT -> new State(0.25F, 1, 0, 2);
                case PREY -> HEALTHY;
                case FOOD -> new State(1, 0.5F, 0, 2);
                case CURIOSITY -> HEALTHY;
            };
            Action selected = switch (kind) {
                case THREAT -> Action.FLEE;
                case PREY -> Action.PURSUE;
                case FOOD -> Action.EAT;
                case CURIOSITY -> Action.INVESTIGATE;
            };
            for (boolean visible : new boolean[] {false, true}) {
                for (boolean reachable : new boolean[] {false, true}) {
                    boolean eligible = visible && (kind == StimulusKind.THREAT || reachable);
                    check(new Route(null, null), state,
                            new Stimulus[] {new Stimulus(kind, 1, 0.75F, visible, reachable)},
                            eligible ? selected : Action.WANDER, eligible ? 0 : -1);
                }
            }
        }
    }

    @Test
    void equalScoresKeepFirstIndexIncludingRepeatedObjectIdentity() {
        for (StimulusKind kind : StimulusKind.values()) {
            Stimulus first = stimulus(kind, 0, 0.75F);
            // Both scores are exactly 0.75; the later strength must not win a tie.
            Stimulus[] ties = {first, stimulus(kind, 10, 1.75F), first};
            State state = kind == StimulusKind.FOOD ? new State(1, 0.5F, 0, 2) : HEALTHY;
            Action action = switch (kind) {
                case THREAT -> Action.FLEE;
                case PREY -> Action.PURSUE;
                case FOOD -> Action.EAT;
                case CURIOSITY -> Action.INVESTIGATE;
            };
            check(new Route(null, null), state, ties, action, 0);
            Stimulus[] ranked = {
                    new Stimulus(kind, 0, 100, false, false),
                    stimulus(kind, 10, 0.5F),
                    first
            };
            check(new Route(null, null), state, ranked, action, 2);
        }
    }

    @Test
    void nullArraysUseEmptySemanticsButRawJniWrappersStillRejectNull() {
        for (Route route : routes()) {
            check(route, HEALTHY, null, Action.IDLE, -1);
            check(route, new State(1, 0, 0, 2), null, Action.REST, -1);
            assertThrows(NullPointerException.class,
                    () -> jni(new Route(route.species(), effectiveProfile(route)), HEALTHY, null));
        }
        assertThrows(NullPointerException.class, () -> jni(new Route(null, null), HEALTHY, EMPTY),
                "Raw JNI custom wrapper requires a non-null profile");
        assertDecision(javaDecision(null, HEALTHY, null),
                ffm(new Route(null, null), HEALTHY, null), "null profile defaults");
    }

    @Test
    void directInterfaceUsesResolvedCustomProfileAndNormalizesNulls() {
        var foreign = EntityForeign.load(NativeBiologicalAi.ForeignDecision.class, "BiologicalAiFfm");
        assertNotNull(foreign, "BiologicalAiFfm implementation unavailable");
        Profile custom = new Profile(0.1F, 0.9F, 0.9F, 0.9F, 0.9F,
                0.95F, 0.05F, 0.95F, 1, 4);
        State state = new State(1, 0.8F, 0, 2);
        Stimulus[] food = one(StimulusKind.FOOD, 1, 0.75F);
        Stimulus[] before = food.clone();
        Route generic = new Route(Species.GENERIC, custom);
        Route customRoute = new Route(null, custom);
        Decision genericExpected = jni(new Route(Species.GENERIC, NativeBiologicalAi.DEFAULT_PROFILE), state, food);
        Decision customExpected = jni(customRoute, state, food);
        assertEquals(Action.WANDER, genericExpected.action(), "GENERIC uses its registered profile");
        assertEquals(Action.EAT, customExpected.action(), "Null species uses the supplied custom profile");
        assertDecision(javaDecision(NativeBiologicalAi.DEFAULT_PROFILE, state, food),
                genericExpected, "GENERIC Java/JNI reference");
        assertDecision(javaDecision(custom, state, food), customExpected, "custom Java/JNI reference");
        assertDecision(customExpected, directFfm(foreign, generic, state, food), "GENERIC FFM uses custom");
        assertDecision(customExpected, directFfm(foreign, customRoute, state, food), "null species uses custom");
        assertDecision(genericExpected, directFfm(foreign, new Route(null, null), state, food),
                "null species and null profile use DEFAULT");
        assertArrayEquals(before, food, "direct interface preserves stimuli");

        State tired = new State(1, 0.15F, 0, 2);
        for (Route route : new Route[] {new Route(null, null), generic, customRoute}) {
            for (Stimulus[] input : new Stimulus[][] {null, EMPTY}) {
                Profile profile = effectiveProfile(route);
                Decision expected = javaDecision(profile, tired, input);
                assertDecision(expected, directFfm(foreign, route, tired, input), "direct null/empty stimuli");
            }
        }
    }

    @Test
    void publicSpeciesAndCustomEntrypointsUseTheSameEffectiveProfile() {
        var foreign = EntityForeign.load(NativeBiologicalAi.ForeignDecision.class, "BiologicalAiFfm");
        assertNotNull(foreign, "BiologicalAiFfm implementation unavailable");
        Profile custom = new Profile(0.1F, 0.9F, 0.9F, 0.9F, 0.9F,
                0.95F, 0.05F, 0.95F, 1, 4);
        State state = new State(1, 0.8F, 0, 2);
        Stimulus[] food = one(StimulusKind.FOOD, 1, 0.75F);
        Decision expected = javaDecision(custom, state, food);
        assertEquals(Action.EAT, expected.action());
        var speciesInputs = new ArrayList<Species>(Arrays.asList(Species.values()));
        speciesInputs.add(null);
        for (Species species : speciesInputs) {
            // The default MAX gate selects Java here; these assertions alone do not prove FFM dispatch.
            assertDecision(expected, NativeBiologicalAi.decide(species,
                    state.health(), state.energy(), state.aggression(), state.attackRange(),
                    state.onFire(), state.canAttack(), state.canConsumeFood(), state.danger(), state.shelter(),
                    state.idleSafely(), state.pathToFood(), food, custom), species + " public species/custom");
            assertDecision(expected, directFfm(foreign, new Route(species, custom), state, food),
                    species + " direct FFM/custom");
            // Exercise the exact resolved-profile FFM wrapper used by both public entrypoints.
            assertDecision(expected, ffm(new Route(null, custom), state, food), species + " resolved FFM wrapper");
        }
        assertDecision(expected, NativeBiologicalAi.decide(
                state.health(), state.energy(), state.aggression(), state.attackRange(),
                state.onFire(), state.canAttack(), state.canConsumeFood(), state.danger(), state.shelter(),
                state.idleSafely(), state.pathToFood(), food, custom), "public custom");
    }

    @Test
    void nullElementsAndKindsFollowJavaWhileLegacyJniStillRejectsThem() {
        State hungry = new State(1, 0.5F, 0, 2);
        Stimulus food = stimulus(StimulusKind.FOOD, 1, 0.75F);
        for (Route route : routes()) {
            Route jniRoute = new Route(route.species(), effectiveProfile(route));
            for (int count : new int[] {2, 126}) {
                for (int badIndex : new int[] {0, count - 1}) {
                    Stimulus[] missingElement = new Stimulus[count];
                    Arrays.fill(missingElement, food);
                    missingElement[badIndex] = null;
                    assertThrows(NullPointerException.class, () -> jni(jniRoute, hungry, missingElement));
                    int firstFood = badIndex == 0 ? 1 : 0;
                    assertDecision(new Decision(Action.EAT, firstFood, 0.5F, 0.2F, 0),
                            checkJavaFfm(route, hungry, missingElement), "ignored null element");

                    Stimulus[] missingKind = missingElement.clone();
                    missingKind[badIndex] = new Stimulus(null, 0, 100, true, true);
                    assertThrows(NullPointerException.class, () -> jni(jniRoute, hungry, missingKind));
                    assertDecision(new Decision(Action.EAT, firstFood, 0.5F, 0.2F, 0),
                            checkJavaFfm(route, hungry, missingKind), "ignored null kind");
                    Stimulus[] allIgnored = new Stimulus[count];
                    Arrays.fill(allIgnored, new Stimulus(null, Float.NaN, Float.MAX_VALUE, true, true));
                    allIgnored[badIndex] = null;
                    assertDecision(new Decision(Action.WANDER, -1, 0.25F, 0.5F, 0),
                            checkJavaFfm(route, HEALTHY, allIgnored), "nonempty ignored slots still wander");
                    assertDecision(new Decision(Action.REST, -1, 1, 0, 0),
                            checkJavaFfm(route, new State(1, 0, 0, 2), allIgnored), "ignored slots allow rest");
                    assertDecision(new Decision(Action.FLEE, -1, 0, 1.2F, 8),
                            checkJavaFfm(route, HEALTHY.flags(true, false, false, true, true, false), allIgnored),
                            "ignored slots are not threats even on fire");
                    check(route, hungry, one(StimulusKind.FOOD, 1, 0.75F), Action.EAT, 0);
                }
            }
            for (StimulusKind kind : StimulusKind.values()) {
                State state = switch (kind) {
                    case THREAT -> new State(0.1F, 1, 0, 2);
                    case FOOD -> hungry;
                    default -> HEALTHY;
                };
                Stimulus[] input = {null, new Stimulus(null, 0, 100, true, true), null,
                        stimulus(kind, 1, 0.75F), null};
                Decision result = checkJavaFfm(route, state, input);
                assertEquals(3, result.stimulusIndex(), "all kinds keep their original slot");
            }
        }
    }

    @Test
    void nonfiniteNegativeAndExtremeStateAndStimulusNumbersKeepSanitization() {
        Route route = new Route(null, null);
        Stimulus[] competing = {
                stimulus(StimulusKind.THREAT, 10, 0.1F),
                stimulus(StimulusKind.PREY, 3, 0.5F),
                stimulus(StimulusKind.FOOD, 1, 0.5F),
                stimulus(StimulusKind.CURIOSITY, 2, 0.5F)
        };
        for (float value : new float[] {
                Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY,
                -Float.MAX_VALUE, -1, 0, Float.MIN_VALUE, 1, 2, Float.MAX_VALUE
        }) {
            check(route, new State(value, 0.8F, 0.9F, 2), competing);
            check(route, new State(0.9F, value, 0.9F, 2), competing);
            check(route, new State(0.9F, 0.8F, value, 2), competing);
            check(route, new State(0.9F, 0.8F, 0.9F, value), competing);
            check(route, new State(0.9F, 0.8F, 0.9F, 2).danger(value), competing);
            for (StimulusKind kind : StimulusKind.values()) {
                State state = kind == StimulusKind.FOOD ? new State(1, 0.5F, 0, 2) : HEALTHY;
                check(route, state, one(kind, value, 0.5F));
            }
        }
        for (float strength : new float[] {
                Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, -1, 0, Float.MIN_VALUE, 0.5F, 1
        }) {
            for (StimulusKind kind : StimulusKind.values()) {
                State state = kind == StimulusKind.FOOD ? new State(1, 0.5F, 0, 2) : HEALTHY;
                check(route, state, one(kind, 2, strength));
            }
        }
        for (Profile profile : new Profile[] {
                new Profile(-1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
                new Profile(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY,
                        Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY,
                        -1, Float.NaN, -1, Float.POSITIVE_INFINITY)
        }) {
            Route custom = new Route(null, profile);
            check(custom, HEALTHY, competing);
            check(custom, new State(0.25F, 0.5F, 0, 2), competing);
            check(custom, HEALTHY, one(StimulusKind.CURIOSITY, 2, 0.5F));
        }
    }

    @Test
    void everyProfileFieldKeepsJavaBranchingForNonfiniteNegativeAndZeroValues() {
        State[] states = {
                new State(0.25F, 1, 0, 2),
                HEALTHY.danger(0.8F),
                new State(0.49F, 1, 0, 2),
                HEALTHY.flags(true, false, false, false, true, false),
                HEALTHY,
                new State(1, 0.5F, 0, 2),
                new State(1, 0.1F, 0, 2),
                HEALTHY,
                new State(1, 0.3F, 0, 2),
                HEALTHY
        };
        Stimulus[][] inputs = {
                one(StimulusKind.THREAT, 10, 0.1F),
                one(StimulusKind.THREAT, 10, 0.1F),
                one(StimulusKind.THREAT, 3, 0.1F),
                one(StimulusKind.THREAT, -0.0F, 0.8F),
                one(StimulusKind.PREY, 2, Float.MAX_VALUE),
                one(StimulusKind.FOOD, 2, 0.5F),
                EMPTY,
                one(StimulusKind.CURIOSITY, 2, Float.MAX_VALUE),
                EMPTY,
                EMPTY
        };
        for (int field = 0; field < 10; ++field) {
            for (float value : new float[] {
                    Float.NaN, Float.intBitsToFloat(0xffc01234),
                    Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY,
                    -Float.MAX_VALUE, -1, -0.0F, 0.0F, Float.MIN_VALUE, 1, Float.MAX_VALUE
            }) {
                Profile profile = profileWithField(field, value);
                for (int scenario = 0; scenario < states.length; ++scenario) {
                    checkJavaFfm(new Route(null, profile), states[scenario], inputs[scenario]);
                }
            }
        }
    }

    @Test
    void extremeStimulusScoresKeepSelectionAndAllActionOutputs() {
        for (StimulusKind kind : StimulusKind.values()) {
            State state = switch (kind) {
                case THREAT -> new State(0.1F, 1, 0, 2);
                case FOOD -> new State(1, 0.5F, 0, 2);
                default -> HEALTHY;
            };
            for (float value : new float[] {
                    Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY,
                    -Float.MAX_VALUE, -0.0F, 0.0F, Float.MIN_VALUE, 2, Float.MAX_VALUE
            }) {
                Stimulus[] stimuli = {
                        stimulus(kind, Float.MAX_VALUE, value),
                        stimulus(kind, value, Float.MAX_VALUE),
                        stimulus(kind, -0.0F, Math.nextDown(Float.MAX_VALUE))
                };
                checkJavaFfm(new Route(null, null), state, stimuli);
                checkJavaFfm(new Route(Species.WOLF, CUSTOM), state, stimuli);
            }
        }
    }

    @Test
    void legacyJniClampsCuriosityWhileJavaAndFfmKeepStrengthAboveOne() {
        for (Route route : routes()) {
            for (float strength : new float[] {Math.nextUp(1.0F), 2, Float.MAX_VALUE}) {
                assertKnownDifference(route, HEALTHY, one(StimulusKind.CURIOSITY, 2, strength),
                        new Decision(Action.INVESTIGATE, 0, 1, 0.6F, 1),
                        new Decision(Action.INVESTIGATE, 0, strength, 0.6F, 1));
            }
        }
    }

    @Test
    void nanCloseThreatDistanceKeepsLegacyJniMaxOrderAndJavaFfmNanPropagation() {
        Profile profile = new Profile(0.35F, 0.65F, 0.75F, 0.55F, 0.35F,
                0.60F, 0.20F, 0.40F, Float.NaN, 2.5F);
        // C++ std::max(3, NaN) retains 3; Java Math.max(3, NaN) yields NaN.
        assertKnownDifference(new Route(null, profile), new State(0.25F, 1, 0, 2),
                one(StimulusKind.THREAT, 3, 0.8F),
                new Decision(Action.FLEE, 0, 0.75F, 1, 3),
                new Decision(Action.FLEE, 0, 0.75F, 1, Float.NaN));
    }

    @Test
    void signedZeroMatchesJavaFfmByBitsAndKeepsLegacyJniDifferencesExplicit() {
        // std::max(value, +0) and std::clamp retain a first-argument -0.
        // Java's Math.max(+0, value) used by the clamps produces +0 instead.
        for (Route route : routes()) {
            assertKnownDifference(route, new State(1, 1, 1, -0.0F), one(StimulusKind.PREY, 1, 0.5F),
                    new Decision(Action.PURSUE, 0, 0.8F, 1, -0.0F),
                    new Decision(Action.PURSUE, 0, 0.8F, 1, 0.0F));
            State fire = HEALTHY.flags(true, false, false, false, true, false).danger(-0.0F);
            assertKnownDifference(route, fire, EMPTY,
                    new Decision(Action.FLEE, -1, -0.0F, 1, 8),
                    new Decision(Action.FLEE, -1, 0.0F, 1, 8));
        }
        Profile profile = new Profile(0.35F, 0.65F, 0.75F, 0.55F, 0.35F,
                0.60F, 0.20F, -1, 4, 2.5F);
        assertKnownDifference(new Route(null, profile), HEALTHY, one(StimulusKind.CURIOSITY, 1, -0.0F),
                new Decision(Action.INVESTIGATE, 0, -0.0F, 0.6F, 1),
                new Decision(Action.INVESTIGATE, 0, 0.0F, 0.6F, 1));
        check(new Route(null, null), new State(-0.0F, -0.0F, -0.0F, 2), EMPTY, Action.REST, -1);
    }

    @Test
    void rewrittenInputsCrossReusable4096ByteBoundaryInBothDirections() throws Exception {
        exerciseScratch(0, null);
    }

    @Test
    @Timeout(30)
    void fourThreadsKeepDifferentDecisionsAndScratchIsolated() throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(4);
        var executor = Executors.newFixedThreadPool(4, runnable -> {
            Thread thread = new Thread(runnable, "biological-ai-ffm-parity");
            thread.setDaemon(true);
            return thread;
        });
        var completed = new ExecutorCompletionService<Void>(executor);
        var futures = new ArrayList<Future<Void>>();
        try {
            for (int worker = 0; worker < 4; ++worker) {
                int id = worker;
                futures.add(completed.submit(() -> {
                    try {
                        exerciseScratch(id, barrier);
                        return null;
                    } catch (Exception | Error failure) {
                        barrier.reset();
                        throw failure;
                    }
                }));
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            for (int worker = 0; worker < 4; ++worker) {
                Future<Void> result = completed.poll(Math.max(1L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                assertNotNull(result, "Workers did not finish before the shared deadline");
                result.get();
            }
        } finally {
            for (Future<Void> future : futures) future.cancel(true);
            barrier.reset();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "Workers did not stop");
        }
    }

    private static void exerciseScratch(int worker, CyclicBarrier barrier) throws Exception {
        // state 20 + profile 40 + output 20 + wire 16*n + decoded scratch 16*n.
        // n=125 needs 4080 bytes; n=126 needs 4112 and must use overflow storage.
        Stimulus[] small = new Stimulus[1];
        Stimulus[] inside = new Stimulus[125];
        Stimulus[] outside = new Stimulus[126];
        Stimulus[][] calls = {inside, outside, small, EMPTY, outside, inside, small, outside};
        Species[] species = Species.values();
        for (int turn = 0; turn < calls.length; ++turn) {
            Stimulus[] stimuli = calls[turn];
            int role = (worker + turn) % 4;
            Route route = (turn & 1) == 0
                    ? new Route(species[(worker * 3 + turn) % species.length], null)
                    : new Route(null, CUSTOM);
            State state = switch (role) {
                case 0 -> new State(0.1F, 1, 0, 2).flags(true, false, false, true, false, false);
                case 1 -> new State(1, 1, 1, 1.5F + worker);
                case 2 -> new State(1, 0.5F, 0, 2);
                default -> new State(1, 1, 0, 2);
            };
            StimulusKind kind = StimulusKind.values()[role];
            for (int i = 0; i < stimuli.length; ++i) {
                stimuli[i] = new Stimulus(StimulusKind.values()[(i + turn) % 4],
                        i + worker + 10, 100, false, false);
            }
            int selected = stimuli.length == 0 ? -1 : (worker * 11 + turn * 7) % stimuli.length;
            if (selected >= 0) {
                stimuli[selected] = stimulus(kind, role == 2 ? 1 : 3 + worker, 0.8F);
            }
            Action expected = switch (role) {
                case 0 -> Action.FLEE;
                case 1 -> selected < 0 ? Action.IDLE : Action.PURSUE;
                case 2 -> selected < 0 ? Action.IDLE : Action.EAT;
                default -> selected < 0 ? Action.IDLE : Action.INVESTIGATE;
            };
            if (barrier != null) barrier.await(5, TimeUnit.SECONDS);
            check(route, state, stimuli, expected, selected);
            if (barrier != null) barrier.await(5, TimeUnit.SECONDS);
        }
    }

    private static Decision check(Route route, State state, Stimulus[] stimuli, Action action, int index) {
        Decision result = check(route, state, stimuli);
        assertEquals(action, result.action(), route + " action");
        assertEquals(index, result.stimulusIndex(), route + " index");
        return result;
    }

    private static Decision check(Route route, State state, Stimulus[] stimuli) {
        Stimulus[] before = stimuli == null ? null : stimuli.clone();
        Profile profile = effectiveProfile(route);
        Decision java = javaDecision(profile, state, stimuli);
        // JNI's raw wrapper does not normalize null arrays/profiles; normalize only its reference inputs.
        Decision jni = jni(new Route(route.species(), profile), state, stimuli == null ? EMPTY : stimuli);
        Decision ffm = ffm(route, state, stimuli);
        String context = route + " state=" + state + " count=" + (stimuli == null ? "null" : stimuli.length);
        assertDecision(java, ffm, context + " Java/FFM");
        assertDecision(java, jni, context + " unchanged legacy JNI on shared-contract inputs");
        assertArrayEquals(before, stimuli, context + " input preserved");
        return ffm;
    }

    private static Decision checkJavaFfm(Route route, State state, Stimulus[] stimuli) {
        Stimulus[] before = stimuli == null ? null : stimuli.clone();
        Decision expected = javaDecision(effectiveProfile(route), state, stimuli);
        Decision actual = ffm(route, state, stimuli);
        assertDecision(expected, actual, route + " Java/FFM state=" + state);
        assertArrayEquals(before, stimuli, "input preserved");
        return actual;
    }

    private static void assertKnownDifference(Route route, State state, Stimulus[] stimuli,
                                             Decision nativeExpected, Decision javaExpected) {
        Stimulus[] before = stimuli.clone();
        Profile profile = effectiveProfile(route);
        Decision jni = jni(new Route(route.species(), profile), state, stimuli);
        Decision ffm = ffm(route, state, stimuli);
        assertDecision(nativeExpected, jni, route + " unchanged legacy JNI contract");
        assertDecision(javaExpected, ffm, route + " FFM follows Java contract");
        assertDecision(javaExpected, javaDecision(profile, state, stimuli), route + " Java contract");
        assertArrayEquals(before, stimuli, "input preserved");
    }

    private static Decision ffm(Route route, State s, Stimulus[] stimuli) {
        Decision result = route.species() == null || route.profile() != null
                ? NativeBiologicalAi.ffmDecideWrapper(s.health(), s.energy(), s.aggression(), s.attackRange(),
                        s.onFire(), s.canAttack(), s.canConsumeFood(), s.danger(), s.shelter(),
                        s.idleSafely(), s.pathToFood(), stimuli, route.profile())
                : NativeBiologicalAi.ffmDecideForSpeciesWrapper(route.species(),
                        s.health(), s.energy(), s.aggression(), s.attackRange(),
                        s.onFire(), s.canAttack(), s.canConsumeFood(), s.danger(), s.shelter(),
                        s.idleSafely(), s.pathToFood(), stimuli);
        assertNotNull(result, "Missing BiologicalAiFfm/lattice_biological_ai_decide_v1: " + route);
        return result;
    }

    private static Decision directFfm(NativeBiologicalAi.ForeignDecision foreign, Route route,
                                      State s, Stimulus[] stimuli) {
        Decision result = foreign.decide(route.species(), route.profile(),
                s.health(), s.energy(), s.aggression(), s.attackRange(),
                s.onFire(), s.canAttack(), s.canConsumeFood(), s.danger(), s.shelter(),
                s.idleSafely(), s.pathToFood(), stimuli);
        assertNotNull(result, "Direct BiologicalAiFfm decision unavailable: " + route);
        return result;
    }

    private static Decision jni(Route route, State s, Stimulus[] stimuli) {
        return route.species() == null
                ? NativeBiologicalAi.nativeDecideWrapper(s.health(), s.energy(), s.aggression(), s.attackRange(),
                        s.onFire(), s.canAttack(), s.canConsumeFood(), s.danger(), s.shelter(),
                        s.idleSafely(), s.pathToFood(), stimuli, route.profile())
                : NativeBiologicalAi.nativeDecideForSpeciesWrapper(route.species(),
                        s.health(), s.energy(), s.aggression(), s.attackRange(),
                        s.onFire(), s.canAttack(), s.canConsumeFood(), s.danger(), s.shelter(),
                        s.idleSafely(), s.pathToFood(), stimuli);
    }

    private static Decision javaDecision(Profile profile, State s, Stimulus[] stimuli) {
        return NativeBiologicalAi.javaDecide(s.health(), s.energy(), s.aggression(), s.attackRange(),
                s.onFire(), s.canAttack(), s.canConsumeFood(), s.danger(), s.shelter(),
                s.idleSafely(), s.pathToFood(), stimuli, profile);
    }

    private static void assertDecision(Decision expected, Decision actual, String context) {
        assertNotNull(actual, context);
        assertEquals(expected.action(), actual.action(), context + " action");
        assertEquals(expected.stimulusIndex(), actual.stimulusIndex(), context + " index");
        assertBits(expected.urgency(), actual.urgency(), context + " urgency");
        assertBits(expected.moveSpeed(), actual.moveSpeed(), context + " speed");
        assertBits(expected.desiredRange(), actual.desiredRange(), context + " range");
    }

    private static void assertBits(float expected, float actual, String context) {
        assertEquals(Float.floatToRawIntBits(expected), Float.floatToRawIntBits(actual), context);
    }

    private static List<Route> routes() {
        var routes = new ArrayList<Route>();
        for (Species species : Species.values()) routes.add(new Route(species, null));
        routes.add(new Route(null, null));
        routes.add(new Route(null, NativeBiologicalAi.DEFAULT_PROFILE));
        routes.add(new Route(null, CUSTOM));
        routes.add(new Route(null, BiologicalAiProfiles.KILLER_RABBIT));
        return routes;
    }

    private static Profile effectiveProfile(Route route) {
        if (route.profile() != null) return route.profile();
        if (route.species() == null) {
            return NativeBiologicalAi.DEFAULT_PROFILE;
        }
        return switch (route.species()) {
            case GENERIC -> NativeBiologicalAi.DEFAULT_PROFILE;
            case SHEEP -> BiologicalAiProfiles.SHEEP;
            case PIG -> BiologicalAiProfiles.PIG;
            case COW -> BiologicalAiProfiles.COW;
            case CHICKEN -> BiologicalAiProfiles.CHICKEN;
            case RABBIT -> BiologicalAiProfiles.RABBIT;
            case BEE -> BiologicalAiProfiles.BEE;
            case GOAT -> BiologicalAiProfiles.GOAT;
            case ARMADILLO -> BiologicalAiProfiles.ARMADILLO;
            case CAMEL -> BiologicalAiProfiles.CAMEL;
            case FROG -> BiologicalAiProfiles.FROG;
            case TURTLE -> BiologicalAiProfiles.TURTLE;
            case AXOLOTL -> BiologicalAiProfiles.AXOLOTL;
            case SNIFFER -> BiologicalAiProfiles.SNIFFER;
            case LLAMA -> BiologicalAiProfiles.LLAMA;
            case PANDA -> BiologicalAiProfiles.PANDA;
            case OCELOT -> BiologicalAiProfiles.OCELOT;
            case WOLF -> BiologicalAiProfiles.WOLF;
            case CAT -> BiologicalAiProfiles.CAT;
            case FOX -> BiologicalAiProfiles.FOX;
        };
    }

    private static float[] around(float value) {
        return new float[] {Math.nextDown(value), value, Math.nextUp(value)};
    }

    private static Profile profileWithField(int field, float value) {
        Profile p = NativeBiologicalAi.DEFAULT_PROFILE;
        float[] values = {p.fleeHealthThreshold(), p.fleeDangerThreshold(), p.fleeThreatStrength(),
                p.attackHealthThreshold(), p.attackEnergyThreshold(), p.seekFoodEnergyThreshold(),
                p.restEnergyThreshold(), p.curiosityStrengthThreshold(), p.closeThreatDistance(),
                p.closeFoodDistance()};
        values[field] = value;
        return new Profile(values[0], values[1], values[2], values[3], values[4],
                values[5], values[6], values[7], values[8], values[9]);
    }

    private static Stimulus[] one(StimulusKind kind, float distance, float strength) {
        return new Stimulus[] {stimulus(kind, distance, strength)};
    }

    private static Stimulus stimulus(StimulusKind kind, float distance, float strength) {
        return new Stimulus(kind, distance, strength, true, true);
    }

    private record Route(Species species, Profile profile) {}

    private record State(float health, float energy, float aggression, float attackRange,
                         boolean onFire, boolean canAttack, boolean canConsumeFood, float danger,
                         boolean shelter, boolean idleSafely, boolean pathToFood) {
        State(float health, float energy, float aggression, float attackRange) {
            this(health, energy, aggression, attackRange, false, true, true, 0, false, true, true);
        }

        State flags(boolean fire, boolean attack, boolean consume, boolean hasShelter, boolean idle, boolean path) {
            return new State(health, energy, aggression, attackRange, fire, attack, consume, danger, hasShelter, idle, path);
        }

        State danger(float value) {
            return new State(health, energy, aggression, attackRange,
                    onFire, canAttack, canConsumeFood, value, shelter, idleSafely, pathToFood);
        }
    }
}

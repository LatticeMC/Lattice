package com.latticemc.lattice.nativelib;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import com.latticemc.lattice.nativelib.NativeBiologicalAi.Action;
import com.latticemc.lattice.nativelib.NativeBiologicalAi.Decision;
import com.latticemc.lattice.nativelib.NativeBiologicalAi.Profile;
import com.latticemc.lattice.nativelib.NativeBiologicalAi.Species;
import com.latticemc.lattice.nativelib.NativeBiologicalAi.Stimulus;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;

final class BiologicalAiFfm implements NativeBiologicalAi.ForeignDecision {
    private static final String SYMBOL = "lattice_biological_ai_decide_v1";
    private static final MethodHandle DECIDE = EntityDowncalls.find(SYMBOL, FunctionDescriptor.of(JAVA_INT,
            JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_LONG, ADDRESS));
    private static final Action[] ACTIONS = Action.values();
    private static final long STATE_BYTES = 20;
    private static final long PROFILE_OFFSET = STATE_BYTES;
    private static final long PROFILE_BYTES = 40;
    private static final long OUTPUT_OFFSET = PROFILE_OFFSET + PROFILE_BYTES;
    private static final long OUTPUT_BYTES = 20;
    private static final long STIMULI_OFFSET = OUTPUT_OFFSET + OUTPUT_BYTES;
    private static final long STIMULUS_BYTES = 16;
    private static final long DECODED_BYTES = 16;
    private static final long REUSABLE_BYTES = 4096;

    // Each thread owns one reachable segment from an automatic arena. Every
    // downcall borrows its slices synchronously and the core makes no callbacks.
    private static final ThreadLocal<MemorySegment> REUSABLE = ThreadLocal.withInitial(
            () -> Arena.ofAuto().allocate(REUSABLE_BYTES, JAVA_FLOAT.byteAlignment()));

    @Override
    public boolean isAvailable() {
        return DECIDE != null;
    }

    @Override
    public Decision decide(Species species, Profile profile, float healthRatio, float energyRatio,
                           float aggression, float attackRange, boolean isOnFire, boolean canAttack,
                           boolean canConsumeFood, float ambientDanger, boolean hasShelter,
                           boolean canIdleSafely, boolean canPathToFood, Stimulus[] stimuli) {
        if (DECIDE == null) return null;
        Profile safeProfile = NativeBiologicalAi.resolveProfile(
                species == null ? Species.GENERIC : species, profile);
        int count = stimuli == null ? 0 : stimuli.length;
        long stimulusBytes = count * STIMULUS_BYTES;
        long decodedBytes = count * DECODED_BYTES;
        long bytes = STIMULI_OFFSET + stimulusBytes + decodedBytes;
        try (Arena overflow = bytes > REUSABLE_BYTES ? Arena.ofConfined() : null) {
            MemorySegment buffer = overflow == null ? REUSABLE.get()
                    : overflow.allocate(bytes, JAVA_FLOAT.byteAlignment());
            MemorySegment state = buffer.asSlice(0, STATE_BYTES);
            state.set(JAVA_FLOAT, 0, healthRatio);
            state.set(JAVA_FLOAT, 4, energyRatio);
            state.set(JAVA_FLOAT, 8, aggression);
            state.set(JAVA_FLOAT, 12, attackRange);
            state.set(JAVA_FLOAT, 16, ambientDanger);
            int flags = (isOnFire ? 1 : 0) | (canAttack ? 2 : 0) | (canConsumeFood ? 4 : 0)
                    | (hasShelter ? 8 : 0) | (canIdleSafely ? 16 : 0) | (canPathToFood ? 32 : 0);
            MemorySegment profileValues = buffer.asSlice(PROFILE_OFFSET, PROFILE_BYTES);
            writeProfile(profileValues, safeProfile);
            MemorySegment encoded = MemorySegment.NULL;
            MemorySegment decoded = MemorySegment.NULL;
            if (count != 0) {
                encoded = buffer.asSlice(STIMULI_OFFSET, stimulusBytes);
                decoded = buffer.asSlice(STIMULI_OFFSET + stimulusBytes, decodedBytes);
                for (int i = 0; i < count; ++i) {
                    Stimulus stimulus = stimuli[i];
                    long offset = i * STIMULUS_BYTES;
                    // Invisible slots preserve Java's original indices and nonempty-array fallback.
                    boolean ignored = stimulus == null || stimulus.kind() == null;
                    encoded.set(JAVA_INT, offset, ignored ? 0 : stimulus.kind().ordinal());
                    encoded.set(JAVA_FLOAT, offset + 4, ignored ? 0.0F : stimulus.distance());
                    encoded.set(JAVA_FLOAT, offset + 8, ignored ? 0.0F : stimulus.strength());
                    encoded.set(JAVA_INT, offset + 12, ignored ? 0
                            : (stimulus.visible() ? 1 : 0) | (stimulus.reachable() ? 2 : 0));
                }
            }
            MemorySegment output = buffer.asSlice(OUTPUT_OFFSET, OUTPUT_BYTES);
            int status = (int) DECIDE.invokeExact(-1,
                    state, flags, profileValues, encoded, count, decoded, decodedBytes, output);
            if (status != 0) {
                throw new IllegalStateException(SYMBOL + " rejected arguments: " + status);
            }
            int action = output.get(JAVA_INT, 0);
            int index = output.get(JAVA_INT, 4);
            if (action < 0 || action >= ACTIONS.length || index < -1 || index >= count) {
                throw new IllegalStateException(SYMBOL + " returned invalid decision: " + action + "/" + index);
            }
            Action selected = ACTIONS[action];
            float urgency = output.get(JAVA_FLOAT, 8);
            float range = output.get(JAVA_FLOAT, 16);
            // The shared core retains legacy JNI clamping and std::max semantics.
            if (selected == Action.INVESTIGATE) {
                urgency = clampNonNegative(stimuli[index].strength());
            } else if (selected == Action.FLEE && index >= 0) {
                range = Math.max(clampNonNegative(stimuli[index].distance()), safeProfile.closeThreatDistance());
            }
            return new Decision(selected, index, javaZero(urgency),
                    javaZero(output.get(JAVA_FLOAT, 12)), javaZero(range));
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException(SYMBOL + " downcall failed", failure);
        }
    }

    private static float clampNonNegative(float value) {
        return Float.isFinite(value) ? Math.max(0.0F, value) : 0.0F;
    }

    private static float javaZero(float value) {
        return value == 0.0F ? 0.0F : value;
    }

    private static void writeProfile(MemorySegment output, Profile profile) {
        output.set(JAVA_FLOAT, 0, profile.fleeHealthThreshold());
        output.set(JAVA_FLOAT, 4, profile.fleeDangerThreshold());
        output.set(JAVA_FLOAT, 8, profile.fleeThreatStrength());
        output.set(JAVA_FLOAT, 12, profile.attackHealthThreshold());
        output.set(JAVA_FLOAT, 16, profile.attackEnergyThreshold());
        output.set(JAVA_FLOAT, 20, profile.seekFoodEnergyThreshold());
        output.set(JAVA_FLOAT, 24, profile.restEnergyThreshold());
        output.set(JAVA_FLOAT, 28, profile.curiosityStrengthThreshold());
        output.set(JAVA_FLOAT, 32, profile.closeThreatDistance());
        output.set(JAVA_FLOAT, 36, profile.closeFoodDistance());
    }
}

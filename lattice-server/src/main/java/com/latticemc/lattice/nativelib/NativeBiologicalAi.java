package com.latticemc.lattice.nativelib;

public final class NativeBiologicalAi {
    private static final int EXPECTED_NATIVE_ABI = 5;
    private static final int MIN_NATIVE_STIMULI =
            Integer.getInteger("lattice.nativeBiologicalAi.minStimuli", Integer.MAX_VALUE);
    private static volatile boolean nativeChecked;
    private static volatile boolean nativeCompatible;
    private static volatile boolean nativeDisabled;

    public enum Species {
        GENERIC,
        SHEEP,
        PIG,
        COW,
        CHICKEN,
        RABBIT,
        BEE,
        GOAT,
        ARMADILLO,
        CAMEL,
        FROG,
        TURTLE,
        AXOLOTL,
        SNIFFER,
        LLAMA,
        PANDA,
        OCELOT,
        WOLF,
        CAT,
        FOX,
    }

    public enum StimulusKind {
        THREAT,
        PREY,
        FOOD,
        CURIOSITY,
    }

    public enum Action {
        IDLE,
        WANDER,
        REST,
        FLEE,
        PURSUE,
        EAT,
        INVESTIGATE,
    }

    public record Stimulus(StimulusKind kind,
                           float distance,
                           float strength,
                           boolean visible,
                           boolean reachable) {}

    public record Decision(Action action,
                           int stimulusIndex,
                           float urgency,
                           float moveSpeed,
                           float desiredRange) {}

    public record Profile(float fleeHealthThreshold,
                           float fleeDangerThreshold,
                           float fleeThreatStrength,
                           float attackHealthThreshold,
                           float attackEnergyThreshold,
                           float seekFoodEnergyThreshold,
                          float restEnergyThreshold,
                          float curiosityStrengthThreshold,
                          float closeThreatDistance,
                          float closeFoodDistance) {}

    private static final int VISIBLE_FLAG = 1;
    private static final int REACHABLE_FLAG = 2;
    public static final Profile DEFAULT_PROFILE = new Profile(0.35F, 0.65F, 0.75F, 0.55F, 0.35F, 0.60F, 0.20F, 0.40F, 4.0F, 2.5F);

    private NativeBiologicalAi() {}

    interface ForeignDecision {
        boolean isAvailable();

        Decision decide(Species species, Profile profile, float healthRatio, float energyRatio,
                        float aggression, float attackRange, boolean isOnFire, boolean canAttack,
                        boolean canConsumeFood, float ambientDanger, boolean hasShelter,
                        boolean canIdleSafely, boolean canPathToFood, Stimulus[] stimuli);
    }

    private static final class ForeignHolder {
        private static final ForeignDecision DECIDE = EntityForeign.load(ForeignDecision.class, "BiologicalAiFfm");
    }

    static ForeignDecision foreignDecision() {
        return ForeignHolder.DECIDE;
    }

    static int probeNativeAbiVersion() {
        return nativeAbiVersion();
    }

    public static boolean isAvailable() {
        LatticeNative.ensureLoaded();
        return isNativeUsable();
    }

    public static Decision decide(float healthRatio,
                                  float energyRatio,
                                  float aggression,
                                  float attackRange,
                                  boolean isOnFire,
                                  boolean canAttack,
                                  boolean canConsumeFood,
                                  float ambientDanger,
                                  boolean hasShelter,
                                  boolean canIdleSafely,
                                  boolean canPathToFood,
                                  Stimulus[] stimuli,
                                  Profile profile) {
        final Stimulus[] safeStimuli = stimuli != null ? stimuli : new Stimulus[0];
        final Profile safeProfile = profile != null ? profile : DEFAULT_PROFILE;
        final boolean useNative = shouldUseNative(safeStimuli.length);
        if (useNative) {
            LatticeNative.ensureLoaded();
        }
        if (useNative && isNativeUsable()) {
            try {
                final Decision foreign = ffmDecideWrapper(healthRatio, energyRatio, aggression, attackRange,
                        isOnFire, canAttack, canConsumeFood,
                        ambientDanger, hasShelter, canIdleSafely, canPathToFood,
                        safeStimuli, safeProfile);
                if (foreign != null) return foreign;

                return nativeDecideWrapper(healthRatio, energyRatio, aggression, attackRange,
                        isOnFire, canAttack, canConsumeFood,
                        ambientDanger, hasShelter, canIdleSafely, canPathToFood,
                        safeStimuli, safeProfile);
            } catch (UnsatisfiedLinkError | RuntimeException e) {
                disableNative(e);
            }
        }
        return javaDecide(healthRatio, energyRatio, aggression, attackRange,
                isOnFire, canAttack, canConsumeFood,
                ambientDanger, hasShelter, canIdleSafely, canPathToFood,
                safeStimuli, safeProfile);
    }

    public static Decision decide(Species species,
                                  float healthRatio,
                                  float energyRatio,
                                  float aggression,
                                  float attackRange,
                                  boolean isOnFire,
                                  boolean canAttack,
                                  boolean canConsumeFood,
                                  float ambientDanger,
                                  boolean hasShelter,
                                  boolean canIdleSafely,
                                  boolean canPathToFood,
                                  Stimulus[] stimuli,
                                  Profile fallbackProfile) {
        final Species safeSpecies = species != null ? species : Species.GENERIC;
        final Stimulus[] safeStimuli = stimuli != null ? stimuli : new Stimulus[0];
        final Profile safeProfile = resolveProfile(safeSpecies, fallbackProfile);
        final boolean useNative = shouldUseNative(safeStimuli.length);
        if (useNative) {
            LatticeNative.ensureLoaded();
        }
        if (useNative && isNativeUsable()) {
            try {
                final Decision foreign = ffmDecideWrapper(healthRatio, energyRatio, aggression, attackRange,
                        isOnFire, canAttack, canConsumeFood,
                        ambientDanger, hasShelter, canIdleSafely, canPathToFood,
                        safeStimuli, safeProfile);
                if (foreign != null) return foreign;

                return nativeDecideForSpeciesWrapper(safeSpecies,
                        healthRatio, energyRatio, aggression, attackRange,
                        isOnFire, canAttack, canConsumeFood,
                        ambientDanger, hasShelter, canIdleSafely, canPathToFood,
                        safeStimuli);
            } catch (UnsatisfiedLinkError | RuntimeException e) {
                disableNative(e);
            }
        }
        return javaDecide(healthRatio, energyRatio, aggression, attackRange,
                isOnFire, canAttack, canConsumeFood,
                ambientDanger, hasShelter, canIdleSafely, canPathToFood,
                safeStimuli, safeProfile);
    }

    public static Decision javaDecide(float healthRatio,
                                      float energyRatio,
                                      float aggression,
                                      float attackRange,
                                      boolean isOnFire,
                                      boolean canAttack,
                                      boolean canConsumeFood,
                                      float ambientDanger,
                                      boolean hasShelter,
                                      boolean canIdleSafely,
                                      boolean canPathToFood,
                                      Stimulus[] stimuli,
                                      Profile profile) {
        final float health = clampUnit(healthRatio, 1.0F);
        final float energy = clampUnit(energyRatio, 1.0F);
        final float aggressionValue = clampUnit(aggression, 0.0F);
        final float attackRangeValue = clampNonNegative(attackRange, 1.5F);
        final float ambientDangerValue = clampUnit(ambientDanger, 0.0F);
        final Profile safeProfile = profile != null ? profile : DEFAULT_PROFILE;
        final Stimulus[] safeStimuli = stimuli != null ? stimuli : new Stimulus[0];

        int threatIndex = -1;
        Stimulus threat = selectBestStimulus(safeStimuli, StimulusKind.THREAT, true, false);
        if (threat != null) {
            threatIndex = indexOf(safeStimuli, threat);
        }

        final boolean underImmediateThreat =
                threat != null && clampNonNegative(threat.distance(), 0.0F) <= safeProfile.closeThreatDistance();
        final boolean underStrongThreat = underImmediateThreat
                && clampNonNegative(threat.strength(), 0.0F) >= safeProfile.fleeThreatStrength();
        final boolean shouldFlee = isOnFire
                || (threat != null && (health <= safeProfile.fleeHealthThreshold() || ambientDangerValue >= safeProfile.fleeDangerThreshold()))
                || underStrongThreat
                || (underImmediateThreat && health < 0.5F);
        if (shouldFlee) {
            final float urgency = Math.max(ambientDangerValue, 1.0F - health);
            final float desiredRange = threat != null
                    ? Math.max(clampNonNegative(threat.distance(), 0.0F), safeProfile.closeThreatDistance())
                    : 8.0F;
            return new Decision(Action.FLEE, threatIndex, urgency,
                    hasShelter ? 1.2F : 1.0F, desiredRange);
        }

        if (canAttack
                && health >= safeProfile.attackHealthThreshold()
                && energy >= safeProfile.attackEnergyThreshold()
                && aggressionValue >= 0.5F) {
            Stimulus prey = selectBestStimulus(safeStimuli, StimulusKind.PREY, true, true);
            if (prey != null) {
                final float distance = clampNonNegative(prey.distance(), 0.0F);
                final float urgency = clampUnit(
                        aggressionValue * 0.6F + clampNonNegative(prey.strength(), 0.0F) * 0.4F,
                        0.0F);
                return new Decision(
                        Action.PURSUE,
                        indexOf(safeStimuli, prey),
                        urgency,
                        distance <= attackRangeValue ? 0.8F : 1.0F,
                        attackRangeValue);
            }
        }

        if (canConsumeFood && energy <= safeProfile.seekFoodEnergyThreshold() && canPathToFood) {
            Stimulus food = selectBestStimulus(safeStimuli, StimulusKind.FOOD, true, true);
            if (food != null) {
                final float distance = clampNonNegative(food.distance(), 0.0F);
                final float urgency = clampUnit(1.0F - energy, 0.0F);
                if (distance <= safeProfile.closeFoodDistance()) {
                    return new Decision(Action.EAT, indexOf(safeStimuli, food), urgency, 0.2F, 0.0F);
                }
                return new Decision(Action.PURSUE, indexOf(safeStimuli, food), urgency, 0.8F, 0.5F);
            }
        }

        if (energy <= safeProfile.restEnergyThreshold() && canIdleSafely) {
            return new Decision(Action.REST, -1, 1.0F - energy, 0.0F, 0.0F);
        }

        Stimulus curiosity = selectBestStimulus(safeStimuli, StimulusKind.CURIOSITY, true, true);
        if (curiosity != null
                && clampNonNegative(curiosity.strength(), 0.0F) >= safeProfile.curiosityStrengthThreshold()) {
            return new Decision(Action.INVESTIGATE,
                    indexOf(safeStimuli, curiosity),
                    clampNonNegative(curiosity.strength(), 0.0F),
                    0.6F,
                    1.0F);
        }

        if (canIdleSafely && energy < 0.4F) {
            return new Decision(Action.REST, -1, 0.4F - energy, 0.0F, 0.0F);
        }

        if (!canIdleSafely || safeStimuli.length > 0) {
            return new Decision(Action.WANDER, -1, 0.25F, 0.5F, 0.0F);
        }

        return new Decision(Action.IDLE, -1, 0.1F, 0.0F, 0.0F);
    }

    // 库加载后直接测量 FFM。没有对应绑定时返回 null。
    static Decision ffmDecideWrapper(float healthRatio, float energyRatio, float aggression, float attackRange,
                                     boolean isOnFire, boolean canAttack, boolean canConsumeFood,
                                     float ambientDanger, boolean hasShelter, boolean canIdleSafely,
                                     boolean canPathToFood, Stimulus[] stimuli, Profile profile) {
        return ffmDecide(null, profile, healthRatio, energyRatio, aggression, attackRange,
                isOnFire, canAttack, canConsumeFood, ambientDanger, hasShelter, canIdleSafely, canPathToFood, stimuli);
    }

    static Decision ffmDecideForSpeciesWrapper(Species species,
                                               float healthRatio, float energyRatio, float aggression, float attackRange,
                                               boolean isOnFire, boolean canAttack, boolean canConsumeFood,
                                               float ambientDanger, boolean hasShelter, boolean canIdleSafely,
                                               boolean canPathToFood, Stimulus[] stimuli) {
        return ffmDecide(species, null, healthRatio, energyRatio, aggression, attackRange,
                isOnFire, canAttack, canConsumeFood, ambientDanger, hasShelter, canIdleSafely, canPathToFood, stimuli);
    }

    private static Decision ffmDecide(Species species, Profile profile, float healthRatio, float energyRatio,
                                     float aggression, float attackRange, boolean isOnFire, boolean canAttack,
                                     boolean canConsumeFood, float ambientDanger, boolean hasShelter,
                                     boolean canIdleSafely, boolean canPathToFood, Stimulus[] stimuli) {
        if (!LatticeNative.isLoaded()) return null;
        final ForeignDecision foreign = foreignDecision();
        return foreign == null ? null : foreign.decide(species, profile, healthRatio, energyRatio, aggression,
                attackRange, isOnFire, canAttack, canConsumeFood, ambientDanger, hasShelter,
                canIdleSafely, canPathToFood, stimuli);
    }

    static Decision nativeDecideWrapper(float healthRatio,
                                                float energyRatio,
                                                float aggression,
                                                float attackRange,
                                                boolean isOnFire,
                                                boolean canAttack,
                                                boolean canConsumeFood,
                                                float ambientDanger,
                                                boolean hasShelter,
                                                boolean canIdleSafely,
                                                boolean canPathToFood,
                                                Stimulus[] stimuli,
                                                Profile profile) {
        final int[] stimulusKinds = new int[stimuli.length];
        final float[] stimulusDistances = new float[stimuli.length];
        final float[] stimulusStrengths = new float[stimuli.length];
        final int[] stimulusFlags = new int[stimuli.length];
        final float[] profileValues = new float[] {
                profile.fleeHealthThreshold(),
                profile.fleeDangerThreshold(),
                profile.fleeThreatStrength(),
                profile.attackHealthThreshold(),
                profile.attackEnergyThreshold(),
                profile.seekFoodEnergyThreshold(),
                profile.restEnergyThreshold(),
                profile.curiosityStrengthThreshold(),
                profile.closeThreatDistance(),
                profile.closeFoodDistance(),
        };
        for (int i = 0; i < stimuli.length; ++i) {
            final Stimulus stimulus = stimuli[i];
            stimulusKinds[i] = stimulus.kind().ordinal();
            stimulusDistances[i] = stimulus.distance();
            stimulusStrengths[i] = stimulus.strength();
            int flags = 0;
            if (stimulus.visible()) flags |= VISIBLE_FLAG;
            if (stimulus.reachable()) flags |= REACHABLE_FLAG;
            stimulusFlags[i] = flags;
        }

        final int[] outInts = new int[2];
        final float[] outFloats = new float[3];
        nativeDecide(healthRatio, energyRatio, aggression, attackRange,
                isOnFire, canAttack, canConsumeFood,
                ambientDanger, hasShelter, canIdleSafely, canPathToFood,
                profileValues,
                stimulusKinds, stimulusDistances, stimulusStrengths, stimulusFlags, stimuli.length,
                outInts, outFloats);
        return new Decision(Action.values()[outInts[0]], outInts[1], outFloats[0], outFloats[1], outFloats[2]);
    }

    static Decision nativeDecideForSpeciesWrapper(Species species,
                                                          float healthRatio,
                                                          float energyRatio,
                                                          float aggression,
                                                          float attackRange,
                                                          boolean isOnFire,
                                                          boolean canAttack,
                                                          boolean canConsumeFood,
                                                          float ambientDanger,
                                                          boolean hasShelter,
                                                          boolean canIdleSafely,
                                                          boolean canPathToFood,
                                                          Stimulus[] stimuli) {
        final int[] stimulusKinds = new int[stimuli.length];
        final float[] stimulusDistances = new float[stimuli.length];
        final float[] stimulusStrengths = new float[stimuli.length];
        final int[] stimulusFlags = new int[stimuli.length];
        for (int i = 0; i < stimuli.length; ++i) {
            final Stimulus stimulus = stimuli[i];
            stimulusKinds[i] = stimulus.kind().ordinal();
            stimulusDistances[i] = stimulus.distance();
            stimulusStrengths[i] = stimulus.strength();
            int flags = 0;
            if (stimulus.visible()) flags |= VISIBLE_FLAG;
            if (stimulus.reachable()) flags |= REACHABLE_FLAG;
            stimulusFlags[i] = flags;
        }

        final int[] outInts = new int[2];
        final float[] outFloats = new float[3];
        nativeDecideForSpecies(species.ordinal(),
                healthRatio, energyRatio, aggression, attackRange,
                isOnFire, canAttack, canConsumeFood,
                ambientDanger, hasShelter, canIdleSafely, canPathToFood,
                stimulusKinds, stimulusDistances, stimulusStrengths, stimulusFlags, stimuli.length,
                outInts, outFloats);
        return new Decision(Action.values()[outInts[0]], outInts[1], outFloats[0], outFloats[1], outFloats[2]);
    }

    static boolean shouldUseNative(int stimulusCount) {
        return shouldUseNative(stimulusCount, MIN_NATIVE_STIMULI);
    }

    static boolean shouldUseNative(int stimulusCount, int minimumNativeStimuli) {
        if (stimulusCount < 0) throw new IllegalArgumentException("negative stimulus count");
        return stimulusCount >= Math.max(0, minimumNativeStimuli);
    }

    private static Stimulus selectBestStimulus(Stimulus[] stimuli,
                                               StimulusKind kind,
                                               boolean requireVisible,
                                               boolean requireReachable) {
        Stimulus best = null;
        float bestScore = Float.NEGATIVE_INFINITY;
        for (Stimulus stimulus : stimuli) {
            if (stimulus == null || stimulus.kind() != kind) continue;
            if (requireVisible && !stimulus.visible()) continue;
            if (requireReachable && !stimulus.reachable()) continue;
            final float distance = clampNonNegative(stimulus.distance(), 0.0F);
            final float strength = clampNonNegative(stimulus.strength(), 0.0F);
            final float score = strength - distance * 0.1F;
            if (best == null || score > bestScore) {
                best = stimulus;
                bestScore = score;
            }
        }
        return best;
    }

    private static int indexOf(Stimulus[] stimuli, Stimulus target) {
        for (int i = 0; i < stimuli.length; ++i) {
            if (stimuli[i] == target) return i;
        }
        return -1;
    }

    static Profile resolveProfile(Species species, Profile fallbackProfile) {
        if (fallbackProfile != null) return fallbackProfile;
        return switch (species) {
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
            case GENERIC -> DEFAULT_PROFILE;
        };
    }

    private static boolean isNativeUsable() {
        if (!LatticeNative.isLoaded() || nativeDisabled) return false;
        final ForeignDecision foreign = foreignDecision();
        if (foreign != null && foreign.isAvailable()) return true;
        if (nativeChecked) return nativeCompatible;
        synchronized (NativeBiologicalAi.class) {
            if (nativeChecked) return nativeCompatible;
            try {
                final int actual = probeNativeAbiVersion();
                nativeCompatible = actual == EXPECTED_NATIVE_ABI;
                if (!nativeCompatible) {
                    LatticeNative.logFallbackOnce("biological_ai",
                            "native ABI mismatch: expected " + EXPECTED_NATIVE_ABI + ", got " + actual);
                }
            } catch (UnsatisfiedLinkError | RuntimeException e) {
                nativeCompatible = false;
                LatticeNative.logFallbackOnce("biological_ai",
                        "native ABI unavailable: " + e.getMessage());
            }
            nativeChecked = true;
            return nativeCompatible;
        }
    }

    private static void disableNative(Throwable throwable) {
        nativeDisabled = true;
        LatticeNative.logFallbackOnce("biological_ai", throwable.getMessage());
    }

    private static float clampUnit(float value, float fallback) {
        if (!Float.isFinite(value)) return fallback;
        return Math.max(0.0F, Math.min(1.0F, value));
    }

    private static float clampNonNegative(float value, float fallback) {
        if (!Float.isFinite(value)) return fallback;
        return Math.max(0.0F, value);
    }

    private static native int nativeAbiVersion();

    private static native void nativeDecide(
            float healthRatio,
            float energyRatio,
            float aggression,
            float attackRange,
            boolean isOnFire,
            boolean canAttack,
            boolean canConsumeFood,
            float ambientDanger,
            boolean hasShelter,
            boolean canIdleSafely,
            boolean canPathToFood,
            float[] profileValues,
            int[] stimulusKinds,
            float[] stimulusDistances,
            float[] stimulusStrengths,
            int[] stimulusFlags,
            int stimulusCount,
            int[] outInts,
            float[] outFloats);

    private static native void nativeDecideForSpecies(
            int species,
            float healthRatio,
            float energyRatio,
            float aggression,
            float attackRange,
            boolean isOnFire,
            boolean canAttack,
            boolean canConsumeFood,
            float ambientDanger,
            boolean hasShelter,
            boolean canIdleSafely,
            boolean canPathToFood,
            int[] stimulusKinds,
            float[] stimulusDistances,
            float[] stimulusStrengths,
            int[] stimulusFlags,
            int stimulusCount,
            int[] outInts,
            float[] outFloats);
}

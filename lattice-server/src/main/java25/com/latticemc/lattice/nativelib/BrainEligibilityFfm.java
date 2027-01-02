package com.latticemc.lattice.nativelib;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;

final class BrainEligibilityFfm implements NativeBrainEligibility.ForeignEvaluator {
    private static final String CSR_SYMBOL = "lattice_brain_evaluate_csr_v1";
    private static final String PACKED_SYMBOL = "lattice_brain_evaluate_packed_v1";
    private static final FunctionDescriptor CSR_DESCRIPTOR = FunctionDescriptor.ofVoid(
            JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS);
    private static final FunctionDescriptor PACKED_DESCRIPTOR = FunctionDescriptor.ofVoid(
            JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS);
    private static final long MAX_CRITICAL_WORK = 8192;
    private final MethodHandle csr;
    private final MethodHandle packed;
    private final MethodHandle criticalCsr;
    private final MethodHandle criticalPacked;

    BrainEligibilityFfm() {
        this(EntityDowncalls::find);
    }

    BrainEligibilityFfm(Resolver resolver) {
        this.csr = resolver.find(CSR_SYMBOL, CSR_DESCRIPTOR);
        this.packed = resolver.find(PACKED_SYMBOL, PACKED_DESCRIPTOR);
        this.criticalCsr = findCritical(resolver, CSR_SYMBOL, CSR_DESCRIPTOR, this.csr);
        this.criticalPacked = findCritical(resolver, PACKED_SYMBOL, PACKED_DESCRIPTOR, this.packed);
    }

    @Override
    public boolean hasCsr() {
        return this.csr != null;
    }

    @Override
    public boolean hasPacked() {
        return this.packed != null;
    }

    @Override
    public void evaluateCsr(NativeBrainEligibility.Batch batch, long[] outputEligibleBits) {
        int behaviors = batch.behaviorCount();
        if (behaviors == 0) return;
        int outputWords = NativeBrainEligibility.wordsForBehaviors(behaviors);
        // Validated CSR ranges are consecutive and cannot visit any requirement twice.
        long work = (long) behaviors + batch.requirementCount() + outputWords;
        try {
            if (this.criticalCsr != null && work <= MAX_CRITICAL_WORK) {
                this.criticalCsr.invokeExact(batch.entityCount(), batch.memoryTypeCount(), batch.memoryWordCount(), behaviors,
                        MemorySegment.ofArray(batch.registeredMemoryBits()), MemorySegment.ofArray(batch.presentMemoryBits()),
                        MemorySegment.ofArray(batch.behaviorEntityIndices()), MemorySegment.ofArray(batch.requirementOffsets()),
                        MemorySegment.ofArray(batch.requirementMemoryIds()), MemorySegment.ofArray(batch.requirementStatuses()),
                        MemorySegment.ofArray(outputEligibleBits));
                return;
            }
            try (Arena arena = Arena.ofConfined()) {
                boolean aliased = outputEligibleBits == batch.registeredMemoryBits()
                        || outputEligibleBits == batch.presentMemoryBits();
                MemorySegment output = allocateOutput(arena, outputEligibleBits, outputWords, aliased);
                this.csr.invokeExact(batch.entityCount(), batch.memoryTypeCount(), batch.memoryWordCount(), behaviors,
                        copyInput(arena, batch.registeredMemoryBits(), outputEligibleBits, output),
                        copyInput(arena, batch.presentMemoryBits(), outputEligibleBits, output),
                        arena.allocateFrom(JAVA_INT, batch.behaviorEntityIndices()),
                        arena.allocateFrom(JAVA_INT, batch.requirementOffsets()),
                        arena.allocateFrom(JAVA_INT, batch.requirementMemoryIds()),
                        arena.allocateFrom(JAVA_BYTE, batch.requirementStatuses()), output);
                MemorySegment.copy(output, JAVA_LONG, 0, outputEligibleBits, 0, outputWords);
            }
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException(CSR_SYMBOL + " downcall failed", failure);
        }
    }

    @Override
    public void evaluatePacked(NativeBrainEligibility.PackedBatch batch, long[] outputEligibleBits) {
        int behaviors = batch.behaviorCount();
        if (behaviors == 0) return;
        int outputWords = NativeBrainEligibility.wordsForBehaviors(behaviors);
        // Every behavior is visited, including batches with zero memory words.
        long work = behaviors * (1L + batch.memoryWordCount()) + outputWords;
        try {
            if (this.criticalPacked != null && work <= MAX_CRITICAL_WORK) {
                this.criticalPacked.invokeExact(batch.entityCount(), batch.memoryWordCount(), behaviors,
                        MemorySegment.ofArray(batch.registeredMemoryBits()), MemorySegment.ofArray(batch.presentMemoryBits()),
                        MemorySegment.ofArray(batch.behaviorEntityIndices()), MemorySegment.ofArray(batch.requiredRegisteredBits()),
                        MemorySegment.ofArray(batch.requiredPresentBits()), MemorySegment.ofArray(batch.requiredAbsentBits()),
                        MemorySegment.ofArray(outputEligibleBits));
                return;
            }
            try (Arena arena = Arena.ofConfined()) {
                boolean aliased = outputEligibleBits == batch.registeredMemoryBits()
                        || outputEligibleBits == batch.presentMemoryBits()
                        || outputEligibleBits == batch.requiredRegisteredBits()
                        || outputEligibleBits == batch.requiredPresentBits()
                        || outputEligibleBits == batch.requiredAbsentBits();
                MemorySegment output = allocateOutput(arena, outputEligibleBits, outputWords, aliased);
                this.packed.invokeExact(batch.entityCount(), batch.memoryWordCount(), behaviors,
                        copyInput(arena, batch.registeredMemoryBits(), outputEligibleBits, output),
                        copyInput(arena, batch.presentMemoryBits(), outputEligibleBits, output),
                        arena.allocateFrom(JAVA_INT, batch.behaviorEntityIndices()),
                        copyInput(arena, batch.requiredRegisteredBits(), outputEligibleBits, output),
                        copyInput(arena, batch.requiredPresentBits(), outputEligibleBits, output),
                        copyInput(arena, batch.requiredAbsentBits(), outputEligibleBits, output), output);
                MemorySegment.copy(output, JAVA_LONG, 0, outputEligibleBits, 0, outputWords);
            }
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException(PACKED_SYMBOL + " downcall failed", failure);
        }
    }

    private static MethodHandle findCritical(Resolver resolver, String symbol,
                                             FunctionDescriptor descriptor, MethodHandle normal) {
        if (normal == null) return null;
        try {
            return resolver.find(symbol, descriptor, Linker.Option.critical(true));
        } catch (UnsupportedOperationException unavailableCriticalCall) {
            return null;
        }
    }

    @FunctionalInterface
    interface Resolver {
        MethodHandle find(String symbol, FunctionDescriptor descriptor, Linker.Option... options);
    }

    // Share the native segment when the output also serves as an input plane.
    private static MemorySegment allocateOutput(Arena arena, long[] output, int words, boolean aliased) {
        return aliased ? arena.allocateFrom(JAVA_LONG, output) : arena.allocate(JAVA_LONG, words);
    }

    private static MemorySegment copyInput(Arena arena, long[] input, long[] output, MemorySegment outputSegment) {
        return input == output ? outputSegment : arena.allocateFrom(JAVA_LONG, input);
    }
}

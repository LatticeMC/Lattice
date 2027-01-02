package com.latticemc.lattice.nativelib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class NativeBrainFfmBoundaryTestSuite {
    private static final long CRITICAL_WORK_LIMIT = 8192;
    private static final long OUTPUT_TAIL = 0x13579bdf2468ace0L;
    private static final List<String> HANDLE_NAMES = List.of("csr", "packed", "criticalCsr", "criticalPacked");
    private static final ThreadLocal<int[]> CALL_COUNTS = ThreadLocal.withInitial(() -> new int[HANDLE_NAMES.size()]);
    private static NativeBrainEligibility.ForeignEvaluator foreign;

    @BeforeAll
    static void requireRealFfmHandles() throws ReflectiveOperationException {
        assumeTrue(Runtime.version().feature() >= 25, "Java 25 FFM tests");
        assertTrue(LatticeNative.isEntityFfmAllowed(), "Entity FFM must be enabled with native access");
        LatticeNative.ensureLoaded();
        assertTrue(LatticeNative.isLoaded(), LatticeNative::failureReason);

        // Keep the source compatible with Java 21 while constructing the real Java 25 backend.
        Class<?> implementation = Class.forName("com.latticemc.lattice.nativelib.BrainEligibilityFfm");
        foreign = (NativeBrainEligibility.ForeignEvaluator) implementation.getDeclaredConstructor().newInstance();
        assertTrue(foreign.hasCsr(), "Real CSR FFM symbol is required");
        assertTrue(foreign.hasPacked(), "Real packed FFM symbol is required");
        MethodHandle recordCall = MethodHandles.lookup().findStatic(NativeBrainFfmBoundaryTestSuite.class,
                "recordCall", MethodType.methodType(void.class, int.class));
        Map<String, MethodHandle> handles = new HashMap<>();
        for (int index = 0; index < HANDLE_NAMES.size(); ++index) {
            String name = HANDLE_NAMES.get(index);
            var field = implementation.getDeclaredField(name);
            field.setAccessible(true);
            assertTrue(field.get(foreign) instanceof MethodHandle,
                    name + " must be a real downcall handle to exercise both sides of the work boundary");
            MethodHandle realHandle = (MethodHandle) field.get(foreign);
            // Count before entering the unchanged real downcall, preserving its exact signature.
            handles.put(name, MethodHandles.foldArguments(realHandle,
                    MethodHandles.insertArguments(recordCall, 0, index)));
        }
        Class<?> resolverType = Class.forName(implementation.getName() + "$Resolver");
        Object resolver = Proxy.newProxyInstance(resolverType.getClassLoader(),
                new Class<?>[] {resolverType}, (proxy, method, arguments) -> {
                    assertEquals("find", method.getName(), "Only real downcall resolution is expected");
                    boolean critical = ((Object[]) arguments[2]).length != 0;
                    String name = switch ((String) arguments[0]) {
                        case "lattice_brain_evaluate_csr_v1" -> critical ? "criticalCsr" : "csr";
                        case "lattice_brain_evaluate_packed_v1" -> critical ? "criticalPacked" : "packed";
                        default -> throw new AssertionError("Unexpected Brain FFM symbol: " + arguments[0]);
                    };
                    return handles.get(name);
                });
        foreign = (NativeBrainEligibility.ForeignEvaluator)
                implementation.getDeclaredConstructor(resolverType).newInstance(resolver);
    }

    @Test
    void csrMatchesJavaAndSelectsExpectedRouteAtWork8192And8193() {
        for (int work : new int[] {8192, 8193}) {
            Fixture fixture = csrFixture(work, 0);
            checkRepeated(fixture);
        }
    }

    @Test
    void packedMatchesJavaAndSelectsExpectedRouteAtWork8192And8193WithNonzeroMemoryWords() {
        for (int work : new int[] {8192, 8193}) {
            Fixture fixture = packedFixture(work, 0);
            checkRepeated(fixture);
        }
    }

    @Test
    void zeroMemoryWordsStillCountBehaviorsAtBothWorkBoundaries() {
        for (int work : new int[] {8192, 8193}) {
            for (boolean packed : new boolean[] {false, true}) {
                Fixture fixture = zeroWordFixture(work, packed, 0);
                assertEquals(0, fixture.csr().memoryWordCount());
                assertEquals(0, fixture.csr().requirementCount());
                for (boolean eligible : NativeBrainEligibility.javaEvaluate(fixture.csr())) {
                    assertTrue(eligible, "A behavior without requirements must be eligible");
                }
                checkRepeated(fixture);
            }
        }
    }

    @Test
    @Timeout(30)
    void sharedRealBackendKeepsFourThreadsAndRefreshedInputsIsolated() throws Exception {
        int workers = 4;
        CyclicBarrier barrier = new CyclicBarrier(workers);
        var executor = Executors.newFixedThreadPool(workers, runnable -> {
            Thread thread = new Thread(runnable, "brain-ffm-boundary");
            thread.setDaemon(true);
            return thread;
        });
        var completed = new ExecutorCompletionService<Void>(executor);
        var futures = new ArrayList<Future<Void>>();
        try {
            for (int worker = 0; worker < workers; ++worker) {
                int id = worker;
                futures.add(completed.submit(() -> {
                    try {
                        exerciseWorker(id, barrier);
                        return null;
                    } catch (Exception | Error failure) {
                        barrier.reset();
                        throw failure;
                    } finally {
                        CALL_COUNTS.remove();
                    }
                }));
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            for (int worker = 0; worker < workers; ++worker) {
                Future<Void> result = completed.poll(Math.max(1L, deadline - System.nanoTime()),
                        TimeUnit.NANOSECONDS);
                assertNotNull(result, "FFM boundary workers did not finish before the shared deadline");
                result.get();
            }
        } finally {
            for (Future<Void> future : futures) future.cancel(true);
            barrier.reset();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "FFM boundary workers did not stop");
        }
    }

    private static void exerciseWorker(int worker, CyclicBarrier barrier) throws Exception {
        List<Fixture> fixtures = List.of(
                csrFixture(8192, worker), csrFixture(8193, worker),
                packedFixture(8192, worker), packedFixture(8193, worker),
                zeroWordFixture(8192, false, worker), zeroWordFixture(8193, false, worker),
                zeroWordFixture(8192, true, worker), zeroWordFixture(8193, true, worker));
        for (int turn = 0; turn < 8; ++turn) {
            for (Fixture fixture : fixtures) {
                refreshPlanes(fixture.csr(), worker * 17 + turn);
                long[] expected = expectedBitmap(fixture);
                long[] output = dirtyOutput(expected.length);
                barrier.await(5, TimeUnit.SECONDS);
                invoke(fixture, output);
                barrier.await(5, TimeUnit.SECONDS);
                assertArrayEquals(expected, output, fixture.label() + " worker=" + worker + " turn=" + turn);
            }
        }
    }

    private static void checkRepeated(Fixture fixture) {
        long[] output = dirtyOutput(NativeBrainEligibility.wordsForBehaviors(fixture.csr().behaviorCount()) + 1);
        for (int refresh = 0; refresh < 3; ++refresh) {
            refreshPlanes(fixture.csr(), refresh);
            long[] expected = expectedBitmap(fixture);
            Arrays.fill(output, -1L);
            output[output.length - 1] = OUTPUT_TAIL;
            invoke(fixture, output);
            assertArrayEquals(expected, output, fixture.label() + " refresh=" + refresh);
        }
    }

    private static void invoke(Fixture fixture, long[] output) {
        int[] before = CALL_COUNTS.get().clone();
        // Direct calls cannot silently fall back to JNI or Java.
        if (fixture.packedCall()) {
            foreign.evaluatePacked(fixture.packed(), output);
        } else {
            foreign.evaluateCsr(fixture.csr(), output);
        }
        int expectedHandle = (fixture.packedCall() ? 1 : 0)
                + (fixture.work() <= CRITICAL_WORK_LIMIT ? 2 : 0);
        int[] after = CALL_COUNTS.get();
        for (int index = 0; index < HANDLE_NAMES.size(); ++index) {
            assertEquals(before[index] + (index == expectedHandle ? 1 : 0), after[index],
                    fixture.label() + " must call only " + HANDLE_NAMES.get(expectedHandle)
                            + "; observed " + HANDLE_NAMES.get(index));
        }
    }

    private static void recordCall(int index) {
        CALL_COUNTS.get()[index]++;
    }

    private static Fixture csrFixture(int work, int seed) {
        // 4032 behaviors + 4097/4098 requirements + 63 output words.
        return fixture(4032, 65, work - 4032 - 63, false, work, seed);
    }

    private static Fixture packedFixture(int work, int seed) {
        // Nonzero-word packed work advances by more than one per added behavior.
        // 1022 * (1 + 7) + 16 = 8192; 818 * (1 + 9) + 13 = 8193.
        int behaviors = work == CRITICAL_WORK_LIMIT ? 1022 : 818;
        int words = work == CRITICAL_WORK_LIMIT ? 7 : 9;
        return fixture(behaviors, words * Long.SIZE, behaviors, true, work, seed);
    }

    private static Fixture zeroWordFixture(int work, boolean packed, int seed) {
        // 8065/8066 behaviors + 127 output words, without any requirements.
        return fixture(work - 127, 0, 0, packed, work, seed);
    }

    private static Fixture fixture(int behaviors, int memoryTypes, int requirements,
                                   boolean packedCall, long expectedWork, int seed) {
        int entityCount = 4;
        int words = (memoryTypes + 63) >>> 6;
        int[] entities = new int[behaviors];
        int[] offsets = new int[behaviors + 1];
        int[] ids = new int[requirements];
        byte[] statuses = new byte[requirements];
        for (int behavior = 0; behavior < behaviors; ++behavior) {
            entities[behavior] = (behavior + seed) & 3;
            int begin = (int) ((long) behavior * requirements / behaviors);
            int end = (int) ((long) (behavior + 1) * requirements / behaviors);
            offsets[behavior] = begin;
            for (int requirement = begin; requirement < end; ++requirement) {
                ids[requirement] = (behavior * 31 + requirement * 17 + seed) % memoryTypes;
                statuses[requirement] = (byte) ((behavior + requirement + seed) % 3);
            }
        }
        offsets[behaviors] = requirements;
        var csr = new NativeBrainEligibility.Batch(entityCount, memoryTypes,
                new long[entityCount * words], new long[entityCount * words], entities, offsets, ids, statuses);
        refreshPlanes(csr, seed);
        var packed = NativeBrainEligibility.pack(csr);
        long outputWords = NativeBrainEligibility.wordsForBehaviors(behaviors);
        long actualWork = packedCall ? behaviors * (1L + words) + outputWords
                : (long) behaviors + requirements + outputWords;
        assertEquals(expectedWork, actualWork, "The fixture must hit the exact production work boundary");
        return new Fixture(csr, packed, packedCall, actualWork);
    }

    private static void refreshPlanes(NativeBrainEligibility.Batch batch, int seed) {
        for (int entity = 0; entity < batch.entityCount(); ++entity) {
            for (int word = 0; word < batch.memoryWordCount(); ++word) {
                int index = entity * batch.memoryWordCount() + word;
                long pattern = Long.rotateLeft(0x6a09e667f3bcc909L, word * 7 + seed * 11);
                batch.registeredMemoryBits()[index] = entity == 2 ? 0L : -1L;
                batch.presentMemoryBits()[index] = switch (entity) {
                    case 0 -> pattern;
                    case 1 -> ~pattern;
                    case 2 -> -1L;
                    default -> 0L;
                };
            }
        }
    }

    private static long[] expectedBitmap(Fixture fixture) {
        boolean[] expectedFlags = NativeBrainEligibility.javaEvaluate(fixture.csr());
        assertArrayEquals(expectedFlags, NativeBrainEligibility.javaEvaluatePacked(fixture.packed()),
                fixture.label() + " Java CSR/packed references");
        long[] expected = new long[NativeBrainEligibility.wordsForBehaviors(expectedFlags.length) + 1];
        for (int behavior = 0; behavior < expectedFlags.length; ++behavior) {
            if (expectedFlags[behavior]) expected[behavior >>> 6] |= 1L << (behavior & 63);
        }
        expected[expected.length - 1] = OUTPUT_TAIL;
        return expected;
    }

    private static long[] dirtyOutput(int length) {
        long[] output = new long[length];
        Arrays.fill(output, -1L);
        output[length - 1] = OUTPUT_TAIL;
        return output;
    }

    private record Fixture(NativeBrainEligibility.Batch csr, NativeBrainEligibility.PackedBatch packed,
                           boolean packedCall, long work) {
        String label() {
            return (this.packedCall ? "packed" : "CSR") + " work=" + this.work
                    + " words=" + this.csr.memoryWordCount();
        }
    }
}

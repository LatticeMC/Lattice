package com.latticemc.lattice.nativelib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.invoke.MethodHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIf;

@EnabledIf("java25OrLater")
class SpawnFilterFfmParityTestSuite {
    private static final long SENTINEL = 0x5a5a5a5a5a5a5a5aL;
    private static NativeSpawnFilter.ForeignFilter ffm;

    static boolean java25OrLater() {
        return Runtime.version().feature() >= 25;
    }

    @BeforeAll
    static void requireRealFfmAndJni() {
        assertTrue(LatticeNative.isEntityFfmAllowed(), "FFM/native access must be enabled");
        LatticeNative.ensureLoaded();
        assertTrue(LatticeNative.isLoaded(), LatticeNative::failureReason);
        ffm = NativeSpawnFilter.foreignFilter();
        assertNotNull(ffm, "Missing real lattice_spawn_filter_v1 downcall");
        assertTrue(ffm.isAvailable());
    }

    @Test
    void bitmapBoundariesOverwriteOnlyActiveWords() {
        for (int count : new int[] {0, 1, 63, 64, 65, 127, 128, 129}) {
            Fixture input = new Fixture(count);
            check(input, count, true);
            input.playerCount = 0;
            check(input, 0, true);
        }
        Fixture empty = new Fixture(0);
        empty.xyz = null;
        empty.players = null;
        empty.playerCount = 0;
        check(empty, 0, true);
    }

    @Test
    void mixedClearanceHasAnIndependentExpectedBitmap() {
        Fixture input = new Fixture(4);
        input.entities = new double[] {1.75, -0.25, -0.25, 2.25, 1.25, 0.25};
        input.entityCount = 1;
        for (Backend backend : Backend.values()) {
            long[] output = {SENTINEL, SENTINEL, SENTINEL};
            assertEquals(3, input.call(backend, output), backend + " count");
            assertArrayEquals(new long[] {0xbL, SENTINEL, SENTINEL}, output, backend + " bitmap");
        }
    }

    @Test
    void nullSectionsAndSectionBoundsKeepNativePaletteSemantics() {
        Fixture input = new Fixture(3);
        input.xyz = new double[] {-1, -16, -1, 0, 0, 0, 0, 16, 0};
        input.sectionCount = 2;
        input.baseY = -16;
        input.bits = new int[] {4, 0};
        input.masks = new long[] {1, 0, 0, 0, 0, 0, 0, 0};
        input.storages = null;
        check(input, 1, false);
        input.storages = new long[][] {null, null, new long[] {-1}};
        check(input, 1, false);
        input.masks[4] = 1;
        check(input, 2, false);
        // Java fallback deliberately omits palette/section bounds; do not "fix" it.
        assertEquals(3, input.call(Backend.JAVA, new long[1]));
    }

    @Test
    void packedPalettesUseOffsetsBitWidthsAndNegativeLocalCoordinates() {
        for (int bits : new int[] {1, 4, 5, 8, 9, 32}) {
            Fixture input = new Fixture(4);
            input.xyz = new double[] {-1, -16, -1, 0, 0, 0, 1, 0, 0, 0, 16, 0};
            input.sectionCount = 3;
            input.baseY = -16;
            input.bits = new int[] {bits, bits, bits};
            long[] first = storage(bits);
            long[] second = storage(bits);
            put(first, bits, 255, 1);
            put(second, bits, 0, 1);
            put(second, bits, 1, bits >= 9 ? 256 : 0);
            input.storages = new long[][] {first, second, null};
            input.masks = new long[] {2, 0, 0, 0, 2, 0, 0, 0, 1, 0, 0, 0};
            check(input, 3, false);
            // A short storage is legal: gather_get returns palette zero out of range.
            input.storages[0] = new long[0];
            input.masks[0] = 1;
            check(input, 3, false);
        }
    }

    @Test
    void paletteMasksCrossWordBoundariesAndRejectIndex256() {
        int[] indexes = {0, 63, 64, 65, 127, 128, 191, 192, 255, 256};
        Fixture input = new Fixture(indexes.length);
        input.sectionCount = 1;
        input.bits = new int[] {9};
        input.storages = new long[][] {storage(9)};
        input.masks = new long[] {-1, -1, -1, -1};
        for (int i = 0; i < indexes.length; ++i) {
            input.xyz[3 * i] = i;
            put(input.storages[0], 9, i, indexes[i]);
        }
        check(input, 9, false);
        long[] result = new long[1];
        assertEquals(9, input.call(Backend.FFM, result));
        assertEquals(0x1ffL, result[0]);
        input.bits[0] = 0;
        check(input, indexes.length, true);
    }

    @Test
    void dimensionsTouchingFacesAndDistanceEdgesMatchJni() {
        Fixture input = new Fixture(1);
        input.xyz = new double[] {0, 0, 0};
        input.players = new double[] {1, 0, 0};
        input.distanceSq = 1;
        input.entities = new double[] {0.5, 0, -1, 2, 2, 1};
        input.entityCount = 1;
        check(input, 0, true);
        input.dims = new double[] {0.25, 0.5};
        check(input, 1, true);
        input.distanceSq = Math.nextDown(1.0);
        check(input, 0, true);
        input.distanceSq = Double.NaN;
        check(input, 0, true);
        input.distanceSq = Double.POSITIVE_INFINITY;
        check(input, 1, true);
    }

    @Test
    void reusableBufferOverflowAndChangingInputsDoNotLeakState() {
        // One player, no sections/dimensions: 24*N + 8*ceil(N/64) + 28 bytes.
        // 168 candidates use 4084 bytes; 169 require 4108 bytes.
        for (int count : new int[] {168, 169, 1, 169, 168}) {
            Fixture input = new Fixture(count);
            check(input, count, true);
            input.sectionCount = 1;
            input.bits = new int[] {4};
            input.storages = new long[][] {storage(4)};
            input.masks = new long[] {1, 0, 0, 0};
            for (int round = 0; round < 12; ++round) {
                input.masks[0] = (round & 1) == 0 ? 1 : 0;
                check(input, (round & 1) == 0 ? count : 0, false);
                input.storages[0] = (round & 2) == 0 ? null : storage(4);
            }
        }
    }

    @Test
    void inactiveCapacityAndInputsRemainUntouched() {
        Fixture input = new Fixture(1);
        input.xyz = new double[] {0, 0, 0, 1000, 0, 0};
        input.dims = new double[] {0.25, 0.5, 10, 10};
        input.entities = new double[] {100, 100, 100, 101, 101, 101, -1, -1, -1, 1, 1, 1};
        input.entityCount = 1;
        input.players = new double[] {0, 0, 0, 1000, 0, 0};
        input.sectionCount = 1;
        input.bits = new int[] {4, 32};
        input.storages = new long[][] {null, new long[] {-1}};
        input.masks = new long[] {1, 0, 0, 0, -1, -1, -1, -1};
        double[] xyz = input.xyz.clone();
        double[] dims = input.dims.clone();
        double[] entities = input.entities.clone();
        double[] players = input.players.clone();
        int[] bits = input.bits.clone();
        long[] masks = input.masks.clone();
        check(input, 1, true);
        assertArrayEquals(xyz, input.xyz);
        assertArrayEquals(dims, input.dims);
        assertArrayEquals(entities, input.entities);
        assertArrayEquals(players, input.players);
        assertArrayEquals(bits, input.bits);
        assertArrayEquals(masks, input.masks);
        assertArrayEquals(new long[] {-1}, input.storages[1]);
    }

    @Test
    void invalidCapacitiesFailBeforeWritingOutput() {
        Fixture input = new Fixture(65);
        long[] output = {SENTINEL};
        assertThrows(IllegalArgumentException.class, () -> input.call(Backend.FFM, output));
        assertArrayEquals(new long[] {SENTINEL}, output);
        input.count = 1;
        input.xyz = new double[2];
        assertThrows(IllegalArgumentException.class, () -> input.call(Backend.FFM, output));
        input.xyz = new double[3];
        input.dims = new double[1];
        assertThrows(IllegalArgumentException.class, () -> input.call(Backend.FFM, output));
        input.dims = null;
        input.sectionCount = 1;
        assertThrows(IllegalArgumentException.class, () -> input.call(Backend.FFM, output));
        input.bits = new int[] {0};
        input.masks = new long[3];
        assertThrows(IllegalArgumentException.class, () -> input.call(Backend.FFM, output));
        input.masks = new long[4];
        input.storages = new long[0][];
        assertThrows(IllegalArgumentException.class, () -> input.call(Backend.FFM, output));
        assertArrayEquals(new long[] {SENTINEL}, output);
    }

    @Test
    void rawAbiRejectsShortCapacitiesAndInvalidOffsetsWithoutWritingOutputs() throws Throwable {
        var field = ffm.getClass().getDeclaredField("FILTER");
        field.setAccessible(true);
        MethodHandle downcall = (MethodHandle) field.get(null);
        assertNotNull(downcall, "Missing real spawn filter downcall");
        Class<?> arenaType = Class.forName("java.lang.foreign.Arena");
        Object nullSegment = Class.forName("java.lang.foreign.MemorySegment").getField("NULL").get(null);
        try (AutoCloseable arena = (AutoCloseable) arenaType.getMethod("ofConfined").invoke(null)) {
            Object candidates = nativeSegment(arena, 24);
            Object words = nativeSegment(arena, 16);
            Object offsets = nativeSegment(arena, 32);
            Object bits = nativeSegment(arena, 12);
            Object masks = nativeSegment(arena, 96);
            Object players = nativeSegment(arena, 24);
            Object output = nativeSegment(arena, 24);
            Object scratch = nativeSegment(arena, 48);
            Object accepted = nativeSegment(arena, 4);
            ByteBuffer offsetBytes = nativeBytes(offsets);
            ByteBuffer outputBytes = nativeBytes(output);
            ByteBuffer acceptedBytes = nativeBytes(accepted);
            long[] validOffsets = {0, 1, 1, 2};
            for (int i = 0; i < validOffsets.length; ++i) offsetBytes.putLong(i * 8, validOffsets[i]);
            ByteBuffer maskBytes = nativeBytes(masks);
            for (int section = 0; section < 3; ++section) maskBytes.putLong(section * 32, 1);
            Object[] arguments = {
                    candidates, 3L, 1, nullSegment, 0L,
                    words, 2L, offsets, 4L, bits, 3L, masks, 12L,
                    3, 0, nullSegment, 0L, 0, players, 3L, 1, 1.0,
                    output, 3L, scratch, 48L, accepted
            };
            for (int i = 0; i < 3; ++i) outputBytes.putLong(i * 8, SENTINEL);
            assertEquals(0, (int) downcall.invokeWithArguments(arguments), "valid ABI control");
            assertEquals(1, acceptedBytes.getInt(0));
            assertEquals(1L, outputBytes.getLong(0));
            assertEquals(SENTINEL, outputBytes.getLong(8));
            assertEquals(SENTINEL, outputBytes.getLong(16));

            // Indices refer to the existing downcall's length/capacity arguments.
            int[] capacityArguments = {1, 8, 10, 12, 23, 25};
            long[] shortCapacities = {2, 3, 2, 11, 0, 47};
            for (int i = 0; i < capacityArguments.length; ++i) {
                Object[] invalid = arguments.clone();
                invalid[capacityArguments[i]] = shortCapacities[i];
                assertAbiFailureLeavesOutputs(downcall, invalid, -2, outputBytes, acceptedBytes,
                        "short capacity argument " + capacityArguments[i]);
            }
            for (long[] invalidOffsets : new long[][] {
                    {1, 1, 1, 2}, // Nonzero first offset.
                    {0, 1, 1, 1}, // End does not equal storage_word_count.
                    {0, 2, 1, 2}, // Descending interior range.
                    {0, 3, 3, 2}  // Range exceeds storage_word_count.
            }) {
                for (int i = 0; i < invalidOffsets.length; ++i) offsetBytes.putLong(i * 8, invalidOffsets[i]);
                assertAbiFailureLeavesOutputs(downcall, arguments, -1, outputBytes, acceptedBytes,
                        "offsets=" + Arrays.toString(invalidOffsets));
            }
        }
    }

    @Test
    @Timeout(20)
    void buffersAreIsolatedBetweenThreads() throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> isolated(barrier, 0));
            var second = executor.submit(() -> isolated(barrier, 1));
            first.get(15, TimeUnit.SECONDS);
            second.get(15, TimeUnit.SECONDS);
        }
    }

    private static void isolated(CyclicBarrier barrier, int worker) {
        // Both workers stay below the 4096-byte TLS capacity on every round.
        Fixture input = new Fixture(65);
        input.distanceSq = 0;
        for (int round = 0; round < 40; ++round) {
            boolean acceptEven = ((round + worker) & 1) == 0;
            double origin = worker * 100 + round;
            input.players[0] = origin;
            for (int i = 0; i < input.count; ++i) {
                input.xyz[i * 3] = origin + (((i & 1) == 0) == acceptEven ? 0 : 10);
            }
            try {
                barrier.await(5, TimeUnit.SECONDS);
            } catch (Exception error) {
                throw new AssertionError(error);
            }
            int expected = acceptEven ? 33 : 32;
            long[] output = {SENTINEL, SENTINEL, SENTINEL, SENTINEL};
            assertEquals(expected, input.call(Backend.FFM, output), "worker=" + worker + " round=" + round);
            assertArrayEquals(new long[] {
                    acceptEven ? 0x5555555555555555L : 0xaaaaaaaaaaaaaaaaL,
                    acceptEven ? 1L : 0L, SENTINEL, SENTINEL
            }, output, "worker=" + worker + " round=" + round);
            check(input, expected, true);
        }
    }

    private static Object nativeSegment(Object arena, long bytes) throws ReflectiveOperationException {
        return Class.forName("java.lang.foreign.SegmentAllocator")
                .getMethod("allocate", long.class, long.class).invoke(arena, bytes, 8L);
    }

    private static ByteBuffer nativeBytes(Object segment) throws ReflectiveOperationException {
        return ((ByteBuffer) Class.forName("java.lang.foreign.MemorySegment")
                .getMethod("asByteBuffer").invoke(segment)).order(ByteOrder.nativeOrder());
    }

    private static void assertAbiFailureLeavesOutputs(MethodHandle downcall, Object[] arguments, int status,
                                                      ByteBuffer output, ByteBuffer accepted, String context)
            throws Throwable {
        for (int i = 0; i < 3; ++i) output.putLong(i * 8, SENTINEL);
        accepted.putInt(0, 0x13579bdf);
        assertEquals(status, (int) downcall.invokeWithArguments(arguments), context);
        for (int i = 0; i < 3; ++i) assertEquals(SENTINEL, output.getLong(i * 8), context + " bitmap word " + i);
        assertEquals(0x13579bdf, accepted.getInt(0), context + " accepted count");
    }

    private static void check(Fixture input, int expected, boolean compareJava) {
        int words = (input.count + 63) >>> 6;
        long[] jni = new long[words + 2];
        long[] foreign = new long[words + 2];
        long[] selected = new long[words + 2];
        Arrays.fill(jni, SENTINEL);
        Arrays.fill(foreign, SENTINEL);
        Arrays.fill(selected, SENTINEL);
        assertEquals(expected, input.call(Backend.JNI, jni), "JNI count");
        assertEquals(expected, input.call(Backend.FFM, foreign), "FFM count");
        assertEquals(expected, input.call(Backend.SELECTED, selected), "selected count");
        assertArrayEquals(jni, foreign);
        assertArrayEquals(jni, selected);
        assertEquals(SENTINEL, foreign[words]);
        assertEquals(SENTINEL, foreign[words + 1]);
        if (words > 0 && (input.count & 63) != 0) {
            assertEquals(0L, foreign[words - 1] >>> (input.count & 63), "unused high bits");
        }
        if (compareJava) {
            long[] java = new long[words + 2];
            Arrays.fill(java, SENTINEL);
            assertEquals(expected, input.call(Backend.JAVA, java), "Java count");
            assertArrayEquals(java, foreign);
        }
    }

    private static long[] storage(int bits) {
        int perWord = 64 / bits;
        return new long[(4096 + perWord - 1) / perWord];
    }

    private static void put(long[] words, int bits, int index, int value) {
        int perWord = 64 / bits;
        words[index / perWord] |= (long) value << ((index % perWord) * bits);
    }

    private enum Backend { JAVA, JNI, FFM, SELECTED }

    /** Separate-process probe: pass exactly true/false for the expected real FFM capability. */
    public static final class BackendProbe {
        private BackendProbe() {}

        public static void main(String[] args) {
            if (args.length != 1 || (!args[0].equals("true") && !args[0].equals("false"))) {
                throw new IllegalArgumentException("Expected one argument: true|false (expected FFM capability)");
            }
            boolean expectedFfm = Boolean.parseBoolean(args[0]);
            LatticeNative.ensureLoaded();
            if (!LatticeNative.isLoaded()) {
                throw new AssertionError("Probe requires real JNI library: " + LatticeNative.failureReason());
            }
            ffm = NativeSpawnFilter.foreignFilter();
            boolean actualFfm = ffm != null && ffm.isAvailable();
            if (actualFfm != expectedFfm) {
                throw new AssertionError("Expected FFM=" + expectedFfm + ", actual=" + actualFfm);
            }
            Fixture input = new Fixture(65);
            input.sectionCount = 1;
            input.bits = new int[] {4};
            input.storages = new long[][] {null};
            input.masks = new long[4];
            long[] jni = new long[4];
            long[] selected = new long[4];
            for (int mask = 1; mask >= 0; --mask) {
                input.masks[0] = mask;
                Arrays.fill(jni, SENTINEL);
                Arrays.fill(selected, SENTINEL);
                int expected = mask == 0 ? 0 : 65;
                int jniCount = input.call(Backend.JNI, jni);
                int selectedCount = input.call(Backend.SELECTED, selected);
                // The zero-mask case also proves this did not silently use the Java fallback.
                if (jniCount != expected || selectedCount != expected || !Arrays.equals(jni, selected)
                        || selected[2] != SENTINEL || selected[3] != SENTINEL) {
                    throw new AssertionError("Spawn filter selector/JNI mismatch with FFM=" + actualFfm);
                }
            }
            System.out.println("Spawn filter backend probe passed: loaded=true ffm=" + actualFfm);
        }
    }

    private static final class Fixture {
        int count;
        double[] xyz;
        double[] dims;
        long[][] storages;
        int[] bits;
        long[] masks;
        int sectionCount;
        int baseY;
        double[] entities;
        int entityCount;
        double[] players = {0, 0, 0};
        int playerCount = 1;
        double distanceSq = 1_000_000;

        Fixture(int count) {
            this.count = count;
            this.xyz = new double[count * 3];
            for (int i = 0; i < count; ++i) this.xyz[i * 3] = i & 15;
        }

        int call(Backend backend, long[] output) {
            return switch (backend) {
                case JAVA -> NativeSpawnFilter.javaFilter(xyz, count, dims, storages, bits, masks,
                        sectionCount, baseY, entities, entityCount, players, playerCount, distanceSq, output);
                case JNI -> NativeSpawnFilter.nativeFilterCandidates(xyz, count, dims, storages, bits, masks,
                        sectionCount, baseY, entities, entityCount, players, playerCount, distanceSq, output);
                case FFM -> ffm.filter(xyz, count, dims, storages, bits, masks,
                        sectionCount, baseY, entities, entityCount, players, playerCount, distanceSq, output);
                case SELECTED -> NativeSpawnFilter.filterCandidates(xyz, count, dims, storages, bits, masks,
                        sectionCount, baseY, entities, entityCount, players, playerCount, distanceSq, output);
            };
        }
    }
}

package ca.spottedleaf.moonrise.patches.starlight.light;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.Random;
import org.junit.jupiter.api.Test;

class SWMRNibbleArraySaveStateTestSuite {
    @Test
    void saveStateMatchesVisibleNibbleOracleAcrossTransitions() {
        SWMRNibbleArray array = new SWMRNibbleArray();
        assertSaveStateMatchesVisibleOracle(array);

        array.set(0, 7);
        publish(array);
        assertSaveStateMatchesVisibleOracle(array);

        array.set(0, 7);
        publish(array);
        assertSaveStateMatchesVisibleOracle(array);

        array.set(0, 0);
        publish(array);
        assertSaveStateMatchesVisibleOracle(array);

        array.setFull();
        publish(array);
        assertSaveStateMatchesVisibleOracle(array);

        array.setHidden();
        publish(array);
        assertSaveStateMatchesVisibleOracle(array);

        array.setZero();
        publish(array);
        assertSaveStateMatchesVisibleOracle(array);

        array.setUninitialised();
        publish(array);
        assertSaveStateMatchesVisibleOracle(array);

        array.set(31, 5);
        publish(array);
        assertSaveStateMatchesVisibleOracle(array);

        array.setNull();
        publish(array);
        assertSaveStateMatchesVisibleOracle(array);
    }

    @Test
    void saveStateMatchesVisibleNibbleOracleForExtrusionAndRandomWrites() {
        SWMRNibbleArray source = new SWMRNibbleArray();
        source.set(0, 2);
        source.set(15 | (15 << 4), 13);

        SWMRNibbleArray target = new SWMRNibbleArray();
        target.extrudeLower(source);
        publish(target);
        assertSaveStateMatchesVisibleOracle(target);

        target.setZero();
        publish(target);
        assertSaveStateMatchesVisibleOracle(target);

        Random random = new Random(0x5A17E);
        for (int step = 0; step < 400; ++step) {
            switch (random.nextInt(6)) {
                case 0 -> target.set(random.nextInt(4096), random.nextInt(16));
                case 1 -> target.setFull();
                case 2 -> target.setZero();
                case 3 -> target.setUninitialised();
                case 4 -> target.setNull();
                case 5 -> target.extrudeLower(source);
                default -> throw new AssertionError();
            }
            publish(target);
            assertSaveStateMatchesVisibleOracle(target);
        }
    }

    @Test
    void saveStateReturnsClonedVisibleData() {
        SWMRNibbleArray array = new SWMRNibbleArray();
        array.set(12, 9);
        publish(array);

        SWMRNibbleArray.SaveState saveState = array.getSaveState();
        assertTrue(saveState != null && saveState.data != null);
        byte original = saveState.data[6];
        saveState.data[6] ^= (byte)0xFF;

        SWMRNibbleArray.SaveState nextSaveState = array.getSaveState();
        assertTrue(nextSaveState != null && nextSaveState.data != null);
        assertEquals(original, nextSaveState.data[6]);
        assertSaveStateMatchesVisibleOracle(array);
    }

    @Test
    void workingBytesPoolRetainsAtMostEightArraysPerThread() throws ReflectiveOperationException {
        ArrayDeque<byte[]> pool = workingBytesPool();
        pool.clear();
        try {
            SWMRNibbleArray[] arrays = new SWMRNibbleArray[9];
            for (int index = 0; index < arrays.length; ++index) {
                arrays[index] = new SWMRNibbleArray();
                arrays[index].set(index, index);
            }
            for (SWMRNibbleArray array : arrays) {
                array.setUninitialised();
            }

            assertEquals(8, pool.size());
        } finally {
            pool.clear();
        }
    }

    private static void publish(SWMRNibbleArray array) {
        array.updateVisible();
    }

    @SuppressWarnings("unchecked")
    private static ArrayDeque<byte[]> workingBytesPool() throws ReflectiveOperationException {
        Field field = SWMRNibbleArray.class.getDeclaredField("WORKING_BYTES_POOL");
        field.setAccessible(true);
        return ((ThreadLocal<ArrayDeque<byte[]>>)field.get(null)).get();
    }

    private static void assertSaveStateMatchesVisibleOracle(SWMRNibbleArray array) {
        ExpectedSaveState expected = expectedSaveState(array);
        SWMRNibbleArray.SaveState actual = array.getSaveState();

        if (expected == null) {
            assertNull(actual);
            return;
        }

        assertTrue(actual != null);
        assertEquals(expected.state(), actual.state);
        assertArrayEquals(expected.data(), actual.data);
    }

    private static ExpectedSaveState expectedSaveState(SWMRNibbleArray array) {
        if (array.isNullNibbleVisible()) {
            return null;
        }
        if (array.isUninitialisedVisible()) {
            return new ExpectedSaveState(null, 1);
        }

        byte[] visibleData = new byte[SWMRNibbleArray.ARRAY_SIZE];
        boolean allZero = true;
        for (int index = 0; index < 4096; ++index) {
            int value = array.getVisible(index);
            visibleData[index >>> 1] |= (byte)(value << ((index & 1) << 2));
            allZero &= value == 0;
        }

        if (allZero) {
            return array.isInitialisedVisible() ? new ExpectedSaveState(null, 1) : null;
        }

        return new ExpectedSaveState(visibleData, array.isInitialisedVisible() ? 2 : 3);
    }

    private record ExpectedSaveState(byte[] data, int state) {
    }
}

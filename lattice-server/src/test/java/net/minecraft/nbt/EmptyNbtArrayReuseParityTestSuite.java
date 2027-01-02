package net.minecraft.nbt;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import org.junit.jupiter.api.Test;

class EmptyNbtArrayReuseParityTestSuite {

    @Test
    void clearReusesByteArrayWithoutChangingCopyOrSerializedBytes() throws IOException {
        ByteArrayTag first = new ByteArrayTag(new byte[]{1, 2});
        ByteArrayTag second = new ByteArrayTag(new byte[]{3});

        first.clear();
        second.clear();

        assertSame(first.getAsByteArray(), second.getAsByteArray());
        assertEquals(0, first.size());
        assertArrayEquals(new byte[]{0, 0, 0, 0}, write(first));

        ByteArrayTag copy = (ByteArrayTag) first.copy();
        assertArrayEquals(first.getAsByteArray(), copy.getAsByteArray());
        assertNotSame(first.getAsByteArray(), copy.getAsByteArray());
    }

    @Test
    void clearReusesIntArrayWithoutChangingCopyOrSerializedBytes() throws IOException {
        IntArrayTag first = new IntArrayTag(new int[]{1, 2});
        IntArrayTag second = new IntArrayTag(new int[]{3});

        first.clear();
        second.clear();

        assertSame(first.getAsIntArray(), second.getAsIntArray());
        assertEquals(0, first.size());
        assertArrayEquals(new byte[]{0, 0, 0, 0}, write(first));

        IntArrayTag copy = first.copy();
        assertArrayEquals(first.getAsIntArray(), copy.getAsIntArray());
        assertNotSame(first.getAsIntArray(), copy.getAsIntArray());
    }

    @Test
    void clearReusesLongArrayWithoutChangingCopyOrSerializedBytes() throws IOException {
        LongArrayTag first = new LongArrayTag(new long[]{1L, 2L});
        LongArrayTag second = new LongArrayTag(new long[]{3L});

        first.clear();
        second.clear();

        assertSame(first.getAsLongArray(), second.getAsLongArray());
        assertEquals(0, first.size());
        assertArrayEquals(new byte[]{0, 0, 0, 0}, write(first));

        LongArrayTag copy = first.copy();
        assertArrayEquals(first.getAsLongArray(), copy.getAsLongArray());
        assertNotSame(first.getAsLongArray(), copy.getAsLongArray());
    }

    @Test
    void mutatingOneClearedTagDoesNotAffectAnotherClearedTag() {
        ByteArrayTag firstBytes = new ByteArrayTag(new byte[]{1});
        ByteArrayTag secondBytes = new ByteArrayTag(new byte[]{2});
        firstBytes.clear();
        secondBytes.clear();
        assertSame(firstBytes.getAsByteArray(), secondBytes.getAsByteArray());

        firstBytes.addTag(0, ByteTag.valueOf((byte)9));

        assertEquals(1, firstBytes.size());
        assertEquals(0, secondBytes.size());
        assertArrayEquals(new byte[0], secondBytes.getAsByteArray());

        IntArrayTag firstInts = new IntArrayTag(new int[]{1});
        IntArrayTag secondInts = new IntArrayTag(new int[]{2});
        firstInts.clear();
        secondInts.clear();
        firstInts.addTag(0, IntTag.valueOf(9));
        assertEquals(1, firstInts.size());
        assertEquals(0, secondInts.size());

        LongArrayTag firstLongs = new LongArrayTag(new long[]{1L});
        LongArrayTag secondLongs = new LongArrayTag(new long[]{2L});
        firstLongs.clear();
        secondLongs.clear();
        firstLongs.addTag(0, LongTag.valueOf(9L));
        assertEquals(1, firstLongs.size());
        assertEquals(0, secondLongs.size());
    }

    private static byte[] write(Tag tag) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            tag.write(output);
        }
        return bytes.toByteArray();
    }
}

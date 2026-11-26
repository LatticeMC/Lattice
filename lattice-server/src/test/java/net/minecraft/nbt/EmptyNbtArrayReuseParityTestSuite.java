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

    private static byte[] write(Tag tag) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            tag.write(output);
        }
        return bytes.toByteArray();
    }
}

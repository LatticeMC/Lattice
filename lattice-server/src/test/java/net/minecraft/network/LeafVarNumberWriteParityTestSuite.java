package net.minecraft.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import java.nio.ByteOrder;
import java.util.Random;
import org.junit.jupiter.api.Test;

class LeafVarNumberWriteParityTestSuite {
    @Test
    void varIntMatchesReferenceAcrossBackendsOrdersAndBoundaries() {
        int[] boundaries = {0, 1, 127, 128, 16_383, 16_384, 2_097_151, 2_097_152, 268_435_455, 268_435_456, Integer.MAX_VALUE, -1, Integer.MIN_VALUE};
        for (int value : boundaries) {
            assertVarIntMatchesReference(value);
        }

        Random random = new Random(18_613_101L);
        for (int i = 0; i < 4_096; i++) {
            assertVarIntMatchesReference(random.nextInt());
        }
    }

    @Test
    void varLongMatchesReferenceAcrossBackendsOrdersAndBoundaries() {
        for (long value : new long[]{0L, 1L}) {
            assertVarLongMatchesReference(value);
        }
        for (int bits = 7; bits <= 56; bits += 7) {
            long boundary = 1L << bits;
            for (long value : new long[]{boundary - 1, boundary, boundary + 1}) {
                assertVarLongMatchesReference(value);
            }
        }
        for (long value : new long[]{Long.MAX_VALUE, Long.MIN_VALUE, Long.MIN_VALUE + 1, -1L}) {
            assertVarLongMatchesReference(value);
        }

        Random random = new Random(18_613_102L);
        for (int i = 0; i < 4_096; i++) {
            assertVarLongMatchesReference(random.nextLong());
        }
    }

    @Test
    void varNumberWritesPreserveCapacityFailureProgress() {
        for (int value : new int[]{128, 16_384, 2_097_152, 268_435_456, -1}) {
            for (int capacity = 0; capacity < VarInt.getByteSize(value); capacity++) {
                ByteBuf expected = Unpooled.buffer(capacity, capacity);
                ByteBuf actual = Unpooled.buffer(capacity, capacity);
                try {
                    assertThrows(IndexOutOfBoundsException.class, () -> writeReference(expected, value));
                    assertThrows(IndexOutOfBoundsException.class, () -> VarInt.write(actual, value));
                    assertBufferContentsEqual(expected, actual);
                    assertEquals(expected.writerIndex(), actual.writerIndex());
                } finally {
                    expected.release();
                    actual.release();
                }
            }
        }

        for (long value : new long[]{16_384L, 1L << 21, 1L << 28, 1L << 35, 1L << 42, 1L << 49, 1L << 56, Long.MAX_VALUE, -1L}) {
            for (int capacity = 0; capacity < VarLong.getByteSize(value); capacity++) {
                ByteBuf expected = Unpooled.buffer(capacity, capacity);
                ByteBuf actual = Unpooled.buffer(capacity, capacity);
                try {
                    assertThrows(IndexOutOfBoundsException.class, () -> writeReference(expected, value));
                    assertThrows(IndexOutOfBoundsException.class, () -> VarLong.write(actual, value));
                    assertBufferContentsEqual(expected, actual);
                    assertEquals(expected.writerIndex(), actual.writerIndex());
                } finally {
                    expected.release();
                    actual.release();
                }
            }
        }
    }

    private static void assertVarIntMatchesReference(int value) {
        for (boolean direct : new boolean[]{false, true}) {
            for (ByteOrder order : new ByteOrder[]{ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN}) {
                ByteBuf expected = buffer(direct, order);
                ByteBuf actual = buffer(direct, order);
                try {
                    writeReference(expected, value);
                    assertSame(actual, VarInt.write(actual, value));
                    assertBufferContentsEqual(expected, actual);
                    assertEquals(expected.readableBytes(), VarInt.getByteSize(value));
                    if (order == ByteOrder.BIG_ENDIAN) {
                        assertEquals(value, VarInt.read(actual));
                    }
                } finally {
                    expected.release();
                    actual.release();
                }
            }
        }
    }

    private static void assertVarLongMatchesReference(long value) {
        for (int backend = 0; backend < 3; backend++) {
            for (ByteOrder order : new ByteOrder[]{ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN}) {
                ByteBuf expected = buffer(backend, order);
                ByteBuf actual = buffer(backend, order);
                try {
                    writeReference(expected, value);
                    assertSame(actual, VarLong.write(actual, value));
                    assertBufferContentsEqual(expected, actual);
                    assertEquals(expected.readableBytes(), VarLong.getByteSize(value));
                    assertEquals(value, VarLong.read(actual));
                } finally {
                    expected.release();
                    actual.release();
                }
            }
        }
    }

    private static ByteBuf buffer(boolean direct, ByteOrder order) {
        return (direct ? Unpooled.directBuffer() : Unpooled.buffer()).order(order);
    }

    private static ByteBuf buffer(int backend, ByteOrder order) {
        ByteBuf buffer = switch (backend) {
            case 0 -> Unpooled.buffer();
            case 1 -> Unpooled.directBuffer();
            case 2 -> Unpooled.compositeBuffer().addComponents(true, Unpooled.buffer(4), Unpooled.buffer(16)).clear();
            default -> throw new IllegalArgumentException("Unknown backend: " + backend);
        };
        return buffer.order(order);
    }

    private static void writeReference(ByteBuf buffer, int value) {
        if ((value & (0xFFFFFFFF << 7)) == 0) {
            buffer.writeByte(value);
        } else if ((value & (0xFFFFFFFF << 14)) == 0) {
            int w = (value & 0x7F | 0x80) << 8 | (value >>> 7);
            buffer.writeShort(w);
        } else {
            VarInt.writeOld(buffer, value);
        }
    }

    private static void writeReference(ByteBuf buffer, long value) {
        if ((value & -128L) == 0L) {
            buffer.writeByte((int)value);
            return;
        }
        if ((value & -16384L) == 0L) {
            buffer.writeByte((int)(value & 127L) | 128);
            buffer.writeByte((int)(value >>> 7));
            return;
        }
        while ((value & -128L) != 0L) {
            buffer.writeByte((int)(value & 127L) | 128);
            value >>>= 7;
        }
        buffer.writeByte((int)value);
    }

    private static void assertBufferContentsEqual(ByteBuf expected, ByteBuf actual) {
        assertEquals(ByteBufUtil.hexDump(expected), ByteBufUtil.hexDump(actual));
    }
}

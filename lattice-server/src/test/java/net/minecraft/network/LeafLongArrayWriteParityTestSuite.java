package net.minecraft.network;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

class LeafLongArrayWriteParityTestSuite {
    private static final long[] VALUES = {0L, 1L, -1L, Long.MIN_VALUE, Long.MAX_VALUE, 0x0102_0304_0506_0708L};

    @Test
    void longArrayWritesMatchReferenceForHeapAndDirectBuffers() {
        for (boolean direct : new boolean[]{false, true}) {
            for (ByteOrder order : new ByteOrder[]{ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN}) {
                assertLongArrayMatchesReference(direct, order);
                assertFixedSizeLongArrayMatchesReference(direct, order);
            }
        }
    }

    @Test
    void longArrayWritesMatchReferenceForCompositeBuffers() {
        for (ByteOrder order : new ByteOrder[]{ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN}) {
            assertLongArrayMatchesReference(2, order);
            assertFixedSizeLongArrayMatchesReference(2, order);
        }
    }

    @Test
    void longArrayWritePreservesIncrementalCapacityFailure() {
        long[] values = Arrays.copyOf(VALUES, 3);
        for (int capacity = 0; capacity < VarInt.getByteSize(values.length) + values.length * Long.BYTES; capacity++) {
            ByteBuf expected = Unpooled.buffer(capacity, capacity);
            ByteBuf actualSource = Unpooled.buffer(capacity, capacity);
            try {
                FriendlyByteBuf actual = new FriendlyByteBuf(actualSource);
                assertThrows(IndexOutOfBoundsException.class, () -> writeLongArrayReference(expected, values));
                assertThrows(IndexOutOfBoundsException.class, () -> actual.writeLongArray(values));
                assertEquals(expected.writerIndex(), actualSource.writerIndex());
                assertEquals(ByteBufUtil.hexDump(expected), ByteBufUtil.hexDump(actualSource));
            } finally {
                expected.release();
                actualSource.release();
            }
        }
    }

    @Test
    void fixedSizeWriteUsesTemporaryBufferWhenSourceHasNoArrayOrNioView() {
        byte[] prefix = {0x45, 0x23, 0x11};
        for (ByteOrder order : new ByteOrder[]{ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN}) {
            ByteBuf backing = Unpooled.buffer().order(order);
            ByteBuf expected = Unpooled.buffer().order(order);
            try {
                backing.writeBytes(prefix);
                expected.writeBytes(prefix);
                ByteBuf source = mock(ByteBuf.class, delegatesTo(backing));
                doReturn(false).when(source).hasArray();
                doReturn(0).when(source).nioBufferCount();

                FriendlyByteBuf actual = new FriendlyByteBuf(source);
                writeFixedSizeLongArrayReference(expected, VALUES);
                assertSame(actual, actual.writeFixedSizeLongArray(VALUES));

                assertEquals(expected.writerIndex(), backing.writerIndex());
                assertArrayEquals(ByteBufUtil.getBytes(expected), ByteBufUtil.getBytes(backing));
                verify(source).ensureWritable(VALUES.length * Long.BYTES);
                verify(source).writeBytes(any(ByteBuffer.class));
                verify(source, never()).writeLong(anyLong());
            } finally {
                expected.release();
                backing.release();
            }
        }
    }

    private static void assertLongArrayMatchesReference(boolean direct, ByteOrder order) {
        assertLongArrayMatchesReference(direct ? 1 : 0, order);
    }

    private static void assertLongArrayMatchesReference(int backend, ByteOrder order) {
        ByteBuf expected = buffer(backend, order);
        ByteBuf actualSource = buffer(backend, order);
        try {
            FriendlyByteBuf actual = new FriendlyByteBuf(actualSource);
            writeLongArrayReference(expected, VALUES);
            assertSame(actual, actual.writeLongArray(VALUES));
            assertEquals(expected.writerIndex(), actualSource.writerIndex());
            assertEquals(ByteBufUtil.hexDump(expected), ByteBufUtil.hexDump(actualSource));
        } finally {
            expected.release();
            actualSource.release();
        }
    }

    private static void assertFixedSizeLongArrayMatchesReference(boolean direct, ByteOrder order) {
        assertFixedSizeLongArrayMatchesReference(direct ? 1 : 0, order);
    }

    private static void assertFixedSizeLongArrayMatchesReference(int backend, ByteOrder order) {
        ByteBuf expected = buffer(backend, order);
        ByteBuf actualSource = buffer(backend, order);
        try {
            FriendlyByteBuf actual = new FriendlyByteBuf(actualSource);
            writeFixedSizeLongArrayReference(expected, VALUES);
            assertSame(actual, actual.writeFixedSizeLongArray(VALUES));
            assertEquals(expected.writerIndex(), actualSource.writerIndex());
            assertEquals(ByteBufUtil.hexDump(expected), ByteBufUtil.hexDump(actualSource));
        } finally {
            expected.release();
            actualSource.release();
        }
    }

    private static ByteBuf buffer(int backend, ByteOrder order) {
        ByteBuf buffer = switch (backend) {
            case 0 -> Unpooled.buffer();
            case 1 -> Unpooled.directBuffer();
            case 2 -> Unpooled.compositeBuffer()
                .addComponents(true, Unpooled.buffer(4), Unpooled.buffer(64))
                .clear();
            default -> throw new IllegalArgumentException("Unknown backend: " + backend);
        };
        return buffer.order(order);
    }

    private static void writeLongArrayReference(ByteBuf buffer, long[] values) {
        VarInt.writeOld(buffer, values.length);
        writeFixedSizeLongArrayReference(buffer, values);
    }

    private static void writeFixedSizeLongArrayReference(ByteBuf buffer, long[] values) {
        for (long value : values) {
            buffer.writeLong(value);
        }
    }
}

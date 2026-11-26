package net.minecraft.network;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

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
        ByteBuf source = mock(ByteBuf.class);
        when(source.maxWritableBytes()).thenReturn(VALUES.length * Long.BYTES);
        when(source.writerIndex()).thenReturn(3);
        when(source.hasArray()).thenReturn(false);
        when(source.nioBufferCount()).thenReturn(0);
        when(source.order()).thenReturn(ByteOrder.BIG_ENDIAN);

        byte[][] written = new byte[1][];
        when(source.writeBytes(any(ByteBuffer.class))).thenAnswer(invocation -> {
            ByteBuffer buffer = invocation.getArgument(0, ByteBuffer.class);
            byte[] bytes = new byte[buffer.remaining()];
            buffer.get(bytes);
            written[0] = bytes;
            return source;
        });

        new FriendlyByteBuf(source).writeFixedSizeLongArray(VALUES);

        ByteBuf expected = Unpooled.buffer();
        try {
            writeFixedSizeLongArrayReference(expected, VALUES);
            assertArrayEquals(ByteBufUtil.getBytes(expected), written[0]);
        } finally {
            expected.release();
        }

        verify(source).ensureWritable(VALUES.length * Long.BYTES);
        verify(source).writeBytes(any(ByteBuffer.class));
        verify(source, never()).writeLong(org.mockito.ArgumentMatchers.anyLong());
    }

    private static void assertLongArrayMatchesReference(boolean direct, ByteOrder order) {
        ByteBuf expected = buffer(direct, order);
        ByteBuf actualSource = buffer(direct, order);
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
        ByteBuf expected = buffer(direct, order);
        ByteBuf actualSource = buffer(direct, order);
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

    private static ByteBuf buffer(boolean direct, ByteOrder order) {
        return (direct ? Unpooled.directBuffer() : Unpooled.buffer()).order(order);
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

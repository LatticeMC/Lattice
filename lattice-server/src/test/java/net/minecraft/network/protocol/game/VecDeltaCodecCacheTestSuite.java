package net.minecraft.network.protocol.game;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Random;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

class VecDeltaCodecCacheTestSuite {
    @Test
    void preservesNullBaseAssignmentUntilEncoding() {
        final VecDeltaCodec codec = new VecDeltaCodec();
        codec.setBase(null);
        assertSame(null, codec.getBase());
        assertSame(null, codec.decode(0, 0, 0));
        assertThrows(NullPointerException.class, () -> codec.encodeX(Vec3.ZERO));
        codec.base = new Vec3(1, 2, 3);
        verify(codec, Vec3.ZERO);
    }

    @Test
    void reusesEncodedDeltasIncludingOverflowAndPublicBaseChanges() {
        final VecDeltaCodec codec = new VecDeltaCodec();
        final Random random = new Random(20261122L);
        for (int i = 0; i < 10000; ++i) {
            if ((i & 7) == 0) codec.base = vector(random);
            final Vec3 next = vector(random);
            final long x = codec.encodeX(next);
            final long y = codec.encodeY(next);
            final long z = codec.encodeZ(next);
            codec.setBaseFromEncodedDelta(next, x, y, z);
            assertSame(next, codec.getBase());
            verify(codec, vector(random));
            assertEquals(0, codec.encodeX(next));
            assertEquals(0, codec.encodeY(next));
            assertEquals(0, codec.encodeZ(next));
        }
    }

    @Test
    void matchesOriginalForBaseUpdatesAndPublicAssignments() {
        final VecDeltaCodec codec = new VecDeltaCodec();
        final Random random = new Random(20261121L);
        for (int i = 0; i < 10000; ++i) {
            final Vec3 base = vector(random);
            if ((i & 1) == 0) {
                codec.setBase(base);
            } else {
                codec.base = base;
            }
            verify(codec, vector(random));
            verify(codec, vector(random));
            assertSame(base, codec.getBase());
            assertSame(base, codec.decode(0, 0, 0));
        }
    }

    @Test
    void preservesRoundingOverflowAndSpecialValues() {
        final double[] values = {0.0, -0.0, 0.5 / 4096, -0.5 / 4096,
            Math.nextDown(0.5 / 4096), Math.nextUp(-0.5 / 4096),
            -30000000.0, 30000000.0, Double.MAX_VALUE, -Double.MAX_VALUE,
            Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY};
        final VecDeltaCodec codec = new VecDeltaCodec();
        verify(codec, new Vec3(1, -1, 0));
        for (double base : values) {
            codec.setBase(new Vec3(base, base, base));
            for (double value : values) {
                verify(codec, new Vec3(value, value, value));
            }
        }
        codec.base = Vec3.ZERO;
        verify(codec, new Vec3(1, 2, 3));
    }

    private static Vec3 vector(final Random random) {
        return new Vec3(Double.longBitsToDouble(random.nextLong()),
            Double.longBitsToDouble(random.nextLong()), Double.longBitsToDouble(random.nextLong()));
    }

    private static void verify(final VecDeltaCodec codec, final Vec3 value) {
        assertEquals(VecDeltaCodec.encode(value.x) - VecDeltaCodec.encode(codec.base.x), codec.encodeX(value));
        assertEquals(VecDeltaCodec.encode(value.y) - VecDeltaCodec.encode(codec.base.y), codec.encodeY(value));
        assertEquals(VecDeltaCodec.encode(value.z) - VecDeltaCodec.encode(codec.base.z), codec.encodeZ(value));
    }
}

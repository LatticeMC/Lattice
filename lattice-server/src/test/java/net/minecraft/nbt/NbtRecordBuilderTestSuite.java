package net.minecraft.nbt;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.serialization.DataResult;
import com.mojang.serialization.RecordBuilder;
import org.junit.jupiter.api.Test;

class NbtRecordBuilderTestSuite {
    private static CompoundTag build(RecordBuilder<Tag> builder, Tag prefix) {
        return assertInstanceOf(CompoundTag.class, builder.build(prefix).getOrThrow());
    }

    @Test
    void emptyResultsAreMutableAndIndependentAcrossResets() {
        RecordBuilder<Tag> builder = NbtOps.INSTANCE.mapBuilder();
        CompoundTag first = build(builder, EndTag.INSTANCE);
        CompoundTag second = build(builder, null);
        first.putInt("a", 1);
        second.putInt("b", 2);
        assertFalse(first.contains("b"));
        assertFalse(second.contains("a"));
        assertTrue(build(builder, EndTag.INSTANCE).isEmpty());
        assertTrue(build(NbtOps.INSTANCE.mapBuilder(), EndTag.INSTANCE).isEmpty());
    }

    @Test
    void interleavedBuildersAndRepeatedKeysStayIsolated() {
        RecordBuilder<Tag> left = NbtOps.INSTANCE.mapBuilder();
        RecordBuilder<Tag> right = NbtOps.INSTANCE.mapBuilder();
        left.add("v", IntTag.valueOf(1));
        right.add("v", IntTag.valueOf(2));
        left.add("v", IntTag.valueOf(3));
        CompoundTag first = build(left, EndTag.INSTANCE);
        left.add("v", IntTag.valueOf(4));
        assertEquals(2, build(right, EndTag.INSTANCE).getIntOr("v", -1));
        assertEquals(4, build(left, EndTag.INSTANCE).getIntOr("v", -1));
        assertEquals(3, first.getIntOr("v", -1));
        assertTrue(build(left, EndTag.INSTANCE).isEmpty());
    }

    @Test
    void prefixIsShallowCopiedEvenWhenNoFieldsWereAdded() {
        CompoundTag prefix = new CompoundTag();
        CompoundTag child = new CompoundTag();
        prefix.put("child", child);
        prefix.putInt("n", 10);
        RecordBuilder<Tag> builder = NbtOps.INSTANCE.mapBuilder();
        CompoundTag copy = build(builder, prefix);
        assertNotSame(prefix, copy);
        assertSame(child, copy.get("child"));
        copy.remove("n");
        builder.add("n", IntTag.valueOf(11));
        CompoundTag merged = build(builder, prefix);
        assertSame(child, merged.get("child"));
        assertEquals(11, merged.getIntOr("n", -1));
        assertEquals(10, prefix.getIntOr("n", -1));
    }

    @Test
    void errorsRetainPartialValuesAndDoNotLeakIntoTheNextRecord() {
        RecordBuilder<Tag> builder = NbtOps.INSTANCE.mapBuilder();
        Tag invalid = IntTag.valueOf(12);
        builder.add("previous", IntTag.valueOf(13));
        DataResult<Tag> result = builder.build(invalid);
        assertEquals("mergeToMap called with not a map: " + invalid, result.error().orElseThrow().message());
        assertSame(invalid, result.resultOrPartial().orElseThrow());
        builder.add("partial", DataResult.<Tag>error(() -> "partial value", IntTag.valueOf(14)));
        DataResult<Tag> partial = builder.build(EndTag.INSTANCE);
        assertTrue(partial.error().isPresent());
        CompoundTag tag = assertInstanceOf(CompoundTag.class, partial.resultOrPartial().orElseThrow());
        assertEquals(14, tag.getIntOr("partial", -1));
        assertFalse(tag.contains("previous"));
        assertTrue(build(builder, EndTag.INSTANCE).isEmpty());
    }
}

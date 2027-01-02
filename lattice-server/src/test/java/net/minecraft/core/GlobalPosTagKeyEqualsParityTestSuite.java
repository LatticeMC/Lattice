package net.minecraft.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Generated records are an independent ObjectMethods oracle on the executing JDK. */
@SuppressWarnings("deprecation")
public class GlobalPosTagKeyEqualsParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void globalPosMatrixIncludesNullCoordinatesSubclassesAndFullIntRange() {
        List<GlobalPos> values = new ArrayList<>();
        BlockPos shared = new BlockPos(11, 64, -7);
        BlockPos[] positions = {
            null, shared, new BlockPos(11, 64, -7), new PositionSubclass(11, 64, -7),
            new BlockPos.MutableBlockPos(11, 64, -7),
            new BlockPos(12, 64, -7), new BlockPos(11, 65, -7), new BlockPos(11, 64, -6),
            new BlockPos(Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE),
            new BlockPos(Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE),
            new BlockPos(11 + (1 << 26), 64, -7)
        };
        for (ResourceKey<Level> dimension : dimensions()) {
            for (BlockPos position : positions) {
                values.add(new GlobalPos(dimension, position));
                values.add(GlobalPos.of(dimension, position));
            }
        }
        for (GlobalPos left : values) {
            GlobalReference reference = reference(left);
            assertTrue(left.equals(left));
            assertFalse(left.equals(null));
            assertFalse(left.equals(left.pos()));
            assertFalse(left.equals(reference));
            assertEquals(reference.hashCode(), left.hashCode());
            assertEquals(left.dimension() + " " + left.pos(), left.toString());
            for (GlobalPos right : values) {
                assertEquals(reference.equals(reference(right)), left.equals(right));
            }
        }
        assertTrue(GlobalPos.class.isRecord());
        assertTrue(Modifier.isFinal(GlobalPos.class.getModifiers()));
    }

    @Test
    void mutablePositionIsReadLiveAndFactoryDoesNotCopyIt() {
        BlockPos.MutableBlockPos mutable = new BlockPos.MutableBlockPos(4, 5, 6);
        GlobalPos actual = GlobalPos.of(Level.OVERWORLD, mutable);
        GlobalPos target = GlobalPos.of(Level.OVERWORLD, new BlockPos(4, 5, 6));
        GlobalReference expected = reference(actual);
        GlobalReference targetReference = reference(target);
        assertSame(mutable, actual.pos());
        for (int[] xyz : new int[][] {{4, 5, 6}, {5, 5, 6}, {4, 6, 6}, {4, 5, 7}, {4, 5, 6}}) {
            mutable.set(xyz[0], xyz[1], xyz[2]);
            assertEquals(expected.equals(targetReference), actual.equals(target));
            assertEquals(targetReference.equals(expected), target.equals(actual));
            assertEquals(expected.hashCode(), actual.hashCode());
            assertTrue(actual.equals(actual));
        }
    }

    @Test
    void tagMatrixIncludesNullsDistinctIdentifiersAndErasedGenericTypes() {
        Identifier shared = Identifier.parse("lattice:equals");
        Identifier equal = Identifier.parse("lattice:equals");
        assertNotSame(shared, equal);
        List<TagKey<?>> values = new ArrayList<>();
        for (ResourceKey<? extends Registry<?>> registry : registries()) {
            for (Identifier location : new Identifier[] {
                null, shared, equal, Identifier.parse("other:equals"), Identifier.parse("lattice:other")
            }) {
                values.add(tag(registry, location));
                values.add(tag(registry, location));
            }
        }
        for (TagKey<?> left : values) {
            TagReference reference = reference(left);
            assertTrue(left.equals(left));
            assertFalse(left.equals(null));
            assertFalse(left.equals(left.location()));
            assertFalse(left.equals(reference));
            assertEquals(reference.hashCode(), left.hashCode());
            if (left.registry() != null) {
                assertEquals("TagKey[" + left.registry().identifier() + " / " + left.location() + "]", left.toString());
            } else {
                assertThrows(NullPointerException.class, left::toString);
            }
            for (TagKey<?> right : values) {
                assertEquals(reference.equals(reference(right)), left.equals(right));
            }
        }
        assertTrue(TagKey.class.isRecord());
        assertTrue(Modifier.isFinal(TagKey.class.getModifiers()));
    }

    @Test
    void tagFactoryInterningAndPublicConstructorRemainDifferentContracts() {
        Identifier location = Identifier.parse("lattice:intern");
        TagKey<?> first = TagKey.create(Registries.BLOCK, location);
        TagKey<?> second = TagKey.create(Registries.BLOCK, Identifier.parse("lattice:intern"));
        TagKey<?> constructed = new TagKey<>(Registries.BLOCK, location);
        assertSame(first, second);
        assertNotSame(first, constructed);
        assertTrue(first.equals(constructed));
        assertTrue(constructed.equals(first));
        assertEquals(first.hashCode(), constructed.hashCode());
    }

    @Test
    void tagLocationComparisonPrecedesRegistryAndKeepsIdentityAndExceptionDirection() throws Exception {
        // Only this local malformed Identifier exposes order; normal components cannot throw.
        Identifier malformed = Identifier.parse("lattice:broken");
        Field path = Identifier.class.getDeclaredField("path");
        path.setAccessible(true);
        path.set(malformed, null);
        Identifier valid = Identifier.parse("lattice:valid");
        TagKey<?> left = new TagKey<>(Registries.BLOCK, malformed);
        TagKey<?> right = new TagKey<>(Registries.ITEM, valid);
        TagReference oracleLeft = reference(left);
        TagReference oracleRight = reference(right);

        assertThrows(NullPointerException.class, () -> oracleLeft.equals(oracleRight));
        assertThrows(NullPointerException.class, () -> left.equals(right));
        assertFalse(oracleRight.equals(oracleLeft));
        assertFalse(right.equals(left));
        assertTrue(left.equals(left));
        assertFalse(left.equals(null));
        assertFalse(left.equals(valid));
        assertTrue(left.equals(new TagKey<>(Registries.BLOCK, malformed)));
        assertFalse(left.equals(new TagKey<>(Registries.ITEM, malformed)));
    }

    private static List<ResourceKey<Level>> dimensions() {
        List<ResourceKey<Level>> keys = new ArrayList<>();
        keys.add(null);
        keys.add(Level.OVERWORLD);
        keys.add(Level.NETHER);
        keys.add(ResourceKey.create(Registries.DIMENSION, Identifier.parse("lattice:equals")));
        return keys;
    }

    private static List<ResourceKey<? extends Registry<?>>> registries() {
        List<ResourceKey<? extends Registry<?>>> keys = new ArrayList<>();
        keys.add(null);
        keys.add(Registries.BLOCK);
        keys.add(Registries.ITEM);
        return keys;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static TagKey<?> tag(ResourceKey<? extends Registry<?>> registry, Identifier location) {
        return new TagKey((ResourceKey) registry, location);
    }

    private static GlobalReference reference(GlobalPos value) {
        return new GlobalReference(value.dimension(), value.pos());
    }

    private static TagReference reference(TagKey<?> value) {
        return new TagReference(value.registry(), value.location());
    }

    private record GlobalReference(ResourceKey<Level> dimension, BlockPos pos) {
    }

    private record TagReference(ResourceKey<? extends Registry<?>> registry, Identifier location) {
    }

    private static final class PositionSubclass extends BlockPos {
        PositionSubclass(int x, int y, int z) {
            super(x, y, z);
        }
    }
}

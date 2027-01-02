package net.minecraft.server.level;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.Optional;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.storage.DimensionDataStorage;
import net.minecraft.world.level.storage.WritableLevelData;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorldBorderStorageIdentityParityTestSuite {
    @TempDir
    Path directory;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void storageSetAndPublicMapReplacementAreVisibleToProductionGetter() throws ReflectiveOperationException {
        DimensionDataStorage storage = new DimensionDataStorage(directory, null, null);
        ServerLevel level = level(storage);
        WorldBorder initial = new WorldBorder();
        storage.set(WorldBorder.TYPE, initial);
        assertSame(initial, level.getWorldBorder());

        WorldBorder replacement = border(12, 34, 64);
        storage.set(WorldBorder.TYPE, replacement);
        assertSame(replacement, level.getWorldBorder());
        assertEquals(12, replacement.getCenterX());
        assertEquals(34, replacement.getCenterZ());
        assertEquals(64, replacement.getSize());
        replacement.setSize(80);
        assertSame(replacement, level.getWorldBorder());
        assertEquals(80, replacement.getSize());

        WorldBorder directReplacement = border(-5, -7, 128);
        storage.cache.put(WorldBorder.TYPE, Optional.of(directReplacement));
        assertSame(directReplacement, level.getWorldBorder());
        assertEquals(-5, directReplacement.getCenterX());
        assertEquals(128, directReplacement.getSize());
    }

    @Test
    void differentStorageAndEmptyCacheDoNotRetainPreviousIdentity() throws ReflectiveOperationException {
        DimensionDataStorage firstStorage = new DimensionDataStorage(directory, null, null);
        firstStorage.set(WorldBorder.TYPE, border(1, 2, 32));
        ServerLevel level = level(firstStorage);
        WorldBorder initial = level.getWorldBorder();
        DimensionDataStorage nextStorage = new DimensionDataStorage(directory, null, null);
        when(level.getDataStorage()).thenReturn(nextStorage);

        WorldBorder next = level.getWorldBorder();
        assertNotSame(initial, next);
        assertSame(next, nextStorage.computeIfAbsent(WorldBorder.TYPE));

        nextStorage.cache.clear();
        WorldBorder recreated = level.getWorldBorder();
        assertNotSame(next, recreated);
        assertSame(recreated, level.getWorldBorder());
    }

    private static WorldBorder border(double x, double z, double size) {
        return new WorldBorder(new WorldBorder.Settings(x, z, 0.7, 5, 6, 7, size, 0, size));
    }

    private static ServerLevel level(DimensionDataStorage storage) throws ReflectiveOperationException {
        ServerLevel level = mock(ServerLevel.class);
        when(level.getDataStorage()).thenReturn(storage);
        WritableLevelData data = mock(WritableLevelData.class);
        when(data.getGameTime()).thenReturn(400L);
        Field field = Level.class.getDeclaredField("levelData");
        field.setAccessible(true);
        field.set(level, data);
        doCallRealMethod().when(level).getWorldBorder();
        return level;
    }
}

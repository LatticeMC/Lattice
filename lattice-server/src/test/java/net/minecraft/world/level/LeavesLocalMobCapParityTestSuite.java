package net.minecraft.world.level;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import it.unimi.dsi.fastutil.objects.Object2IntMap;
import java.lang.reflect.Field;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.MobCategory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class LeavesLocalMobCapParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void eachCategoryRetainsItsExactCapAndOtherCategoryCountsStayIndependent() {
        for (MobCategory category : MobCategory.values()) {
            LocalMobCapCalculator.MobCounts counts = new LocalMobCapCalculator.MobCounts();
            int cap = category.getMaxInstancesPerChunk();
            assertEquals(cap > 0, counts.canSpawn(category), category.name());
            for (int added = 1; added <= Math.max(1, cap + 1); added++) {
                counts.add(category);
                assertEquals(added < cap, counts.canSpawn(category), category + " count=" + added);
            }
            for (MobCategory other : MobCategory.values()) {
                if (other != category) {
                    assertEquals(other.getMaxInstancesPerChunk() > 0, counts.canSpawn(other), other.name());
                }
            }
        }
    }

    @Test
    void additionsKeepJavaIntOverflowIncludingTheNegativeMiscCap() throws ReflectiveOperationException {
        for (MobCategory category : MobCategory.values()) {
            LocalMobCapCalculator.MobCounts counts = new LocalMobCapCalculator.MobCounts();
            seed(counts, category, Integer.MAX_VALUE);
            assertFalse(counts.canSpawn(category));
            counts.add(category);
            assertTrue(counts.canSpawn(category), category.name());
        }

        LocalMobCapCalculator.MobCounts misc = new LocalMobCapCalculator.MobCounts();
        seed(misc, MobCategory.MISC, -2);
        assertTrue(misc.canSpawn(MobCategory.MISC));
        misc.add(MobCategory.MISC);
        assertFalse(misc.canSpawn(MobCategory.MISC));
    }

    @Test
    void nullAdditionsRemainAcceptedAndNullQueriesStillThrow() {
        LocalMobCapCalculator.MobCounts counts = new LocalMobCapCalculator.MobCounts();
        assertDoesNotThrow(() -> {
            counts.add(null);
            counts.add(null);
        });
        assertThrows(NullPointerException.class, () -> counts.canSpawn(null));
        for (MobCategory category : MobCategory.values()) {
            assertEquals(category.getMaxInstancesPerChunk() > 0, counts.canSpawn(category));
        }
    }

    @Test
    void playerCountsRemainIndependentAndChunkPlayerLookupsAreCached() {
        ChunkMap chunkMap = mock(ChunkMap.class);
        ServerPlayer first = mock(ServerPlayer.class);
        ServerPlayer second = mock(ServerPlayer.class);
        ChunkPos firstOnly = new ChunkPos(1, 2);
        ChunkPos secondOnly = new ChunkPos(3, 4);
        ChunkPos both = new ChunkPos(5, 6);
        ChunkPos nobody = new ChunkPos(7, 8);
        when(chunkMap.getPlayersCloseForSpawning(firstOnly)).thenReturn(List.of(first));
        when(chunkMap.getPlayersCloseForSpawning(secondOnly)).thenReturn(List.of(second));
        when(chunkMap.getPlayersCloseForSpawning(both)).thenReturn(List.of(first, second));
        when(chunkMap.getPlayersCloseForSpawning(nobody)).thenReturn(List.of());
        LocalMobCapCalculator calculator = new LocalMobCapCalculator(chunkMap);
        int cap = MobCategory.CREATURE.getMaxInstancesPerChunk();

        assertFalse(calculator.canSpawn(MobCategory.CREATURE, nobody));
        assertTrue(calculator.canSpawn(MobCategory.CREATURE, both));
        for (int i = 0; i < cap; i++) {
            calculator.addMob(firstOnly, MobCategory.CREATURE);
        }
        assertFalse(calculator.canSpawn(MobCategory.CREATURE, firstOnly));
        assertTrue(calculator.canSpawn(MobCategory.CREATURE, secondOnly));
        assertTrue(calculator.canSpawn(MobCategory.CREATURE, both));
        for (int i = 0; i < cap; i++) {
            calculator.addMob(secondOnly, MobCategory.CREATURE);
        }
        assertFalse(calculator.canSpawn(MobCategory.CREATURE, both));
        verify(chunkMap, times(1)).getPlayersCloseForSpawning(firstOnly);
        verify(chunkMap, times(1)).getPlayersCloseForSpawning(secondOnly);
        verify(chunkMap, times(1)).getPlayersCloseForSpawning(both);
        verify(chunkMap, times(1)).getPlayersCloseForSpawning(nobody);
    }

    @Test
    void outerNullQueriesRetainPlayerAndCountShortCircuits() {
        ChunkMap chunkMap = mock(ChunkMap.class);
        ServerPlayer player = mock(ServerPlayer.class);
        ChunkPos populated = new ChunkPos(1, 2);
        ChunkPos nobody = new ChunkPos(3, 4);
        when(chunkMap.getPlayersCloseForSpawning(populated)).thenReturn(List.of(player));
        when(chunkMap.getPlayersCloseForSpawning(nobody)).thenReturn(List.of());
        LocalMobCapCalculator calculator = new LocalMobCapCalculator(chunkMap);

        assertFalse(calculator.canSpawn(null, nobody));
        assertTrue(calculator.canSpawn(null, populated));
        assertDoesNotThrow(() -> calculator.addMob(populated, null));
        assertThrows(NullPointerException.class, () -> calculator.canSpawn(null, populated));
    }

    private static void seed(LocalMobCapCalculator.MobCounts counts, MobCategory category, int value)
        throws ReflectiveOperationException {
        Field field = LocalMobCapCalculator.MobCounts.class.getDeclaredField("counts");
        field.setAccessible(true);
        Object storage = field.get(counts);
        if (storage instanceof int[] array) {
            array[category.ordinal()] = value;
        } else {
            @SuppressWarnings("unchecked")
            Object2IntMap<MobCategory> map = (Object2IntMap<MobCategory>)storage;
            map.put(category, value);
        }
    }
}

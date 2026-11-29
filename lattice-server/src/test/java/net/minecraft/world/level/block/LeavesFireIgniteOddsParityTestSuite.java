package net.minecraft.world.level.block;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.when;

import io.papermc.paper.configuration.WorldConfiguration;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.Difficulty;
import net.minecraft.world.attribute.EnvironmentAttributeSystem;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.Heightmap;
import org.bukkit.craftbukkit.event.CraftEventFactory;
import org.bukkit.event.block.BlockIgniteEvent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

class LeavesFireIgniteOddsParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void aRealTickKeepsTargetsAndRandomCallsWhileReducingRepeatedReads() throws ReflectiveOperationException {
        for (BlockPos source : List.of(new BlockPos(8, 64, 8), new BlockPos(0, 64, 0), new BlockPos(-1, -63, 15))) {
            Fixture original = new Fixture(source, false, true, false, Mutation.NONE);
            Fixture cached = new Fixture(source, true, true, false, Mutation.NONE);
            assertSameOutcome(original.run(), cached.run());
            assertTrue(cached.worldReads < original.worldReads, "Loaded pre-event scans must eliminate repeated neighbor reads");
            assertEquals(53, cached.targets.size());
        }
    }

    @Test
    void captureAndMissingFootprintChunksRetainTheUncachedPath() throws ReflectiveOperationException {
        BlockPos source = new BlockPos(0, 64, 0);
        Fixture original = new Fixture(source, false, true, false, Mutation.NONE);
        Fixture missing = new Fixture(source, true, false, false, Mutation.NONE);
        assertSameOutcome(original.run(), missing.run());
        assertEquals(original.worldReads, missing.worldReads);
        assertTrue(original.chunkChecks.isEmpty());
        assertTrue(!missing.chunkChecks.isEmpty());
    }

    @Test
    void rainyBiomeLookupCanCrossTheLoadedFootprintAndMutateBlocksBeforeIgnite() throws ReflectiveOperationException {
        BlockPos source = new BlockPos(13, 64, 8);
        Fixture original = new Fixture(source, false, true, true, Mutation.NONE);
        Fixture candidate = new Fixture(source, true, true, true, Mutation.NONE);
        original.enableCrossChunkRainCallback();
        candidate.enableCrossChunkRainCallback();
        assertNull(cacheFor(candidate));

        assertSameOutcome(original.run(), candidate.run());

        assertTrue(candidate.mutated, "The BIOMES fallback must invoke the mutating provider boundary");
        assertTrue(candidate.biomeQueries.contains("4,16,1"), "The real zoom sampler must reach chunk X=1 outside X=0 footprint");
        assertEquals(original.biomeQueries, candidate.biomeQueries);
        assertEquals(original.worldReads, candidate.worldReads);
        assertTrue(candidate.chunkChecks.isEmpty(), "Rain must disable caching before any loaded-chunk precheck");
        int callback = candidate.events.indexOf("biome:4,16,1");
        assertTrue(callback >= 0);
        assertTrue(candidate.events.subList(0, callback).stream().noneMatch(event -> event.startsWith("ignite:")));
    }

    @Test
    void aCancelledIgniteCanChangeAlreadyVisitedNeighborsAndDisableChunkAvailability() throws ReflectiveOperationException {
        BlockPos source = new BlockPos(0, 64, 0);
        Fixture original = new Fixture(source, false, true, true, Mutation.IGNITE_CANCEL);
        Fixture cached = new Fixture(source, true, true, true, Mutation.IGNITE_CANCEL);
        assertSameOutcome(original.run(), cached.run());
        assertTrue(cached.events.size() > 1, "Mutation must affect later ignition candidates after a cancelled event");
        assertTrue(!cached.readsAfterEvent.isEmpty());
    }

    @Test
    void spreadCallbacksCanChangeTheRemainingNeighborhood() throws ReflectiveOperationException {
        BlockPos source = new BlockPos(8, 64, 8);
        Fixture original = new Fixture(source, false, true, true, Mutation.SPREAD);
        Fixture cached = new Fixture(source, true, true, true, Mutation.SPREAD);
        assertSameOutcome(original.run(), cached.run());
        assertTrue(cached.events.stream().anyMatch(event -> event.startsWith("spread:")));
    }

    @Test
    void aCancelledIgniteCanChangeThePublicOddsTable() throws ReflectiveOperationException {
        BlockPos source = new BlockPos(8, 64, 8);
        Fixture original = new Fixture(source, false, true, true, Mutation.IGNITE_ODDS);
        Fixture cached = new Fixture(source, true, true, true, Mutation.IGNITE_ODDS);
        assertSameOutcome(original.run(), cached.run());
        assertTrue(cached.mutated);
    }

    @Test
    void allSixBurnChecksPrecedeTheFirstCacheProbe() throws ReflectiveOperationException {
        Fixture cached = new Fixture(new BlockPos(8, 64, 8), true, true, false, Mutation.NONE);
        cached.run();
        int firstProbe = cached.trace.indexOf("chunk");
        assertTrue(firstProbe > 0);
        assertEquals(List.of("random:10", "random:3", "random:300", "random:300", "random:250", "random:250",
            "random:300", "random:300"), cached.trace.subList(0, firstProbe));
    }

    @Test
    void aMutableTargetAndSixDifferentNeighborsKeepTheirOwnOdds() throws ReflectiveOperationException {
        Fixture fixture = new Fixture(new BlockPos(8, 64, 8), true, true, false, Mutation.NONE);
        fixture.blocks.put(fixture.source.offset(-2, 0, 0), Blocks.OAK_LOG.defaultBlockState());
        fixture.blocks.put(fixture.source.offset(2, 1, 0), Blocks.OAK_LEAVES.defaultBlockState());
        fixture.blocks.put(fixture.source.offset(0, 2, 0), Blocks.OAK_SLAB.defaultBlockState()
            .setValue(BlockStateProperties.WATERLOGGED, true));
        Object cache = cacheFor(fixture);
        Method cachedOdds = cachedOddsMethod();
        BlockPos.MutableBlockPos target = new BlockPos.MutableBlockPos();
        for (int x = -1; x <= 1; x++) {
            for (int z = -1; z <= 1; z++) {
                for (int y = -1; y <= 4; y++) {
                    target.setWithOffset(fixture.source, x, y, z);
                    int expected = (int)cachedOdds.invoke(fixture.fire, fixture.level, target, null);
                    assertEquals(expected, cachedOdds.invoke(fixture.fire, fixture.level, target, cache));
                    assertEquals(expected, cachedOdds.invoke(fixture.fire, fixture.level, target, cache));
                }
            }
        }
    }

    @Test
    void integerOddsExtremesKeepTheOriginalMaxWithZero() throws ReflectiveOperationException {
        FireBlock fire = (FireBlock)Blocks.FIRE;
        int saved = fire.igniteOdds.getInt(Blocks.OAK_PLANKS);
        try {
            for (int odds : new int[] {Integer.MIN_VALUE, -1, 0, 1, Integer.MAX_VALUE}) {
                fire.igniteOdds.put(Blocks.OAK_PLANKS, odds);
                Fixture fixture = new Fixture(new BlockPos(8, 64, 8), true, true, false, Mutation.NONE);
                BlockPos target = fixture.source.above();
                fixture.blocks.put(target.east(), Blocks.OAK_PLANKS.defaultBlockState());
                Object cache = cacheFor(fixture);
                Method method = cachedOddsMethod();
                int expected = (int)method.invoke(fire, fixture.level, target, null);
                assertEquals(Math.max(0, odds), expected);
                assertEquals(expected, method.invoke(fire, fixture.level, target, cache));
                assertEquals(expected, method.invoke(fire, fixture.level, target, cache));
            }
        } finally {
            fire.igniteOdds.put(Blocks.OAK_PLANKS, saved);
        }
    }

    private static Method cachedOddsMethod() throws ReflectiveOperationException {
        Class<?> cacheType = Class.forName(FireBlock.class.getName() + "$IgniteOddsCache");
        Method method = FireBlock.class.getDeclaredMethod("getIgniteOdds", LevelReader.class, BlockPos.class, cacheType);
        method.setAccessible(true);
        return method;
    }

    private static Object cacheFor(Fixture fixture) throws ReflectiveOperationException {
        Class<?> cacheType = Class.forName(FireBlock.class.getName() + "$IgniteOddsCache");
        Method factory = cacheType.getDeclaredMethod("createIfLoaded", ServerLevel.class, BlockPos.class);
        factory.setAccessible(true);
        return factory.invoke(null, fixture.level, fixture.source);
    }

    private static void assertSameOutcome(Fixture expected, Fixture actual) {
        assertEquals(expected.targets, actual.targets, "target order");
        assertEquals(expected.random.calls, actual.random.calls, "random call sequence and results");
        assertEquals(expected.events, actual.events, "event order and positions");
        assertEquals(expected.writes, actual.writes, "world writes");
        assertEquals(expected.blocks, actual.blocks, "final real block states");
        assertEquals(expected.readsAfterEvent, actual.readsAfterEvent, "all reads after the first callback remain uncached");
    }

    private enum Mutation { NONE, IGNITE_CANCEL, IGNITE_ODDS, SPREAD }

    private static final class Fixture {
        final FireBlock fire = (FireBlock)Blocks.FIRE;
        final ServerLevel level = mock(ServerLevel.class);
        final LevelChunk chunk = mock(LevelChunk.class);
        final BlockPos source;
        final Map<BlockPos, BlockState> blocks = new HashMap<>();
        final List<BlockPos> targets = new ArrayList<>();
        final List<BlockPos> readsAfterEvent = new ArrayList<>();
        final List<String> events = new ArrayList<>();
        final List<String> writes = new ArrayList<>();
        final List<String> trace = new ArrayList<>();
        final List<String> chunkChecks = new ArrayList<>();
        final List<String> biomeQueries = new ArrayList<>();
        final RecordingRandom random;
        final Mutation mutation;
        boolean footprintLoaded;
        boolean afterEvent;
        boolean mutated;
        int worldReads;

        Fixture(BlockPos source, boolean cache, boolean footprintLoaded, boolean spread, Mutation mutation)
            throws ReflectiveOperationException {
            this.source = source;
            this.footprintLoaded = footprintLoaded;
            this.mutation = mutation;
            this.random = new RecordingRandom(spread, trace);
            blocks.put(source, Blocks.FIRE.defaultBlockState());
            blocks.put(source.below(), Blocks.STONE.defaultBlockState());
            blocks.put(source.east(), Blocks.OAK_PLANKS.defaultBlockState());
            level.captureTreeGeneration = !cache;
            Field field = Level.class.getDeclaredField("random");
            field.setAccessible(true);
            field.set(level, random);
            WorldConfiguration config = mock(WorldConfiguration.class);
            config.environment = config.new Environment();
            when(level.paperConfig()).thenReturn(config);
            when(level.canSpreadFireAround(any(BlockPos.class))).thenReturn(true);
            when(level.getDifficulty()).thenReturn(Difficulty.NORMAL);
            when(level.environmentAttributes()).thenReturn(EnvironmentAttributeSystem.builder().build());
            DimensionType dimension = mock(DimensionType.class);
            when(dimension.infiniburn()).thenReturn(BlockTags.INFINIBURN_OVERWORLD);
            when(level.dimensionType()).thenReturn(dimension);
            when(level.getChunkIfLoaded(anyInt(), anyInt())).thenAnswer(invocation -> {
                trace.add("chunk");
                chunkChecks.add(invocation.getArgument(0) + "," + invocation.getArgument(1));
                return this.footprintLoaded ? chunk : null;
            });
            when(level.getBlockState(any(BlockPos.class))).thenAnswer(invocation -> {
                BlockPos pos = ((BlockPos)invocation.getArgument(0)).immutable();
                worldReads++;
                if (afterEvent) {
                    readsAfterEvent.add(pos);
                }
                return blocks.getOrDefault(pos, Blocks.AIR.defaultBlockState());
            });
            when(level.isEmptyBlock(any(BlockPos.class))).thenAnswer(invocation -> {
                BlockPos pos = ((BlockPos)invocation.getArgument(0)).immutable();
                targets.add(pos);
                return level.getBlockState(pos).isAir();
            });
            when(level.setBlock(any(BlockPos.class), any(BlockState.class), anyInt())).thenAnswer(invocation -> {
                BlockPos pos = ((BlockPos)invocation.getArgument(0)).immutable();
                BlockState state = invocation.getArgument(1);
                writes.add(pos + ":" + state + ":" + invocation.getArgument(2));
                blocks.put(pos, state);
                return true;
            });
        }

        void enableCrossChunkRainCallback() {
            BlockPos probe = source.offset(1, 2, -1);
            blocks.put(probe.above(), Blocks.OAK_PLANKS.defaultBlockState());
            random.forcedSpreadTarget = probe;
            random.targets = targets;
            when(level.isRaining()).thenReturn(true);
            when(level.canSeeSky(any(BlockPos.class))).thenReturn(true);
            when(level.getHeightmapPos(any(Heightmap.Types.class), any(BlockPos.class)))
                .thenAnswer(invocation -> invocation.getArgument(1));
            Biome dryBiome = mock(Biome.class);
            when(dryBiome.getPrecipitationAt(any(BlockPos.class), anyInt())).thenReturn(Biome.Precipitation.NONE);
            Holder<Biome> biome = Holder.direct(dryBiome);
            when(level.getBiomeManager()).thenReturn(new BiomeManager(level, 8L));
            doCallRealMethod().when(level).getBiome(any(BlockPos.class));
            doCallRealMethod().when(level).getNoiseBiome(anyInt(), anyInt(), anyInt());
            doCallRealMethod().when(level).precipitationAt(any(BlockPos.class));
            doCallRealMethod().when(level).isRainingAt(any(BlockPos.class));
            // The unprovided BIOMES chunk returns null. This is the external BiomeProvider boundary,
            // reached through the real precipitationAt -> getBiome -> zoom sampler -> BIOMES lookup.
            when(level.getUncachedNoiseBiome(anyInt(), anyInt(), anyInt())).thenAnswer(invocation -> {
                int x = invocation.getArgument(0), y = invocation.getArgument(1), z = invocation.getArgument(2);
                String query = x + "," + y + "," + z;
                biomeQueries.add(query);
                if (!mutated && random.boundedCalls >= 8 && x == 4 && y == 16 && z == 1) {
                    mutated = true;
                    afterEvent = true;
                    events.add("biome:" + query);
                    blocks.put(source.above(3), Blocks.OAK_LEAVES.defaultBlockState());
                    blocks.remove(source.east());
                    fire.igniteOdds.put(Blocks.OAK_PLANKS, 0);
                }
                return biome;
            });
        }

        Fixture run() {
            int originalOdds = fire.igniteOdds.getInt(Blocks.OAK_PLANKS);
            try (MockedStatic<CraftEventFactory> factory = mockStatic(CraftEventFactory.class)) {
                factory.when(() -> CraftEventFactory.callBlockIgniteEvent(any(Level.class), any(BlockPos.class), any(BlockPos.class)))
                    .thenAnswer(invocation -> {
                        BlockPos target = ((BlockPos)invocation.getArgument(1)).immutable();
                        afterEvent = true;
                        events.add("ignite:" + target);
                        if (mutation == Mutation.IGNITE_CANCEL) {
                            mutateNeighborhood();
                        } else if (mutation == Mutation.IGNITE_ODDS) {
                            mutated = true;
                            fire.igniteOdds.put(Blocks.OAK_PLANKS, 0);
                        }
                        BlockIgniteEvent event = mock(BlockIgniteEvent.class);
                        when(event.isCancelled()).thenReturn(mutation == Mutation.IGNITE_CANCEL || mutation == Mutation.IGNITE_ODDS);
                        return event;
                    });
                factory.when(() -> CraftEventFactory.handleBlockSpreadEvent(any(), any(BlockPos.class), any(BlockPos.class),
                    any(BlockState.class), anyInt())).thenAnswer(invocation -> {
                        BlockPos target = ((BlockPos)invocation.getArgument(2)).immutable();
                        BlockState state = invocation.getArgument(3);
                        events.add("spread:" + target);
                        writes.add("spread:" + target + ":" + state);
                        blocks.put(target, state);
                        if (mutation == Mutation.SPREAD) {
                            mutateNeighborhood();
                        }
                        return true;
                    });
                fire.tick(Blocks.FIRE.defaultBlockState(), level, source, random);
            } finally {
                fire.igniteOdds.put(Blocks.OAK_PLANKS, originalOdds);
            }
            return this;
        }

        void mutateNeighborhood() {
            if (!mutated) {
                mutated = true;
                blocks.remove(source.east());
                blocks.put(source.east(2), Blocks.OAK_PLANKS.defaultBlockState());
                blocks.put(source.above(2), Blocks.OAK_SLAB.defaultBlockState().setValue(BlockStateProperties.WATERLOGGED, true));
                footprintLoaded = false;
                level.captureTreeGeneration = true;
            }
        }
    }

    private static final class RecordingRandom implements RandomSource {
        final List<String> calls = new ArrayList<>();
        final List<String> trace;
        final boolean spread;
        BlockPos forcedSpreadTarget;
        List<BlockPos> targets;
        int boundedCalls;

        RecordingRandom(boolean spread, List<String> trace) {
            this.spread = spread;
            this.trace = trace;
        }

        @Override public int nextInt(int bound) {
            int call = boundedCalls++;
            boolean allowSpread = call >= 8 && spread && (forcedSpreadTarget == null || forcedSpreadTarget.equals(targets.getLast()));
            int result = call < 2 ? 0 : call < 8 ? bound - 1 : allowSpread ? 0 : bound - 1;
            calls.add(bound + "=" + result);
            trace.add("random:" + bound);
            return result;
        }
        @Override public RandomSource fork() { throw new UnsupportedOperationException(); }
        @Override public PositionalRandomFactory forkPositional() { throw new UnsupportedOperationException(); }
        @Override public void setSeed(long seed) { throw new UnsupportedOperationException(); }
        @Override public int nextInt() { throw new UnsupportedOperationException(); }
        @Override public long nextLong() { throw new UnsupportedOperationException(); }
        @Override public boolean nextBoolean() { throw new UnsupportedOperationException(); }
        @Override public float nextFloat() { throw new UnsupportedOperationException(); }
        @Override public double nextDouble() { throw new UnsupportedOperationException(); }
        @Override public double nextGaussian() { throw new UnsupportedOperationException(); }
    }
}

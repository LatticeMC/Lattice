package net.minecraft.world.level.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

import com.latticemc.lattice.nativelib.NativeAabbQuery;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.util.AbortableIterationConsumer.Continuation;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.Test;

class EntitySectionThresholdTestSuite {
    @Test
    void preservesThresholdBranchesWithMockedNativeScan() {
        for (boolean available : new boolean[] {false, true}) {
            for (int count : new int[] {0, 1, 31, 32, 33}) {
                try (var nativeQuery = mockStatic(NativeAabbQuery.class)) {
                    nativeQuery.when(NativeAabbQuery::isAvailable).thenReturn(available);
                    nativeQuery.when(() -> NativeAabbQuery.rowLongs(anyInt()))
                        .thenAnswer(call -> ((int)call.getArgument(0) + 63) >>> 6);
                    nativeQuery.when(() -> NativeAabbQuery.scanSoa(any(), anyInt(), any(), anyInt(), any()))
                        .thenAnswer(call -> {
                            final int size = call.getArgument(3);
                            final long[] visibility = call.getArgument(4);
                            java.util.Arrays.fill(visibility, 0L);
                            for (int i = 0; i < size; ++i) visibility[i >>> 6] |= 1L << (i & 63);
                            return null;
                        });
                    final EntitySection<EntityAccess> section = new EntitySection<>(EntityAccess.class, Visibility.TICKING);
                    final List<EntityAccess> entities = new ArrayList<>();
                    for (int i = 0; i < count; ++i) {
                        final EntityAccess entity = mock(EntityAccess.class);
                        when(entity.getBoundingBox()).thenReturn(new AABB(0, 0, 0, 1, 1, 1));
                        entities.add(entity);
                        section.add(entity);
                    }
                    final AtomicInteger casts = new AtomicInteger();
                    final EntityTypeTest<EntityAccess, EntityAccess> type = new EntityTypeTest<>() {
                        @Override
                        public EntityAccess tryCast(final EntityAccess entity) {
                            casts.incrementAndGet();
                            return entity;
                        }
                        @Override
                        public Class<? extends EntityAccess> getBaseClass() { return EntityAccess.class; }
                    };
                    final List<EntityAccess> found = new ArrayList<>();
                    assertEquals(Continuation.CONTINUE, section.getEntities(type, new AABB(-1, -1, -1, 2, 2, 2),
                        entity -> { found.add(entity); return Continuation.CONTINUE; }));
                    assertEquals(entities, found);
                    assertEquals(count, casts.get());
                    nativeQuery.verify(() -> NativeAabbQuery.scanSoa(any(), anyInt(), any(), anyInt(), any()),
                        times(available && count >= 32 ? 1 : 0));
                }
            }
        }
    }

    @Test
    void smallSectionsCastOnceAndPreserveOrderAndAbort() {
        try (var nativeQuery = mockStatic(NativeAabbQuery.class)) {
            nativeQuery.when(NativeAabbQuery::isAvailable).thenReturn(true);
            final EntitySection<EntityAccess> section = new EntitySection<>(EntityAccess.class, Visibility.TICKING);
            final List<EntityAccess> entities = new ArrayList<>();
            for (int i = 0; i < 31; ++i) {
                final EntityAccess entity = mock(EntityAccess.class);
                when(entity.getBoundingBox()).thenReturn(new AABB(0, 0, 0, 1, 1, 1));
                entities.add(entity);
                section.add(entity);
            }
            final AtomicInteger casts = new AtomicInteger();
            final EntityTypeTest<EntityAccess, EntityAccess> type = new EntityTypeTest<>() {
                @Override
                public EntityAccess tryCast(final EntityAccess entity) {
                    casts.incrementAndGet();
                    return entity;
                }
                @Override
                public Class<? extends EntityAccess> getBaseClass() { return EntityAccess.class; }
            };
            final List<EntityAccess> found = new ArrayList<>();
            assertEquals(Continuation.CONTINUE, section.getEntities(type, new AABB(-1, -1, -1, 2, 2, 2),
                entity -> { found.add(entity); return Continuation.CONTINUE; }));
            assertEquals(entities, found);
            assertEquals(31, casts.get());
            nativeQuery.verifyNoInteractions();
            casts.set(0);
            assertEquals(Continuation.ABORT, section.getEntities(type, new AABB(-1, -1, -1, 2, 2, 2),
                entity -> Continuation.ABORT));
            assertEquals(1, casts.get());
        }
    }
}

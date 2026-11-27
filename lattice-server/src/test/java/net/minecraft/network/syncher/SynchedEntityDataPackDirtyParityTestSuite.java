package net.minecraft.network.syncher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import org.junit.jupiter.api.Test;

class SynchedEntityDataPackDirtyParityTestSuite {
    private static final EntityDataSerializer<Integer> INTEGER_SERIALIZER = new EntityDataSerializer<>() {
        @Override
        public StreamCodec<? super RegistryFriendlyByteBuf, Integer> codec() {
            throw new UnsupportedOperationException("packDirty does not encode values");
        }

        @Override
        public Integer copy(Integer value) {
            return value;
        }
    };

    @Test
    void packsDirtyItemsInOrderAndScansEachItemTwiceForExactCapacity() {
        EntityDataAccessor<Integer> firstAccessor = new EntityDataAccessor<>(0, INTEGER_SERIALIZER);
        EntityDataAccessor<Integer> secondAccessor = new EntityDataAccessor<>(1, INTEGER_SERIALIZER);
        EntityDataAccessor<Integer> thirdAccessor = new EntityDataAccessor<>(2, INTEGER_SERIALIZER);
        CountingDataItem<Integer> first = new CountingDataItem<>(firstAccessor, 10);
        CountingDataItem<Integer> second = new CountingDataItem<>(secondAccessor, 20);
        CountingDataItem<Integer> third = new CountingDataItem<>(thirdAccessor, 30);
        SynchedEntityData data = new SynchedEntityData(
            new SyncedDataHolder() {
                @Override
                public void onSyncedDataUpdated(EntityDataAccessor<?> key) {
                }

                @Override
                public void onSyncedDataUpdated(List<SynchedEntityData.DataValue<?>> entries) {
                }
            },
            new SynchedEntityData.DataItem<?>[] {first, second, third}
        );

        data.markDirty(firstAccessor);
        data.markDirty(thirdAccessor);

        assertEquals(List.of(first.value(), third.value()), data.packDirty());
        assertFalse(data.isDirty());
        assertEquals(2, first.dirtyChecks);
        assertEquals(2, second.dirtyChecks);
        assertEquals(2, third.dirtyChecks);
        assertFalse(first.isDirty());
        assertFalse(second.isDirty());
        assertFalse(third.isDirty());
        assertEquals(3, first.dirtyChecks);
        assertEquals(3, second.dirtyChecks);
        assertEquals(3, third.dirtyChecks);
        assertNull(data.packDirty());
    }

    private static final class CountingDataItem<T> extends SynchedEntityData.DataItem<T> {
        private int dirtyChecks;

        private CountingDataItem(EntityDataAccessor<T> accessor, T value) {
            super(accessor, value);
        }

        @Override
        public boolean isDirty() {
            this.dirtyChecks++;
            return super.isDirty();
        }
    }
}

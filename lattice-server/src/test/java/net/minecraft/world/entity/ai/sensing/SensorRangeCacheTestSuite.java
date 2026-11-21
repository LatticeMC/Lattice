package net.minecraft.world.entity.ai.sensing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.targeting.TargetingConditions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class SensorRangeCacheTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void globalCachePreservesInterleavedRangesAndRawBits() throws Exception {
        final Sensor<?> first = mock(Sensor.class);
        final Sensor<?> second = mock(Sensor.class);
        final LivingEntity entity = mock(LivingEntity.class);
        final Method update = Sensor.class.getDeclaredMethod("updateTargetingConditionRanges", LivingEntity.class);
        update.setAccessible(true);
        final Field range = TargetingConditions.class.getDeclaredField("range");
        range.setAccessible(true);
        try {
            for (double value : new double[] {16, 16, 32, 32, 16, -0.0, 0.0,
                Double.NaN, Double.longBitsToDouble(0x7ff8000000000001L), Double.POSITIVE_INFINITY}) {
                when(entity.getAttributeValue(Attributes.FOLLOW_RANGE)).thenReturn(value);
                update.invoke(first, entity);
                update.invoke(second, entity);
                for (Field field : Sensor.class.getDeclaredFields()) {
                    if (field.getType() == TargetingConditions.class) {
                        field.setAccessible(true);
                        assertEquals(Double.doubleToRawLongBits(value),
                            Double.doubleToRawLongBits(range.getDouble(field.get(null))), field.getName());
                    }
                }
            }
        } finally {
            when(entity.getAttributeValue(Attributes.FOLLOW_RANGE)).thenReturn(16.0);
            update.invoke(first, entity);
        }
    }
}

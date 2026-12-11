package net.minecraft.world.entity.ai.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import java.util.AbstractList;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.SetLookAndInteract;
import net.minecraft.world.entity.ai.behavior.TradeWithVillager;
import net.minecraft.world.entity.ai.sensing.VillagerBabiesSensor;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerData;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class LeafVillagerOptimizationParityTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void findClosestFiltersBeforeVisibilityAndKeepsNearestVisibleMatch() throws ReflectiveOperationException {
        LivingEntity rejected = mock(LivingEntity.class);
        LivingEntity accepted = mock(LivingEntity.class);
        LivingEntity later = mock(LivingEntity.class);
        AtomicInteger visibilityChecks = new AtomicInteger();
        NearestVisibleLivingEntities entities = visibleEntities(
            List.of(rejected, accepted, later),
            target -> {
                visibilityChecks.incrementAndGet();
                return target == accepted || target == later;
            }
        );

        assertSame(
            accepted,
            entities.findClosest(target -> target != rejected).orElseThrow()
        );
        assertEquals(1, visibilityChecks.get(), "rejected candidates must not perform an LOS check");
    }

    @Test
    void findClosestReturnsImmediatelyForNoNearbyEntities() throws ReflectiveOperationException {
        AtomicInteger predicateChecks = new AtomicInteger();
        NearestVisibleLivingEntities entities = visibleEntities(new EmptyListThatOnlySupportsIsEmpty(), target -> {
            throw new AssertionError("empty nearby entity list must not evaluate visibility");
        });

        assertFalse(entities.findClosest(target -> {
            predicateChecks.incrementAndGet();
            return true;
        }).isPresent());
        assertEquals(0, predicateChecks.get());
    }

    @Test
    void setLookAndInteractRejectsWrongTypeBeforeDistanceCheck() {
        LivingEntity owner = mock(LivingEntity.class);
        LivingEntity wrongType = mock(LivingEntity.class);
        doReturn(EntityType.PIG).when(wrongType).getType();
        NearestVisibleLivingEntities nearby = new NearestVisibleLivingEntities(
            mock(ServerLevel.class),
            owner,
            List.of(wrongType)
        );
        List<MemoryModuleType<?>> memoryTypes = List.of(
            MemoryModuleType.LOOK_TARGET, MemoryModuleType.INTERACTION_TARGET, MemoryModuleType.NEAREST_VISIBLE_LIVING_ENTITIES
        );
        Brain<LivingEntity> brain = new Brain<>(memoryTypes, List.of(), ImmutableList.of(), () -> Brain.codec(memoryTypes, List.of()));
        doReturn(brain).when(owner).getBrain();
        brain.setMemory(MemoryModuleType.NEAREST_VISIBLE_LIVING_ENTITIES, nearby);

        assertFalse(SetLookAndInteract.create(EntityType.VILLAGER, 4).tryStart(mock(ServerLevel.class), owner, 0L));
        verify(wrongType).getType();
        verify(wrongType, never()).distanceToSqr(owner);
    }

    @Test
    void babyVillagerSensorMatchesFindAllSemantics() throws ReflectiveOperationException {
        LivingEntity adultVillager = entity(EntityType.VILLAGER, false);
        LivingEntity nonVillagerBaby = entity(EntityType.PIG, true);
        LivingEntity hiddenBabyVillager = entity(EntityType.VILLAGER, true);
        LivingEntity visibleBabyVillager = entity(EntityType.VILLAGER, true);
        NearestVisibleLivingEntities visibleEntities = visibleEntities(
            List.of(adultVillager, nonVillagerBaby, hiddenBabyVillager, visibleBabyVillager),
            target -> target == visibleBabyVillager
        );

        LivingEntity owner = mock(LivingEntity.class);
        @SuppressWarnings("unchecked")
        Brain<LivingEntity> brain = mock(Brain.class);
        doReturn(brain).when(owner).getBrain();
        doReturn(Optional.of(visibleEntities))
            .when(brain)
            .getMemory(MemoryModuleType.NEAREST_VISIBLE_LIVING_ENTITIES);

        Method method = VillagerBabiesSensor.class.getDeclaredMethod("getNearestVillagerBabies", LivingEntity.class);
        method.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<LivingEntity> actual = (List<LivingEntity>)method.invoke(new VillagerBabiesSensor(), owner);

        assertEquals(List.of(visibleBabyVillager), actual);
    }

    @Test
    void tradeAndFoodLoopsMatchTheirStreamDefinitions() throws ReflectiveOperationException {
        assertEquals(Set.of(Items.BREAD), invokeTradeItems());
        assertEquals(expectedFoodPoints(), invokeFoodPointCount());
    }

    private static LivingEntity entity(EntityType<?> type, boolean baby) {
        LivingEntity entity = mock(LivingEntity.class);
        doReturn(type).when(entity).getType();
        when(entity.isBaby()).thenReturn(baby);
        return entity;
    }

    private static NearestVisibleLivingEntities visibleEntities(
        List<LivingEntity> nearby,
        Predicate<LivingEntity> visibility
    ) throws ReflectiveOperationException {
        Constructor<NearestVisibleLivingEntities> constructor = NearestVisibleLivingEntities.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        NearestVisibleLivingEntities entities = constructor.newInstance();
        setField(entities, "nearbyEntities", nearby);
        setField(entities, "lineOfSightTest", visibility);
        return entities;
    }

    private static Set<Item> invokeTradeItems() throws ReflectiveOperationException {
        Villager requesting = mock(Villager.class);
        Villager offering = mock(Villager.class);
        VillagerData requestingData = villagerData(ImmutableSet.of(Items.CARROT));
        VillagerData offeringData = villagerData(ImmutableSet.of(Items.BREAD, Items.CARROT));
        when(requesting.getVillagerData()).thenReturn(requestingData);
        when(offering.getVillagerData()).thenReturn(offeringData);

        Method method = TradeWithVillager.class.getDeclaredMethod("figureOutWhatIAmWillingToTrade", Villager.class, Villager.class);
        method.setAccessible(true);
        @SuppressWarnings("unchecked")
        Set<Item> result = (Set<Item>)method.invoke(null, requesting, offering);
        return result;
    }

    private static VillagerData villagerData(ImmutableSet<Item> requestedItems) {
        @SuppressWarnings("unchecked")
        Holder<VillagerProfession> professionHolder = mock(Holder.class);
        VillagerProfession profession = mock(VillagerProfession.class);
        when(professionHolder.value()).thenReturn(profession);
        when(profession.requestedItems()).thenReturn(requestedItems);
        return new VillagerData(null, professionHolder, 1);
    }

    private static int invokeFoodPointCount() throws ReflectiveOperationException {
        Villager villager = mock(Villager.class);
        SimpleContainer inventory = mock(SimpleContainer.class);
        Map<Item, Integer> counts = Map.of(Items.BREAD, 3, Items.CARROT, 17, Items.POTATO, 4);
        when(villager.getInventory()).thenReturn(inventory);
        when(inventory.countItem(any(Item.class))).thenAnswer(invocation -> counts.getOrDefault(invocation.getArgument(0), 0));

        Method method = Villager.class.getDeclaredMethod("countFoodPointsInInventory");
        method.setAccessible(true);
        return (int)method.invoke(villager);
    }

    private static int expectedFoodPoints() throws ReflectiveOperationException {
        Field field = Villager.class.getDeclaredField("FOOD_POINTS");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<Item, Integer> foodPoints = (Map<Item, Integer>)field.get(null);
        Map<Item, Integer> counts = new HashMap<>(Map.of(Items.BREAD, 3, Items.CARROT, 17, Items.POTATO, 4));
        return foodPoints.entrySet().stream().mapToInt(entry -> counts.getOrDefault(entry.getKey(), 0) * entry.getValue()).sum();
    }

    private static void setField(Object target, String name, Object value) throws ReflectiveOperationException {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static final class EmptyListThatOnlySupportsIsEmpty extends AbstractList<LivingEntity> {
        @Override
        public boolean isEmpty() {
            return true;
        }

        @Override
        public LivingEntity get(int index) {
            throw new AssertionError("findClosest must return before reading an empty nearby-entity list");
        }

        @Override
        public int size() {
            throw new AssertionError("findClosest must return through the empty-list fast path");
        }
    }
}

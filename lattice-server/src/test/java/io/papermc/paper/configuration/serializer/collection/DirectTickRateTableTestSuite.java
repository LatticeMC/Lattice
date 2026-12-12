package io.papermc.paper.configuration.serializer.collection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import com.google.common.collect.ImmutableTable;
import com.google.common.collect.Table;
import com.latticemc.lattice.util.collection.DirectLookupTable;
import io.leangen.geantyref.TypeToken;
import io.papermc.paper.configuration.ConfigurationLoaders;
import io.papermc.paper.configuration.WorldConfiguration;
import io.papermc.paper.configuration.mapping.InnerClassFieldDiscoverer;
import io.papermc.paper.configuration.serializer.collection.map.MapSerializer;
import io.papermc.paper.configuration.serializer.registry.RegistryValueSerializer;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.EntityType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.spongepowered.configurate.ConfigurationNode;
import org.spongepowered.configurate.loader.HeaderMode;
import org.spongepowered.configurate.objectmapping.ObjectMapper;
import org.spongepowered.configurate.yaml.YamlConfigurationLoader;

class DirectTickRateTableTestSuite {
    private static final TypeToken<Table<EntityType<?>, String, Integer>> TABLE_TYPE = new TypeToken<>() {};
    private static final String MULTI_ROW_YAML = """
        tick-rates:
          sensor:
            zombie:
              zeta: 9
              alpha: 3
            villager:
              secondarypoisensor: 40
              alpha: 11
            allay:
              zeta: 7
              alpha: 2
          behavior:
            zombie:
              beta: 8
              alpha: 4
            villager:
              zeta: 21
              validatenearbypoi: -1
        """;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void actualTickRateInitializersKeepTheirDefaultsAndIndependentMutableTables() {
        WorldConfiguration outer = mock(WorldConfiguration.class);
        WorldConfiguration.TickRates first = outer.new TickRates();
        WorldConfiguration.TickRates second = outer.new TickRates();

        assertDefaults(first);
        assertDefaults(second);
        assertNotSame(first.sensor, first.behavior);
        assertNotSame(first.sensor, second.sensor);
        assertNotSame(first.behavior, second.behavior);

        first.sensor.put(EntityType.VILLAGER, "secondarypoisensor", 12);
        first.behavior.clear();
        assertDefaults(second);
    }

    @Test
    void missingTickRateSectionOrFieldsKeepTheActualDefaultsAcrossYamlRoundTrip() throws IOException {
        for (String yaml : List.of("", "tick-rates:\n  grass-spread: 7\n")) {
            Loaded loaded = load(yaml);
            assertDefaults(loaded.rates());
            assertEquals(yaml.isEmpty() ? 1 : 7, loaded.rates().grassSpread);
            Loaded restored = roundTrip(loaded);
            assertDefaults(restored.rates());
            assertEquals(loaded.rates().grassSpread, restored.rates().grassSpread);
        }
    }

    @Test
    void aPresentTableReplacesOnlyItsFieldAndDoesNotMergeDefaultCells() throws IOException {
        Loaded sensorOnly = load("""
            tick-rates:
              sensor:
                allay:
                  custom: 6
            """);
        assertDirect(sensorOnly.rates().sensor);
        assertEquals(ImmutableTable.of(EntityType.ALLAY, "custom", 6), sensorOnly.rates().sensor);
        assertEquals(ImmutableTable.of(EntityType.VILLAGER, "validatenearbypoi", -1), sensorOnly.rates().behavior);
        assertDirect(sensorOnly.rates().behavior);
        assertEquals(sensorOnly.rates().sensor, roundTrip(sensorOnly).rates().sensor);

        Loaded behaviorOnly = load("""
            tick-rates:
              behavior:
                zombie:
                  custom: 8
            """);
        assertEquals(ImmutableTable.of(EntityType.VILLAGER, "secondarypoisensor", 40), behaviorOnly.rates().sensor);
        assertEquals(ImmutableTable.of(EntityType.ZOMBIE, "custom", 8), behaviorOnly.rates().behavior);
        assertDirect(behaviorOnly.rates().sensor);
        assertDirect(behaviorOnly.rates().behavior);
        assertEquals(behaviorOnly.rates().behavior, roundTrip(behaviorOnly).rates().behavior);
    }

    @Test
    void explicitEmptyMappingsDeserializeToIndependentMutableTables() throws IOException {
        Loaded loaded = load("""
            tick-rates:
              sensor: {}
              behavior: {}
            """);
        assertDirect(loaded.rates().sensor);
        assertDirect(loaded.rates().behavior);
        assertTrue(loaded.rates().sensor.isEmpty());
        assertTrue(loaded.rates().behavior.isEmpty());
        assertNotSame(loaded.rates().sensor, loaded.rates().behavior);

        loaded.rates().sensor.put(EntityType.VILLAGER, "custom", 5);
        loaded.rates().behavior.put(EntityType.ZOMBIE, "custom", -1);
        assertEquals(5, loaded.rates().sensor.get(EntityType.VILLAGER, "custom"));
        assertEquals(-1, loaded.rates().behavior.get(EntityType.ZOMBIE, "custom"));
    }

    @Test
    void multipleRowsAndColumnsFollowTheNaturalLoaderOrderAndRoundTrip() throws IOException {
        Loaded loaded = load(MULTI_ROW_YAML);
        assertDirect(loaded.rates().sensor);
        assertDirect(loaded.rates().behavior);
        assertEquals(6, loaded.rates().sensor.size());
        assertEquals(4, loaded.rates().behavior.size());
        assertEquals(List.of(EntityType.ALLAY, EntityType.VILLAGER, EntityType.ZOMBIE), new ArrayList<>(loaded.rates().sensor.rowKeySet()));
        assertEquals(List.of("alpha", "zeta"), new ArrayList<>(loaded.rates().sensor.row(EntityType.ALLAY).keySet()));
        assertEquals(List.of("alpha", "secondarypoisensor"), new ArrayList<>(loaded.rates().sensor.row(EntityType.VILLAGER).keySet()));
        assertEquals(2, loaded.rates().sensor.get(EntityType.ALLAY, "alpha"));
        assertEquals(7, loaded.rates().sensor.get(EntityType.ALLAY, "zeta"));
        assertEquals(11, loaded.rates().sensor.get(EntityType.VILLAGER, "alpha"));
        assertEquals(40, loaded.rates().sensor.get(EntityType.VILLAGER, "secondarypoisensor"));
        assertEquals(3, loaded.rates().sensor.get(EntityType.ZOMBIE, "alpha"));
        assertEquals(9, loaded.rates().sensor.get(EntityType.ZOMBIE, "zeta"));
        assertEquals(21, loaded.rates().behavior.get(EntityType.VILLAGER, "zeta"));
        assertEquals(-1, loaded.rates().behavior.get(EntityType.VILLAGER, "validatenearbypoi"));
        assertEquals(4, loaded.rates().behavior.get(EntityType.ZOMBIE, "alpha"));
        assertEquals(8, loaded.rates().behavior.get(EntityType.ZOMBIE, "beta"));
        assertNull(loaded.rates().sensor.get(EntityType.ALLAY, "missing"));

        Loaded restored = roundTrip(loaded);
        assertEquals(loaded.rates().sensor, restored.rates().sensor);
        assertEquals(loaded.rates().behavior, restored.rates().behavior);
        assertNotSame(loaded.rates().sensor, restored.rates().sensor);
        assertDirect(restored.rates().sensor);
        assertDirect(restored.rates().behavior);
        assertEquals(List.of("allay", "villager", "zombie"), new ArrayList<>(restored.node().node("tick-rates", "sensor").childrenMap().keySet()));
        assertEquals(List.of("alpha", "zeta"), new ArrayList<>(restored.node().node("tick-rates", "sensor", "allay").childrenMap().keySet()));
    }

    @Test
    void changedDeletedAndReinsertedEntriesSurviveSerializationToAFreshNode() throws IOException {
        Loaded loaded = load(MULTI_ROW_YAML);
        Table<EntityType<?>, String, Integer> sensor = loaded.rates().sensor;
        Table<EntityType<?>, String, Integer> behavior = loaded.rates().behavior;
        sensor.put(EntityType.VILLAGER, "secondarypoisensor", 17);
        sensor.row(EntityType.VILLAGER).put("extra", 19);
        sensor.column("alpha").remove(EntityType.ALLAY);
        sensor.rowMap().remove(EntityType.ZOMBIE);
        sensor.put(EntityType.ZOMBIE, "reinserted", 13);
        sensor.remove(EntityType.ALLAY, "zeta");
        sensor.put(EntityType.ALLAY, "zeta", 77);
        behavior.row(EntityType.VILLAGER).remove("validatenearbypoi");
        behavior.rowMap().remove(EntityType.ZOMBIE);
        behavior.put(EntityType.ZOMBIE, "new", 37);
        assertEquals(List.of(EntityType.VILLAGER, EntityType.ZOMBIE, EntityType.ALLAY), new ArrayList<>(sensor.rowKeySet()));

        Loaded restored = roundTrip(loaded);
        assertEquals(sensor, restored.rates().sensor);
        assertEquals(behavior, restored.rates().behavior);
        assertDirect(restored.rates().sensor);
        assertDirect(restored.rates().behavior);
        assertEquals(17, restored.rates().sensor.get(EntityType.VILLAGER, "secondarypoisensor"));
        assertEquals(19, restored.rates().sensor.get(EntityType.VILLAGER, "extra"));
        assertEquals(77, restored.rates().sensor.get(EntityType.ALLAY, "zeta"));
        assertFalse(restored.rates().sensor.contains(EntityType.ALLAY, "alpha"));
        assertFalse(restored.rates().sensor.contains(EntityType.ZOMBIE, "alpha"));
        assertFalse(restored.rates().behavior.contains(EntityType.VILLAGER, "validatenearbypoi"));
        assertEquals(List.of(EntityType.ALLAY, EntityType.VILLAGER, EntityType.ZOMBIE), new ArrayList<>(restored.rates().sensor.rowKeySet()));
        assertTrue(restored.node().node("tick-rates", "sensor", "allay", "alpha").virtual());
        assertTrue(restored.node().node("tick-rates", "behavior", "villager", "validatenearbypoi").virtual());
    }

    @Test
    void emptyValueOverloadsKeepTheirExistingBehaviorAndEmptySerializeWritesNothing() throws IOException {
        YamlConfigurationLoader loader = loaderBuilder().source(() -> new BufferedReader(new StringReader(""))).build();
        ConfigurationNode root = loader.load();
        TableSerializer serializer = new TableSerializer();
        Table<?, ?, ?> emptyValue = serializer.emptyValue(TABLE_TYPE.getType(), root.options());
        assertInstanceOf(ImmutableTable.class, emptyValue);
        assertTrue(emptyValue.isEmpty());
        assertThrows(UnsupportedOperationException.class, emptyValue::clear);

        // Configurate uses Annotated.emptyValue, whose inherited implementation returns null.
        assertNull(serializer.emptyValue(TABLE_TYPE.getAnnotatedType(), root.options()));
        assertNull(root.node("missing").get(TABLE_TYPE));
        Table<?, ?, ?> explicitlyDeserialized = serializer.deserialize(TABLE_TYPE.getAnnotatedType(), root.node("direct"));
        assertInstanceOf(DirectLookupTable.class, explicitlyDeserialized);
        assertTrue(explicitlyDeserialized.isEmpty());

        ConfigurationNode destination = loader.createNode();
        serializer.serialize(TABLE_TYPE.getAnnotatedType(), explicitlyDeserialized, destination.node("empty"));
        serializer.serialize(TABLE_TYPE.getAnnotatedType(), null, destination.node("null"));
        assertTrue(destination.node("empty").virtual());
        assertTrue(destination.node("null").virtual());
    }

    private static void assertDefaults(WorldConfiguration.TickRates rates) {
        assertDirect(rates.sensor);
        assertDirect(rates.behavior);
        assertEquals(ImmutableTable.of(EntityType.VILLAGER, "secondarypoisensor", 40), rates.sensor);
        assertEquals(ImmutableTable.of(EntityType.VILLAGER, "validatenearbypoi", -1), rates.behavior);
    }

    private static void assertDirect(Table<?, ?, ?> table) {
        assertInstanceOf(DirectLookupTable.class, table);
    }

    private static Loaded load(String yaml) throws IOException {
        WorldConfiguration outer = mock(WorldConfiguration.class);
        ObjectMapper.Factory factory = ObjectMapper.factoryBuilder()
            .addDiscoverer(InnerClassFieldDiscoverer.worldConfig(outer, List.of()))
            .build();
        // Discover the enclosing instance without loading unrelated world settings.
        factory.get(WorldConfiguration.class);
        ObjectMapper<WorldConfiguration.TickRates> mapper = factory.get(WorldConfiguration.TickRates.class);
        ConfigurationNode node = loaderBuilder()
            .source(() -> new BufferedReader(new StringReader(yaml)))
            .build()
            .load();
        return new Loaded(node, mapper, mapper.load(node.node("tick-rates")));
    }

    private static Loaded roundTrip(Loaded loaded) throws IOException {
        StringWriter output = new StringWriter();
        YamlConfigurationLoader loader = loaderBuilder()
            .sink(() -> new BufferedWriter(output))
            .build();
        ConfigurationNode destination = loader.createNode();
        // The existing serializer does not remove stale children from reused nodes.
        loaded.mapper().save(loaded.rates(), destination.node("tick-rates"));
        loader.save(destination);
        return load(output.toString());
    }

    private static YamlConfigurationLoader.Builder loaderBuilder() {
        return ConfigurationLoaders.naturallySorted()
            .headerMode(HeaderMode.NONE)
            .defaultOptions(options -> options.serializers(serializers -> serializers
                .register(new TypeToken<Table<?, ?, ?>>() {}, new TableSerializer())
                .register(MapSerializer.TYPE, new MapSerializer(false))
                .register(new RegistryValueSerializer<>(new TypeToken<EntityType<?>>() {},
                    RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY), Registries.ENTITY_TYPE, true))));
    }

    private record Loaded(ConfigurationNode node, ObjectMapper<WorldConfiguration.TickRates> mapper, WorldConfiguration.TickRates rates) {
    }
}

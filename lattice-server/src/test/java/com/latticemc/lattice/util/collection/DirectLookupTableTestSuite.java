package com.latticemc.lattice.util.collection;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.google.common.collect.HashBasedTable;
import com.google.common.collect.Table;
import com.google.common.collect.Tables;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class DirectLookupTableTestSuite {
    @Test
    void ordinaryLookupsAndTableMutationsMatchGuava() {
        Pair pair = new Pair();
        Object[] rows = {null, "missing", "r1", "r2", "solo", 42, new Object()};
        Object[] columns = {null, "missing", "c1", "c2", "only", 42L, new Object()};
        for (Object row : rows) {
            for (Object column : columns) {
                pair.apply("get " + row + "/" + column, state -> state.table.get(row, column));
                pair.apply("contains " + row + "/" + column, state -> state.table.contains(row, column));
            }
            pair.apply("containsRow " + row, state -> state.table.containsRow(row));
        }
        for (Object column : columns) {
            pair.apply("containsColumn " + column, state -> state.table.containsColumn(column));
        }
        pair.apply("containsValue null", state -> state.table.containsValue(null));
        pair.apply("containsValue hit", state -> state.table.containsValue(20));
        pair.apply("containsValue miss", state -> state.table.containsValue(-1));
        pair.apply("replace cell", state -> state.table.put("r2", "c2", 99));
        pair.apply("insert column", state -> state.table.put("r2", "new", 30));
        pair.apply("insert row", state -> state.table.put("new", "c2", 40));
        pair.apply("null row", state -> state.table.put(null, "c2", 1));
        pair.apply("null column", state -> state.table.put("r2", null, 1));
        pair.apply("null value", state -> state.table.put("r2", "c2", null));
        pair.apply("remove null row", state -> state.table.remove(null, "c2"));
        pair.apply("remove null column", state -> state.table.remove("r2", null));
        pair.apply("remove wrong row type", state -> state.table.remove(42, "c2"));
        pair.apply("remove wrong column type", state -> state.table.remove("r2", 42));
        pair.apply("remove missing", state -> state.table.remove("missing", "c2"));
        pair.apply("remove cell", state -> state.table.remove("r2", "c2"));
        pair.apply("reinsert column", state -> state.table.put("r2", "c2", 50));
        pair.apply("remove last cell in row", state -> state.table.remove("solo", "only"));
        pair.apply("reinsert row", state -> state.table.put("solo", "only", 60));
        pair.apply("putAll", state -> {
            state.table.putAll(reloadData());
            return null;
        });
        pair.apply("clear", state -> {
            state.table.clear();
            return null;
        });
        pair.apply("put after clear", state -> state.table.put("r2", "c2", 70));
        pair.apply("putAll after clear", state -> {
            state.table.putAll(reloadData());
            return null;
        });
    }

    @Test
    void getMatchesSafeGetForKeysThrowingClassCastOrNullPointerExceptions() {
        Pair pair = new Pair();
        for (Failure failure : Failure.values()) {
            for (boolean fromHashCode : new boolean[]{true, false}) {
                Object row = new ThrowingKey("r2".hashCode(), fromHashCode, failure);
                Object column = new ThrowingKey("c2".hashCode(), fromHashCode, failure);
                String label = failure + (fromHashCode ? " hashCode" : " equals");
                pair.apply(label + " row", state -> state.table.get(row, "c2"));
                pair.apply(label + " column", state -> state.table.get("r2", column));
                pair.apply(label + " both", state -> state.table.get(row, column));
                pair.apply(label + " null column short circuit", state -> state.table.get(row, null));
                pair.apply(label + " null row short circuit", state -> state.table.get(null, column));
                pair.apply(label + " absent row short circuit", state -> state.table.get("missing", column));
            }
        }
    }

    @Test
    void rowColumnAndOuterMapMutationsMatchGuavaSupportAndRejection() {
        exerciseMap("row", state -> state.table.row("r2"), "c2", 91, 92);
        exerciseMap("column", state -> state.table.column("c2"), "r2", 91, 92);
        exerciseMap("rowMap", state -> state.table.rowMap(), "r2",
            orderedMap("replacement", 91), orderedMap("added", 92));
        exerciseMap("columnMap", state -> state.table.columnMap(), "c2",
            orderedMap("replacement", 91), orderedMap("added", 92));
        exerciseMap("rowMap nested row", state -> state.table.rowMap().get("r2"), "c2", 91, 92);
        exerciseMap("columnMap nested column", state -> state.table.columnMap().get("c2"), "r2", 91, 92);
    }

    @Test
    void cellValueAndKeySetMutationsMatchGuava() {
        for (NamedOperation operation : collectionOperations()) {
            new Pair().apply(operation.name(), operation.operation());
        }
    }

    @Test
    void removeAndReinsertThroughViewsPreservesEveryIterationOrder() {
        Pair pair = new Pair();
        pair.apply("remove row through rowMap", state -> state.table.rowMap().remove("r2"));
        pair.apply("reinsert row", state -> state.table.put("r2", "c2", 81));
        pair.apply("append column in reinserted row", state -> state.table.row("r2").put("c1", 82));
        pair.apply("remove column through columnMap", state -> state.table.columnMap().remove("c2"));
        pair.apply("reinsert column in early row", state -> state.table.column("c2").put("r1", 83));
        pair.apply("append column in late row", state -> state.table.column("c2").put("r2", 84));
        pair.apply("remove last cell through row", state -> state.table.row("solo").remove("only"));
        pair.apply("reinsert through column", state -> state.table.column("only").put("solo", 85));
        pair.apply("row key iterator remove", state -> removeFirst(state.table.rowKeySet()));
        pair.apply("column key iterator remove", state -> removeFirst(state.table.columnKeySet()));
        pair.apply("reinsert after key removals", state -> state.table.put("r2", "c2", 86));
    }

    @Test
    void orderedCellAndSerializerTraversalSnapshotsCanRebuildBothTables() {
        Pair pair = new Pair();
        pair.apply("remove first row", state -> state.table.rowMap().remove("r2"));
        pair.apply("reinsert row with different column order", state -> state.table.put("r2", "c3", 61));
        pair.apply("append column", state -> state.table.put("r2", "c1", 62));
        pair.apply("remove shared column", state -> state.table.columnMap().remove("c2"));
        pair.apply("reinsert shared column", state -> state.table.put("r1", "c2", 63));
        assertRebuilds("mutated", pair);
        reload(pair);
        assertRebuilds("reloaded", pair);
    }

    @Test
    void retainedViewsMatchGuavaAfterClearAndPutAllIntoTheSameInstance() {
        List<NamedOperation> operations = new ArrayList<>();
        addRetainedMapOperations(operations, "cached row", state -> state.row, "c2", 201);
        addRetainedMapOperations(operations, "previously uninitialized row", state -> state.lazyRow, "c3", 202);
        addRetainedMapOperations(operations, "previously absent row", state -> state.absentRow, "c2", 203);
        addRetainedMapOperations(operations, "cached rowMap row", state -> state.nestedRow, "c2", 204);
        addRetainedMapOperations(operations, "column", state -> state.column, "r2", 205);
        addRetainedMapOperations(operations, "cached columnMap column", state -> state.nestedColumn, "r2", 206);
        addRetainedMapOperations(operations, "rowMap", state -> state.rowMap, "r2", orderedMap("added", 207));
        addRetainedMapOperations(operations, "columnMap", state -> state.columnMap, "c2", orderedMap("added", 208));
        operations.addAll(retainedCollectionOperations());
        for (NamedOperation operation : operations) {
            Pair pair = new Pair();
            reload(pair);
            pair.apply("after reload: " + operation.name(), operation.operation());
            pair.apply("remove row after retained view mutation", state -> state.table.rowMap().remove("r2"));
            pair.apply("reinsert row after retained view mutation", state -> state.table.put("r2", "c2", 301));
            pair.apply("remove its last cell", state -> state.table.remove("r2", "c2"));
            pair.apply("reinsert through retained column", state -> state.column.put("r2", 302));
            pair.apply("read through retained row", state -> state.row.get("c2"));
        }
    }

    @Test
    void retainedViewsMatchGuavaAcrossRepeatedRemovalReinsertionAndReload() {
        Pair pair = new Pair();
        reload(pair);
        pair.apply("remove row via retained rowMap", state -> state.rowMap.remove("r2"));
        pair.apply("write to retained cached row", state -> state.row.put("c4", 401));
        pair.apply("reinsert via retained column", state -> state.column.put("r2", 402));
        pair.apply("remove via retained nested row", state -> state.nestedRow.remove("c2"));
        pair.apply("remove last cell via fresh row", state -> {
            state.table.row("r2").clear();
            return null;
        });
        pair.apply("reinsert via previously lazy row", state -> state.lazyRow.put("c2", 403));
        pair.apply("clear via retained cellSet", state -> {
            state.cells.clear();
            return null;
        });
        pair.apply("restore through old row after empty table", state -> state.row.put("c2", 404));
        reload(pair);
        pair.apply("clear through old columnMap", state -> {
            state.columnMap.clear();
            return null;
        });
        pair.apply("restore through old column", state -> state.column.put("r2", 405));
        pair.apply("remove final cell through retained values", state -> state.values.remove(405));
        pair.apply("reinsert after final cell removal", state -> state.table.put("r2", "c2", 406));
    }

    private static <V> void exerciseMap(
        String name, Function<State, Map<String, V>> view, String existing, V replacement, V added
    ) {
        List<MapOperation<V>> operations = List.of(
            new MapOperation<>("get", map -> map.get(existing)),
            new MapOperation<>("get null", map -> map.get(null)),
            new MapOperation<>("get wrong type", map -> map.get(42)),
            new MapOperation<>("put existing", map -> map.put(existing, replacement)),
            new MapOperation<>("put new", map -> map.put("added", added)),
            new MapOperation<>("put null key", map -> map.put(null, added)),
            new MapOperation<>("put null value", map -> map.put(existing, null)),
            new MapOperation<>("putAll", map -> {
                Map<String, V> entries = new LinkedHashMap<>();
                entries.put(existing, replacement);
                entries.put("added", added);
                map.putAll(entries);
                return null;
            }),
            new MapOperation<>("remove existing", map -> map.remove(existing)),
            new MapOperation<>("remove missing", map -> map.remove("missing")),
            new MapOperation<>("remove null", map -> map.remove(null)),
            new MapOperation<>("remove wrong type", map -> map.remove(42)),
            new MapOperation<>("clear", map -> {
                map.clear();
                return null;
            }),
            new MapOperation<>("entry setValue", map -> map.entrySet().iterator().next().setValue(replacement)),
            new MapOperation<>("entry setValue null", map -> map.entrySet().iterator().next().setValue(null)),
            new MapOperation<>("entry iterator remove", map -> removeFirst(map.entrySet())),
            new MapOperation<>("key iterator remove", map -> removeFirst(map.keySet())),
            new MapOperation<>("value iterator remove", map -> removeFirst(map.values())),
            new MapOperation<>("iterator remove before next", map -> {
                map.entrySet().iterator().remove();
                return null;
            }),
            new MapOperation<>("keySet remove", map -> map.keySet().remove(existing)),
            new MapOperation<>("values remove", map -> map.values().remove(map.get(existing))),
            new MapOperation<>("entrySet remove", map ->
                map.entrySet().remove(Map.entry(existing, map.get(existing)))),
            new MapOperation<>("keySet add", map -> map.keySet().add("added")),
            new MapOperation<>("values add", map -> map.values().add(added)),
            new MapOperation<>("entrySet add", map -> map.entrySet().add(Map.entry("added", added)))
        );
        for (MapOperation<V> operation : operations) {
            new Pair().apply(name + ": " + operation.name(),
                state -> operation.operation().apply(view.apply(state)));
        }
    }

    private static <V> void addRetainedMapOperations(
        List<NamedOperation> operations, String name, Function<State, Map<String, V>> view, String existing, V value
    ) {
        operations.add(new NamedOperation(name + " read", state -> view.apply(state).get(existing)));
        operations.add(new NamedOperation(name + " put", state -> view.apply(state).put("added", value)));
        operations.add(new NamedOperation(name + " replace", state -> view.apply(state).put(existing, value)));
        operations.add(new NamedOperation(name + " remove", state -> view.apply(state).remove(existing)));
        operations.add(new NamedOperation(name + " clear", state -> {
            view.apply(state).clear();
            return null;
        }));
        operations.add(new NamedOperation(name + " entry setValue",
            state -> view.apply(state).entrySet().iterator().next().setValue(value)));
        operations.add(new NamedOperation(name + " entry iterator remove",
            state -> removeFirst(view.apply(state).entrySet())));
        operations.add(new NamedOperation(name + " key iterator remove",
            state -> removeFirst(view.apply(state).keySet())));
        operations.add(new NamedOperation(name + " value iterator remove",
            state -> removeFirst(view.apply(state).values())));
    }

    private static List<NamedOperation> collectionOperations() {
        return List.of(
            new NamedOperation("cellSet remove hit", state -> state.table.cellSet().remove(Tables.immutableCell("r2", "c2", 20))),
            new NamedOperation("cellSet remove wrong value", state -> state.table.cellSet().remove(Tables.immutableCell("r2", "c2", -1))),
            new NamedOperation("cellSet iterator remove", state -> removeFirst(state.table.cellSet())),
            new NamedOperation("cellSet add", state -> state.table.cellSet().add(Tables.immutableCell("new", "new", 90))),
            new NamedOperation("cellSet clear", state -> {
                state.table.cellSet().clear();
                return null;
            }),
            new NamedOperation("values remove duplicate", state -> state.table.values().remove(20)),
            new NamedOperation("values remove miss", state -> state.table.values().remove(-1)),
            new NamedOperation("values iterator remove", state -> removeFirst(state.table.values())),
            new NamedOperation("values add", state -> state.table.values().add(90)),
            new NamedOperation("values clear", state -> {
                state.table.values().clear();
                return null;
            }),
            new NamedOperation("rowKeySet remove", state -> state.table.rowKeySet().remove("r2")),
            new NamedOperation("rowKeySet iterator remove", state -> removeFirst(state.table.rowKeySet())),
            new NamedOperation("rowKeySet add", state -> state.table.rowKeySet().add("new")),
            new NamedOperation("rowKeySet clear", state -> {
                state.table.rowKeySet().clear();
                return null;
            }),
            new NamedOperation("columnKeySet remove", state -> state.table.columnKeySet().remove("c2")),
            new NamedOperation("columnKeySet iterator remove", state -> removeFirst(state.table.columnKeySet())),
            new NamedOperation("columnKeySet add", state -> state.table.columnKeySet().add("new")),
            new NamedOperation("columnKeySet clear", state -> {
                state.table.columnKeySet().clear();
                return null;
            })
        );
    }

    private static List<NamedOperation> retainedCollectionOperations() {
        return List.of(
            new NamedOperation("retained cellSet remove", state -> state.cells.remove(Tables.immutableCell("r2", "c2", 120))),
            new NamedOperation("retained cellSet iterator remove", state -> removeFirst(state.cells)),
            new NamedOperation("retained cellSet clear", state -> {
                state.cells.clear();
                return null;
            }),
            new NamedOperation("retained values remove", state -> state.values.remove(120)),
            new NamedOperation("retained values iterator remove", state -> removeFirst(state.values)),
            new NamedOperation("retained values clear", state -> {
                state.values.clear();
                return null;
            }),
            new NamedOperation("retained row keys remove", state -> state.rowKeys.remove("r2")),
            new NamedOperation("retained row keys iterator remove", state -> removeFirst(state.rowKeys)),
            new NamedOperation("retained column keys remove", state -> state.columnKeys.remove("c2")),
            new NamedOperation("retained column keys iterator remove", state -> removeFirst(state.columnKeys))
        );
    }

    private static void reload(Pair pair) {
        pair.apply("reload clear", state -> {
            state.table.clear();
            return null;
        });
        pair.apply("reload putAll", state -> {
            state.table.putAll(reloadData());
            return null;
        });
        pair.apply("observe previously uninitialized row after reload", state -> {
            state.observeLazyRow = true;
            return state.lazyRow.get("c3");
        });
    }

    private static Table<String, String, Integer> seedData() {
        Table<String, String, Integer> table = HashBasedTable.create();
        table.put("r2", "c2", 20);
        table.put("r1", "c3", 13);
        table.put("r2", "c1", 21);
        table.put("r3", "c2", 20);
        table.put("r1", "c2", 12);
        table.put("solo", "only", 9);
        return table;
    }

    private static Table<String, String, Integer> reloadData() {
        Table<String, String, Integer> table = HashBasedTable.create();
        table.put("r3", "c3", 133);
        table.put("r2", "c2", 120);
        table.put("r2", "c4", 124);
        table.put("r4", "c2", 120);
        table.put("missing", "c2", 150);
        return table;
    }

    private static Map<String, Integer> orderedMap(String key, int value) {
        Map<String, Integer> map = new LinkedHashMap<>();
        map.put(key, value);
        return map;
    }

    private static Object removeFirst(Collection<?> collection) {
        Iterator<?> iterator = collection.iterator();
        Object first = freeze(iterator.next());
        iterator.remove();
        return first;
    }

    private static void assertRebuilds(String label, Pair pair) {
        List<CellData> expectedCells = orderedCells(pair.expected.table);
        List<CellData> actualCells = orderedCells(pair.actual.table);
        assertEquals(expectedCells, actualCells, label + " ordered cellSet payload");
        List<RowData> expectedRows = serializerRows(pair.expected.table);
        List<RowData> actualRows = serializerRows(pair.actual.table);
        assertEquals(expectedRows, actualRows, label + " rowKeySet + row(key) payload");
        assertRestored(label + " from cellSet", pair.expected.table, expectedCells, actualCells);
        List<CellData> expectedRowCells = flattenRows(expectedRows);
        List<CellData> actualRowCells = flattenRows(actualRows);
        assertEquals(expectedCells, expectedRowCells, label + " cell and serializer traversal order");
        assertEquals(actualCells, actualRowCells, label + " direct table traversal order");
        assertRestored(label + " from serializer traversal", pair.expected.table, expectedRowCells, actualRowCells);
    }

    private static void assertRestored(
        String label, Table<String, String, Integer> original, List<CellData> expectedCells, List<CellData> actualCells
    ) {
        Table<String, String, Integer> expected = HashBasedTable.create();
        Table<String, String, Integer> actual = DirectLookupTable.create();
        for (CellData cell : expectedCells) {
            expected.put(cell.row(), cell.column(), cell.value());
        }
        for (CellData cell : actualCells) {
            actual.put(cell.row(), cell.column(), cell.value());
        }
        assertEquals(snapshot(original), snapshot(expected), label + " reference rebuild");
        assertTables(label, expected, actual);
    }

    private static List<CellData> orderedCells(Table<String, String, Integer> table) {
        List<CellData> cells = new ArrayList<>();
        for (Table.Cell<String, String, Integer> cell : table.cellSet()) {
            cells.add(new CellData(cell.getRowKey(), cell.getColumnKey(), cell.getValue()));
        }
        return cells;
    }

    private static List<RowData> serializerRows(Table<String, String, Integer> table) {
        List<RowData> rows = new ArrayList<>();
        // Mirror Paper's traversal only; this is a detached payload, not a serializer implementation.
        for (String row : table.rowKeySet()) {
            List<ColumnData> columns = new ArrayList<>();
            for (Map.Entry<String, Integer> column : table.row(row).entrySet()) {
                columns.add(new ColumnData(column.getKey(), column.getValue()));
            }
            rows.add(new RowData(row, columns));
        }
        return rows;
    }

    private static List<CellData> flattenRows(List<RowData> rows) {
        List<CellData> cells = new ArrayList<>();
        for (RowData row : rows) {
            for (ColumnData column : row.columns()) {
                cells.add(new CellData(row.row(), column.column(), column.value()));
            }
        }
        return cells;
    }

    private static Object freeze(Object value) {
        if (value instanceof Map<?, ?> map) {
            List<Object> entries = new ArrayList<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                entries.add(freeze(entry));
            }
            return entries;
        }
        if (value instanceof Map.Entry<?, ?> entry) {
            return new EntryData(freeze(entry.getKey()), freeze(entry.getValue()));
        }
        if (value instanceof Table.Cell<?, ?, ?> cell) {
            return new CellValue(cell.getRowKey(), cell.getColumnKey(), cell.getValue());
        }
        if (value instanceof Collection<?> collection) {
            List<Object> elements = new ArrayList<>();
            for (Object element : collection) {
                elements.add(freeze(element));
            }
            return elements;
        }
        return value;
    }

    private static TableSnapshot snapshot(Table<String, String, Integer> table) {
        return new TableSnapshot(
            table.size(), table.isEmpty(), new ArrayList<>(table.rowKeySet()), new ArrayList<>(table.columnKeySet()),
            orderedCells(table), new ArrayList<>(table.values()), freeze(table.rowMap()), freeze(table.columnMap()),
            serializerRows(table)
        );
    }

    private static void assertTables(
        String label, Table<String, String, Integer> expected, Table<String, String, Integer> actual
    ) {
        assertEquals(snapshot(expected), snapshot(actual), label + " complete ordered table snapshot");
        assertEquals(expected, actual, label + " table equals");
        assertEquals(actual, expected, label + " symmetric table equals");
        assertEquals(expected.hashCode(), actual.hashCode(), label + " table hashCode");
        assertLookupMatrix(label, expected, actual);
        for (String row : expected.rowKeySet()) {
            assertMapOrder(label + " row " + row, expected.row(row), actual.row(row));
        }
        for (String column : expected.columnKeySet()) {
            assertMapOrder(label + " column " + column, expected.column(column), actual.column(column));
        }
        assertMapOrder(label + " rowMap", expected.rowMap(), actual.rowMap());
        assertMapOrder(label + " columnMap", expected.columnMap(), actual.columnMap());
    }

    private static void assertLookupMatrix(
        String label, Table<String, String, Integer> expected, Table<String, String, Integer> actual
    ) {
        // Keep removed keys in the matrix: delegate snapshots alone cannot detect stale direct backing data.
        Set<Object> rows = new LinkedHashSet<>(List.of(
            "r1", "r2", "r3", "r4", "solo", "missing", "new", "added", "replacement", "absent-row"
        ));
        Set<Object> columns = new LinkedHashSet<>(List.of(
            "c1", "c2", "c3", "c4", "only", "missing", "new", "added", "replacement", "absent-column"
        ));
        rows.addAll(expected.rowKeySet());
        rows.addAll(actual.rowKeySet());
        columns.addAll(expected.columnKeySet());
        columns.addAll(actual.columnKeySet());
        rows.add(null);
        rows.add(42);
        columns.add(null);
        columns.add(42L);
        for (Object row : rows) {
            for (Object column : columns) {
                assertEquals(expected.get(row, column), actual.get(row, column), label + " get " + row + "/" + column);
            }
        }
    }

    private static void assertMapOrder(String label, Map<?, ?> expected, Map<?, ?> actual) {
        assertEquals(freeze(expected.entrySet()), freeze(actual.entrySet()), label + " entrySet order");
        assertEquals(freeze(expected.keySet()), freeze(actual.keySet()), label + " keySet order");
        assertEquals(freeze(expected.values()), freeze(actual.values()), label + " values order");
    }

    private static Outcome invoke(Operation operation, State state) {
        try {
            // Freeze a removed map or entry before the other operation or later mutations can affect it.
            return new Outcome(freeze(operation.apply(state)), null);
        } catch (RuntimeException exception) {
            return new Outcome(null, exception.getClass());
        }
    }

    private static final class Pair {
        private final State expected;
        private final State actual;

        private Pair() {
            Table<String, String, Integer> reference = HashBasedTable.create();
            Table<String, String, Integer> direct = DirectLookupTable.create();
            reference.putAll(seedData());
            direct.putAll(seedData());
            this.expected = new State(reference);
            this.actual = new State(direct);
            assertParity("initial");
        }

        private void apply(String label, Operation operation) {
            Outcome expectedResult = invoke(operation, this.expected);
            Outcome actualResult = invoke(operation, this.actual);
            assertEquals(expectedResult, actualResult, label + " return value or exception class");
            assertParity(label);
        }

        private void assertParity(String label) {
            assertTables(label, this.expected.table, this.actual.table);
            assertEquals(this.expected.retainedSnapshot(), this.actual.retainedSnapshot(), label + " retained views");
        }
    }

    private static final class State {
        private final Table<String, String, Integer> table;
        private final Map<String, Integer> row;
        private final Map<String, Integer> lazyRow;
        private final Map<String, Integer> absentRow;
        private final Map<String, Integer> column;
        private final Map<String, Map<String, Integer>> rowMap;
        private final Map<String, Map<String, Integer>> columnMap;
        private final Map<String, Integer> nestedRow;
        private final Map<String, Integer> nestedColumn;
        private final Set<Table.Cell<String, String, Integer>> cells;
        private final Collection<Integer> values;
        private final Set<String> rowKeys;
        private final Set<String> columnKeys;
        private boolean observeLazyRow;

        private State(Table<String, String, Integer> table) {
            this.table = table;
            this.row = table.row("r2");
            this.lazyRow = table.row("r3");
            this.absentRow = table.row("missing");
            this.column = table.column("c2");
            this.rowMap = table.rowMap();
            this.columnMap = table.columnMap();
            this.nestedRow = this.rowMap.get("r2");
            this.nestedColumn = this.columnMap.get("c2");
            this.cells = table.cellSet();
            this.values = table.values();
            this.rowKeys = table.rowKeySet();
            this.columnKeys = table.columnKeySet();
            this.row.size();
            this.absentRow.size();
            this.nestedRow.size();
            this.nestedColumn.size();
        }

        private List<Object> retainedSnapshot() {
            List<Object> snapshot = new ArrayList<>();
            // Observing Row can initialize its cached backing map. Leave lazyRow untouched until reload.
            snapshot.add(retainedMapSnapshot(this.row));
            snapshot.add(this.observeLazyRow ? retainedMapSnapshot(this.lazyRow) : "unobserved");
            snapshot.add(retainedMapSnapshot(this.absentRow));
            snapshot.add(retainedMapSnapshot(this.column));
            snapshot.add(retainedMapSnapshot(this.rowMap));
            snapshot.add(retainedMapSnapshot(this.columnMap));
            snapshot.add(retainedMapSnapshot(this.nestedRow));
            snapshot.add(retainedMapSnapshot(this.nestedColumn));
            snapshot.add(freeze(this.cells));
            snapshot.add(freeze(this.values));
            snapshot.add(freeze(this.rowKeys));
            snapshot.add(freeze(this.columnKeys));
            return snapshot;
        }

        private static List<Object> retainedMapSnapshot(Map<?, ?> map) {
            return List.of(map.size(), map.isEmpty(), freeze(map.entrySet()), freeze(map.keySet()), freeze(map.values()));
        }
    }

    @FunctionalInterface
    private interface Operation {
        Object apply(State state);
    }

    private record NamedOperation(String name, Operation operation) {}

    private record MapOperation<V>(String name, Function<Map<String, V>, Object> operation) {}

    private record Outcome(Object value, Class<? extends RuntimeException> exception) {}

    private record EntryData(Object key, Object value) {}

    private record CellValue(Object row, Object column, Object value) {}

    private record CellData(String row, String column, Integer value) {}

    private record ColumnData(String column, Integer value) {}

    private record RowData(String row, List<ColumnData> columns) {}

    private record TableSnapshot(
        int size, boolean empty, List<String> rowKeys, List<String> columnKeys, List<CellData> cells,
        List<Integer> values, Object rowMap, Object columnMap, List<RowData> serializerRows
    ) {}

    private enum Failure {
        CLASS_CAST,
        NULL_POINTER;

        private RuntimeException exception() {
            return this == CLASS_CAST ? new ClassCastException("query key") : new NullPointerException("query key");
        }
    }

    private static final class ThrowingKey {
        private final int hash;
        private final boolean fromHashCode;
        private final Failure failure;

        private ThrowingKey(int hash, boolean fromHashCode, Failure failure) {
            this.hash = hash;
            this.fromHashCode = fromHashCode;
            this.failure = failure;
        }

        @Override
        public int hashCode() {
            if (this.fromHashCode) {
                throw this.failure.exception();
            }
            return this.hash;
        }

        @Override
        public boolean equals(Object other) {
            throw this.failure.exception();
        }
    }
}

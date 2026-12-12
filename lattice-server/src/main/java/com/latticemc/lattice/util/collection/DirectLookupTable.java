package com.latticemc.lattice.util.collection;

import com.google.common.collect.ForwardingTable;
import com.google.common.collect.Table;
import com.google.common.collect.Tables;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** Insertion-ordered table whose direct lookups do not create row views. */
public final class DirectLookupTable<R, C, V> extends ForwardingTable<R, C, V> {
    private final Map<R, Map<C, V>> backing;
    private final Table<R, C, V> table;

    private DirectLookupTable() {
        this.backing = new LinkedHashMap<>();
        this.table = Tables.newCustomTable(this.backing, LinkedHashMap::new);
    }

    public static <R, C, V> DirectLookupTable<R, C, V> create() {
        return new DirectLookupTable<>();
    }

    @Override
    protected Table<R, C, V> delegate() {
        return this.table;
    }

    @Override
    public @Nullable V get(final @Nullable Object rowKey, final @Nullable Object columnKey) {
        if (rowKey == null || columnKey == null) {
            return null;
        }
        try {
            final Map<C, V> row = this.backing.get(rowKey);
            return row == null ? null : row.get(columnKey);
        } catch (final ClassCastException | NullPointerException exception) {
            // Match the Maps.safeGet calls used by HashBasedTable.get.
            return null;
        }
    }
}

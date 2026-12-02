package com.harshkataria.minidb.catalog;

import com.harshkataria.minidb.types.Column;

import java.util.ArrayList;
import java.util.List;

/** Schema of one table: its columns and the indexes defined on it. */
public final class TableInfo {
    private final String name;
    private final List<Column> columns;
    private final List<IndexInfo> indexes = new ArrayList<>();

    public TableInfo(String name, List<Column> columns) {
        this.name = name;
        this.columns = List.copyOf(columns);
    }

    public String name() { return name; }
    public List<Column> columns() { return columns; }
    public List<IndexInfo> indexes() { return indexes; }

    public Column[] columnArray() {
        return columns.toArray(new Column[0]);
    }

    /** Index of the named column, or -1. */
    public int columnIndex(String col) {
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).name().equals(col)) return i;
        }
        return -1;
    }

    public String heapFile() { return name + ".tbl"; }

    public static String indexFile(String indexName) { return indexName + ".idx"; }
}

package com.harshkataria.minidb.exec;

import com.harshkataria.minidb.SqlException;
import com.harshkataria.minidb.types.DataType;

import java.util.ArrayList;
import java.util.List;

/** Ordered list of (table alias, column name) pairs describing the rows flowing out of an operator. */
public final class Schema {
    public record Col(String table, String name, DataType type) {}

    public static final Schema EMPTY = new Schema(List.of());

    private final List<Col> cols;

    public Schema(List<Col> cols) {
        this.cols = List.copyOf(cols);
    }

    public int size() { return cols.size(); }
    public Col get(int i) { return cols.get(i); }
    public List<Col> columns() { return cols; }

    public Schema concat(Schema other) {
        List<Col> all = new ArrayList<>(cols);
        all.addAll(other.cols);
        return new Schema(all);
    }

    /** Finds a column by optional qualifier and name; fails on unknown or ambiguous references. */
    public int resolve(String table, String name) {
        int found = -1;
        for (int i = 0; i < cols.size(); i++) {
            Col c = cols.get(i);
            if (!c.name().equals(name)) continue;
            if (table != null && !table.equals(c.table())) continue;
            if (found >= 0) throw new SqlException("Ambiguous column reference: " + (table == null ? name : table + "." + name));
            found = i;
        }
        if (found < 0) {
            if (table != null && cols.stream().noneMatch(c -> table.equals(c.table()))) {
                throw new SqlException("Unknown table or alias: " + table);
            }
            throw new SqlException("Unknown column: " + (table == null ? name : table + "." + name));
        }
        return found;
    }

    public boolean has(String table, String name) {
        for (Col c : cols) {
            if (c.name().equals(name) && (table == null || table.equals(c.table()))) return true;
        }
        return false;
    }
}

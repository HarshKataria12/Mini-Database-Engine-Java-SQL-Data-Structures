package com.harshkataria.minidb;

import java.util.List;

/** The outcome of executing one statement: either a table of rows or a status message. */
public final class QueryResult {
    private final List<String> columns;
    private final List<Object[]> rows;
    private final String message;
    private final long affected;

    private QueryResult(List<String> columns, List<Object[]> rows, String message, long affected) {
        this.columns = columns;
        this.rows = rows;
        this.message = message;
        this.affected = affected;
    }

    public static QueryResult rows(List<String> columns, List<Object[]> rows) {
        return new QueryResult(columns, rows, rows.size() + (rows.size() == 1 ? " row" : " rows"), rows.size());
    }

    public static QueryResult message(String message) {
        return new QueryResult(List.of(), List.of(), message, 0);
    }

    public static QueryResult affected(String message, long n) {
        return new QueryResult(List.of(), List.of(), message, n);
    }

    public boolean isQuery() { return !columns.isEmpty(); }
    public List<String> columns() { return columns; }
    public List<Object[]> rows() { return rows; }
    public String message() { return message; }
    public long affected() { return affected; }

    /** First column of the first row; convenient for aggregate queries. */
    public Object scalar() {
        if (rows.isEmpty()) return null;
        return rows.get(0)[0];
    }
}

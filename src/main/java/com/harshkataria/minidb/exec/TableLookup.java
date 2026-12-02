package com.harshkataria.minidb.exec;

/** Resolves table names for the planner. Throws a user-facing error for unknown tables. */
@FunctionalInterface
public interface TableLookup {
    Table table(String name);
}

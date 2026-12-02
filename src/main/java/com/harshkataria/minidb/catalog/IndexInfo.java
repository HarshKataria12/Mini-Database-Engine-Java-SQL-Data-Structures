package com.harshkataria.minidb.catalog;

/** Metadata for a single-column B+ Tree index. */
public record IndexInfo(String name, String table, String column, boolean unique) {}

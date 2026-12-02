package com.harshkataria.minidb.types;

/** A column definition. {@code length} is the max character count for VARCHAR (0 otherwise). */
public record Column(String name, DataType type, int length, boolean notNull, boolean primaryKey) {

    public static final int DEFAULT_VARCHAR_LENGTH = 255;

    public String typeName() {
        return type == DataType.VARCHAR ? "VARCHAR(" + length + ")" : type.name();
    }
}

package com.harshkataria.minidb.types;

import com.harshkataria.minidb.SqlException;

/** Column data types supported by the engine. */
public enum DataType {
    INT, BIGINT, DOUBLE, BOOLEAN, VARCHAR;

    public boolean isNumeric() {
        return this == INT || this == BIGINT || this == DOUBLE;
    }

    /** Parses a SQL type keyword (without length). */
    public static DataType fromKeyword(String kw) {
        switch (kw.toUpperCase()) {
            case "INT":
            case "INTEGER":
                return INT;
            case "BIGINT":
            case "LONG":
                return BIGINT;
            case "DOUBLE":
            case "FLOAT":
            case "REAL":
                return DOUBLE;
            case "BOOLEAN":
            case "BOOL":
                return BOOLEAN;
            case "VARCHAR":
            case "TEXT":
            case "CHAR":
            case "STRING":
                return VARCHAR;
            default:
                throw new SqlException("Unknown data type: " + kw);
        }
    }
}

package com.harshkataria.minidb;

/** Any user-facing error: syntax errors, constraint violations, unknown tables, etc. */
public class SqlException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public SqlException(String message) {
        super(message);
    }

    public SqlException(String message, Throwable cause) {
        super(message, cause);
    }
}

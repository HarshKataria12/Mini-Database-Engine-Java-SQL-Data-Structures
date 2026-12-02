package com.harshkataria.minidb.exec;

/** A compiled expression: evaluates against one row. */
@FunctionalInterface
public interface Eval {
    Object eval(Object[] row);
}

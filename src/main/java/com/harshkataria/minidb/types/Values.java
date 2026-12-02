package com.harshkataria.minidb.types;

import com.harshkataria.minidb.SqlException;

/**
 * Runtime value helpers. SQL values are represented as plain Java objects:
 * {@link Integer}, {@link Long}, {@link Double}, {@link Boolean}, {@link String} or {@code null}.
 */
public final class Values {
    private Values() {}

    public static boolean isIntegral(Object o) {
        return o instanceof Integer || o instanceof Long || o instanceof Short || o instanceof Byte;
    }

    /** Total ordering used for sorting and index comparison. NULL sorts first. */
    public static int compare(Object a, Object b) {
        if (a == null && b == null) return 0;
        if (a == null) return -1;
        if (b == null) return 1;
        if (a instanceof Number x && b instanceof Number y) {
            if (isIntegral(x) && isIntegral(y)) return Long.compare(x.longValue(), y.longValue());
            double p = x.doubleValue(), q = y.doubleValue();
            return p < q ? -1 : (p > q ? 1 : 0);
        }
        if (a instanceof String s && b instanceof String t) return s.compareTo(t);
        if (a instanceof Boolean p && b instanceof Boolean q) return Boolean.compare(p, q);
        throw new SqlException("Cannot compare " + typeName(a) + " with " + typeName(b));
    }

    public static String typeName(Object o) {
        if (o == null) return "NULL";
        if (o instanceof Integer) return "INT";
        if (o instanceof Long) return "BIGINT";
        if (o instanceof Double) return "DOUBLE";
        if (o instanceof Boolean) return "BOOLEAN";
        if (o instanceof String) return "VARCHAR";
        return o.getClass().getSimpleName();
    }

    /** Converts a value to the canonical Java class for the column type, or throws. */
    public static Object coerce(Object v, DataType type) {
        if (v == null) return null;
        switch (type) {
            case INT:
                if (v instanceof Integer) return v;
                if (v instanceof Long l && l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) return l.intValue();
                if (v instanceof Double d && d == Math.rint(d) && Math.abs(d) <= Integer.MAX_VALUE) return d.intValue();
                break;
            case BIGINT:
                if (v instanceof Long) return v;
                if (v instanceof Integer i) return i.longValue();
                if (v instanceof Double d && d == Math.rint(d) && Math.abs(d) < 9.0e18) return d.longValue();
                break;
            case DOUBLE:
                if (v instanceof Number n) return n.doubleValue();
                break;
            case BOOLEAN:
                if (v instanceof Boolean) return v;
                break;
            case VARCHAR:
                if (v instanceof String) return v;
                break;
            default:
                break;
        }
        throw new SqlException("Cannot store " + typeName(v) + " value " + format(v) + " in a " + type + " column");
    }

    /** Three-valued logic: only a true Boolean counts as true. */
    public static boolean isTrue(Object v) {
        return v instanceof Boolean b && b;
    }

    /** Normalises a value so that equal SQL values hash equally (1 == 1L == 1.0). */
    public static Object hashKey(Object v) {
        if (v instanceof Number n) {
            if (isIntegral(n)) return n.longValue();
            double d = n.doubleValue();
            if (d == Math.rint(d) && Math.abs(d) < 9.0e18) return (long) d;
            return d;
        }
        return v;
    }

    public static String format(Object v) {
        if (v == null) return "NULL";
        if (v instanceof Double d) {
            if (d == Math.rint(d) && Math.abs(d) < 1e15) return String.format("%.1f", d);
            return Double.toString(d);
        }
        return v.toString();
    }
}

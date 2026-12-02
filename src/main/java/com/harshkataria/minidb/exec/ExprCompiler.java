package com.harshkataria.minidb.exec;

import com.harshkataria.minidb.SqlException;
import com.harshkataria.minidb.sql.Ast.*;
import com.harshkataria.minidb.types.Values;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Compiles expression trees into {@link Eval} closures bound to a {@link Schema}, so column lookups are
 * resolved once at plan time. Implements SQL three-valued logic (NULL propagates; AND/OR short-circuit).
 */
public final class ExprCompiler {
    private final Schema schema;
    private final Map<String, Integer> precomputed;

    /**
     * @param precomputed expressions already materialised by an upstream operator (aggregate results and
     *                    grouped expressions), keyed by canonical SQL text; may be null
     */
    public ExprCompiler(Schema schema, Map<String, Integer> precomputed) {
        this.schema = schema;
        this.precomputed = precomputed;
    }

    public static Eval constant(Expr e) {
        return new ExprCompiler(Schema.EMPTY, null).compile(e);
    }

    public Eval compile(Expr e) {
        if (precomputed != null && !(e instanceof Literal)) {
            Integer idx = precomputed.get(e.sql());
            if (idx != null) return row -> row[idx];
        }
        if (e instanceof Literal l) {
            Object v = l.value();
            return row -> v;
        }
        if (e instanceof ColumnRef c) {
            int idx;
            try {
                idx = schema.resolve(c.table(), c.name());
            } catch (SqlException ex) {
                if (precomputed != null && ex.getMessage().startsWith("Unknown column")) {
                    throw new SqlException("Column " + c.sql() + " must appear in the GROUP BY clause or be used in an aggregate function");
                }
                throw ex;
            }
            return row -> row[idx];
        }
        if (e instanceof Unary u) return unary(u);
        if (e instanceof Binary b) return binary(b);
        if (e instanceof IsNull n) {
            Eval inner = compile(n.e());
            boolean neg = n.negated();
            return row -> (inner.eval(row) == null) != neg;
        }
        if (e instanceof Like l) return like(l);
        if (e instanceof InList in) return inList(in);
        if (e instanceof Between b) return between(b);
        if (e instanceof Func f) return function(f);
        throw new SqlException("Unsupported expression: " + e.sql());
    }

    private Eval unary(Unary u) {
        Eval inner = compile(u.e());
        if (u.op().equals("NOT")) {
            return row -> {
                Object v = inner.eval(row);
                if (v == null) return null;
                return !bool(v);
            };
        }
        return row -> {
            Object v = inner.eval(row);
            if (v == null) return null;
            if (v instanceof Integer i) return -i;
            if (v instanceof Long l) return -l;
            if (v instanceof Double d) return -d;
            throw new SqlException("Cannot negate " + Values.typeName(v));
        };
    }

    private static boolean bool(Object v) {
        if (v instanceof Boolean b) return b;
        throw new SqlException("Expected a boolean but found " + Values.typeName(v));
    }

    private Eval binary(Binary b) {
        Eval l = compile(b.l());
        Eval r = compile(b.r());
        switch (b.op()) {
            case "AND":
                return row -> {
                    Object a = l.eval(row);
                    if (a != null && !bool(a)) return false;
                    Object c = r.eval(row);
                    if (c != null && !bool(c)) return false;
                    return (a == null || c == null) ? null : (Object) true;
                };
            case "OR":
                return row -> {
                    Object a = l.eval(row);
                    if (a != null && bool(a)) return true;
                    Object c = r.eval(row);
                    if (c != null && bool(c)) return true;
                    return (a == null || c == null) ? null : (Object) false;
                };
            case "=": return cmp(l, r, c -> c == 0);
            case "<>": return cmp(l, r, c -> c != 0);
            case "<": return cmp(l, r, c -> c < 0);
            case "<=": return cmp(l, r, c -> c <= 0);
            case ">": return cmp(l, r, c -> c > 0);
            case ">=": return cmp(l, r, c -> c >= 0);
            case "||":
                return row -> {
                    Object a = l.eval(row), c = r.eval(row);
                    if (a == null || c == null) return null;
                    return Values.format(a) + Values.format(c);
                };
            default: {
                String op = b.op();
                return row -> arithmetic(op, l.eval(row), r.eval(row));
            }
        }
    }

    private interface IntPredicate { boolean test(int c); }

    private static Eval cmp(Eval l, Eval r, IntPredicate p) {
        return row -> {
            Object a = l.eval(row), b = r.eval(row);
            if (a == null || b == null) return null;
            return p.test(Values.compare(a, b));
        };
    }

    static Object arithmetic(String op, Object a, Object b) {
        if (a == null || b == null) return null;
        if (!(a instanceof Number) || !(b instanceof Number)) {
            throw new SqlException("Operator " + op + " needs numeric operands, got " + Values.typeName(a) + " and " + Values.typeName(b));
        }
        if (a instanceof Double || b instanceof Double) {
            double x = ((Number) a).doubleValue(), y = ((Number) b).doubleValue();
            switch (op) {
                case "+": return x + y;
                case "-": return x - y;
                case "*": return x * y;
                case "/": if (y == 0) throw new SqlException("Division by zero"); return x / y;
                case "%": if (y == 0) throw new SqlException("Division by zero"); return x % y;
                default: throw new SqlException("Unknown operator " + op);
            }
        }
        long x = ((Number) a).longValue(), y = ((Number) b).longValue();
        long res;
        try {
            switch (op) {
                case "+": res = Math.addExact(x, y); break;
                case "-": res = Math.subtractExact(x, y); break;
                case "*": res = Math.multiplyExact(x, y); break;
                case "/": if (y == 0) throw new SqlException("Division by zero"); res = x / y; break;
                case "%": if (y == 0) throw new SqlException("Division by zero"); res = x % y; break;
                default: throw new SqlException("Unknown operator " + op);
            }
        } catch (ArithmeticException ex) {
            throw new SqlException("Numeric overflow");
        }
        if (a instanceof Integer && b instanceof Integer && res >= Integer.MIN_VALUE && res <= Integer.MAX_VALUE) return (int) res;
        return res;
    }

    private Eval like(Like l) {
        Eval value = compile(l.e());
        Eval pattern = compile(l.pattern());
        boolean neg = l.negated();
        Pattern[] cache = new Pattern[1];
        String[] cachedFor = new String[1];
        return row -> {
            Object v = value.eval(row), p = pattern.eval(row);
            if (v == null || p == null) return null;
            if (!(v instanceof String) || !(p instanceof String)) throw new SqlException("LIKE needs string operands");
            String ps = (String) p;
            if (cache[0] == null || !ps.equals(cachedFor[0])) {
                cache[0] = Pattern.compile(likeToRegex(ps), Pattern.DOTALL);
                cachedFor[0] = ps;
            }
            return cache[0].matcher((String) v).matches() != neg;
        };
    }

    static String likeToRegex(String like) {
        StringBuilder sb = new StringBuilder();
        for (char c : like.toCharArray()) {
            if (c == '%') sb.append(".*");
            else if (c == '_') sb.append('.');
            else sb.append(Pattern.quote(String.valueOf(c)));
        }
        return sb.toString();
    }

    private Eval inList(InList in) {
        Eval value = compile(in.e());
        List<Eval> items = new ArrayList<>();
        for (Expr x : in.list()) items.add(compile(x));
        boolean neg = in.negated();
        return row -> {
            Object v = value.eval(row);
            if (v == null) return null;
            boolean sawNull = false;
            for (Eval item : items) {
                Object x = item.eval(row);
                if (x == null) sawNull = true;
                else if (Values.compare(v, x) == 0) return !neg;
            }
            return sawNull ? null : (Object) neg;
        };
    }

    private Eval between(Between b) {
        Eval v = compile(b.e()), lo = compile(b.lo()), hi = compile(b.hi());
        boolean neg = b.negated();
        return row -> {
            Object x = v.eval(row), a = lo.eval(row), c = hi.eval(row);
            Boolean ge = (x == null || a == null) ? null : Values.compare(x, a) >= 0;
            Boolean le = (x == null || c == null) ? null : Values.compare(x, c) <= 0;
            Boolean res;
            if (Boolean.FALSE.equals(ge) || Boolean.FALSE.equals(le)) res = false;
            else if (ge == null || le == null) res = null;
            else res = true;
            return res == null ? null : (Object) (res != neg);
        };
    }

    private Eval function(Func f) {
        if (ExprUtil.AGGREGATES.contains(f.name())) {
            throw new SqlException("Aggregate function " + f.name() + " is not allowed here");
        }
        List<Eval> args = new ArrayList<>();
        for (Expr a : f.args()) args.add(compile(a));
        String name = f.name();
        int n = args.size();
        switch (name) {
            case "UPPER": case "LOWER": case "LENGTH": case "ABS":
                need(name, n, 1);
                Eval a0 = args.get(0);
                return row -> {
                    Object v = a0.eval(row);
                    if (v == null) return null;
                    switch (name) {
                        case "UPPER": return str(name, v).toUpperCase(Locale.ROOT);
                        case "LOWER": return str(name, v).toLowerCase(Locale.ROOT);
                        case "LENGTH": return str(name, v).length();
                        default:
                            if (v instanceof Integer i) return Math.abs(i);
                            if (v instanceof Long l) return Math.abs(l);
                            if (v instanceof Double d) return Math.abs(d);
                            throw new SqlException("ABS needs a number");
                    }
                };
            case "ROUND": {
                if (n != 1 && n != 2) throw new SqlException("ROUND takes 1 or 2 arguments");
                Eval v = args.get(0);
                Eval digits = n == 2 ? args.get(1) : null;
                return row -> {
                    Object x = v.eval(row);
                    if (x == null) return null;
                    if (!(x instanceof Number num)) throw new SqlException("ROUND needs a number");
                    int d = digits == null ? 0 : ((Number) digits.eval(row)).intValue();
                    if (Values.isIntegral(num) && d >= 0) return x;
                    double scale = Math.pow(10, d);
                    return Math.round(num.doubleValue() * scale) / scale;
                };
            }
            case "COALESCE":
                if (n == 0) throw new SqlException("COALESCE needs at least one argument");
                return row -> {
                    for (Eval e : args) {
                        Object v = e.eval(row);
                        if (v != null) return v;
                    }
                    return null;
                };
            case "CONCAT":
                return row -> {
                    StringBuilder sb = new StringBuilder();
                    for (Eval e : args) {
                        Object v = e.eval(row);
                        if (v != null) sb.append(Values.format(v));
                    }
                    return sb.toString();
                };
            case "SUBSTR": case "SUBSTRING": {
                if (n != 2 && n != 3) throw new SqlException(name + " takes 2 or 3 arguments");
                return row -> {
                    Object s = args.get(0).eval(row), from = args.get(1).eval(row);
                    Object len = n == 3 ? args.get(2).eval(row) : null;
                    if (s == null || from == null || (n == 3 && len == null)) return null;
                    String str = str(name, s);
                    int start = Math.max(0, ((Number) from).intValue() - 1);
                    if (start >= str.length()) return "";
                    int end = n == 3 ? Math.min(str.length(), start + Math.max(0, ((Number) len).intValue())) : str.length();
                    return str.substring(start, end);
                };
            }
            default:
                throw new SqlException("Unknown function: " + name);
        }
    }

    private static void need(String name, int actual, int expected) {
        if (actual != expected) throw new SqlException(name + " takes " + expected + " argument(s)");
    }

    private static String str(String fn, Object v) {
        if (v instanceof String s) return s;
        throw new SqlException(fn + " needs a string argument");
    }
}

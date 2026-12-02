package com.harshkataria.minidb.exec;

import com.harshkataria.minidb.sql.Ast.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/** Helpers for walking and rewriting expression trees. */
public final class ExprUtil {
    public static final Set<String> AGGREGATES = Set.of("COUNT", "SUM", "AVG", "MIN", "MAX");

    private ExprUtil() {}

    public static void walk(Expr e, Consumer<Expr> visit) {
        visit.accept(e);
        if (e instanceof Unary u) walk(u.e(), visit);
        else if (e instanceof Binary b) { walk(b.l(), visit); walk(b.r(), visit); }
        else if (e instanceof IsNull n) walk(n.e(), visit);
        else if (e instanceof Like l) { walk(l.e(), visit); walk(l.pattern(), visit); }
        else if (e instanceof InList i) { walk(i.e(), visit); i.list().forEach(x -> walk(x, visit)); }
        else if (e instanceof Between b) { walk(b.e(), visit); walk(b.lo(), visit); walk(b.hi(), visit); }
        else if (e instanceof Func f) f.args().forEach(x -> walk(x, visit));
    }

    public static boolean isAggregate(Expr e) {
        return e instanceof Func f && AGGREGATES.contains(f.name());
    }

    public static boolean containsAggregate(Expr e) {
        boolean[] found = {false};
        walk(e, x -> { if (isAggregate(x)) found[0] = true; });
        return found[0];
    }

    public static boolean isConstant(Expr e) {
        boolean[] constant = {true};
        walk(e, x -> { if (x instanceof ColumnRef || isAggregate(x)) constant[0] = false; });
        return constant[0];
    }

    /** Splits {@code a AND b AND c} into [a, b, c]. */
    public static List<Expr> conjuncts(Expr e) {
        List<Expr> out = new ArrayList<>();
        if (e != null) collect(e, out);
        return out;
    }

    private static void collect(Expr e, List<Expr> out) {
        if (e instanceof Binary b && b.op().equals("AND")) {
            collect(b.l(), out);
            collect(b.r(), out);
        } else {
            out.add(e);
        }
    }

    public static Expr and(List<Expr> parts) {
        Expr result = null;
        for (Expr p : parts) result = result == null ? p : new Binary("AND", result, p);
        return result;
    }
}

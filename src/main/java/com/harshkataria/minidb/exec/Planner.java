package com.harshkataria.minidb.exec;

import com.harshkataria.minidb.SqlException;
import com.harshkataria.minidb.sql.Ast.*;
import com.harshkataria.minidb.types.DataType;
import com.harshkataria.minidb.types.Values;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import com.harshkataria.minidb.exec.Operators.*;

/**
 * Turns a parsed SELECT into a tree of physical operators.
 *
 * <p>Planning steps: (1) split WHERE into conjuncts and push single-table predicates down to the scans;
 * (2) pick a SeqScan or an IndexScan per table by comparing estimated costs; (3) order joins left-deep and
 * choose IndexNestedLoopJoin, HashJoin or NestedLoopJoin; (4) add aggregation, HAVING, sorting,
 * projection, DISTINCT and LIMIT. Estimates come from table row counts and index statistics
 * (distinct keys, min/max), refreshed automatically as data changes.
 */
public final class Planner {
    private final TableLookup tables;

    public Planner(TableLookup tables) {
        this.tables = tables;
    }

    /** Scan used by UPDATE/DELETE: rows carry their RecordId as a hidden trailing element. */
    public PlanNode planDmlScan(Table t, Expr where) {
        SelectPlanner sp = new SelectPlanner(null);
        sp.byAlias.put(t.name(), t);
        return sp.scan(new Src(t.name(), t, "BASE", null), ExprUtil.conjuncts(where), true);
    }

    public PlanNode planSelect(Select s) {
        return new SelectPlanner(s).plan();
    }

    private record Src(String alias, Table table, String type, Expr on) {}

    private record Named(Expr expr, String name) {}

    private record Bound(String op, Object value, Expr source) {}

    private record Candidate(PlanNode node, double cost, boolean forced, List<Expr> consumed) {}

    private final class SelectPlanner {
        private final Select s;
        private final Map<String, Table> byAlias = new LinkedHashMap<>();

        SelectPlanner(Select s) {
            this.s = s;
        }

        // ------------------------------------------------------------ top level

        PlanNode plan() {
            List<Src> srcs = new ArrayList<>();
            if (s.from() != null) {
                srcs.add(source(s.from(), "BASE", null));
                for (Join j : s.joins()) srcs.add(source(j.ref(), j.type(), j.on()));
            }
            List<Expr> pending = ExprUtil.conjuncts(s.where());
            PlanNode root;
            if (srcs.isEmpty()) {
                root = new OneRow();
                if (!pending.isEmpty()) root = filter(root, pending);
                pending.clear();
            } else {
                Src base = srcs.get(0);
                root = scan(base, extract(pending, e -> refs(e).stream().allMatch(base.alias()::equals)), false);
                Set<String> left = new LinkedHashSet<>();
                left.add(base.alias());
                for (int i = 1; i < srcs.size(); i++) {
                    Src j = srcs.get(i);
                    boolean inner = !j.type().equals("LEFT");
                    List<Expr> pushed = inner ? extract(pending, e -> refs(e).stream().allMatch(j.alias()::equals)) : new ArrayList<>();
                    List<Expr> conds = ExprUtil.conjuncts(j.on());
                    if (inner) {
                        Set<String> avail = new LinkedHashSet<>(left);
                        avail.add(j.alias());
                        conds.addAll(extract(pending, e -> {
                            Set<String> r = refs(e);
                            return avail.containsAll(r) && r.contains(j.alias());
                        }));
                    }
                    root = joinWith(root, left, j, pushed, conds);
                    left.add(j.alias());
                }
            }
            if (!pending.isEmpty()) root = filter(root, pending);
            return finish(root);
        }

        private Src source(TableRef ref, String type, Expr on) {
            Table t = tables.table(ref.table());
            String alias = ref.effectiveAlias();
            if (byAlias.containsKey(alias)) throw new SqlException("Table name \"" + alias + "\" specified more than once; use an alias");
            byAlias.put(alias, t);
            return new Src(alias, t, type, on);
        }

        private List<Expr> extract(List<Expr> pending, java.util.function.Predicate<Expr> test) {
            List<Expr> taken = new ArrayList<>();
            for (java.util.Iterator<Expr> it = pending.iterator(); it.hasNext(); ) {
                Expr e = it.next();
                if (test.test(e)) {
                    taken.add(e);
                    it.remove();
                }
            }
            return taken;
        }

        // ------------------------------------------------------------ column resolution

        private String aliasOf(ColumnRef c) {
            if (c.table() != null) {
                Table t = byAlias.get(c.table());
                if (t == null) throw new SqlException("Unknown table or alias: " + c.table());
                if (t.info().columnIndex(c.name()) < 0) throw new SqlException("Unknown column: " + c.sql());
                return c.table();
            }
            String found = null;
            for (Map.Entry<String, Table> en : byAlias.entrySet()) {
                if (en.getValue().info().columnIndex(c.name()) >= 0) {
                    if (found != null) throw new SqlException("Ambiguous column reference: " + c.name());
                    found = en.getKey();
                }
            }
            if (found == null) throw new SqlException("Unknown column: " + c.name());
            return found;
        }

        private Set<String> refs(Expr e) {
            Set<String> out = new LinkedHashSet<>();
            ExprUtil.walk(e, x -> { if (x instanceof ColumnRef c) out.add(aliasOf(c)); });
            return out;
        }

        private Eval compile(Expr e, Schema schema) {
            return new ExprCompiler(schema, null).compile(e);
        }

        private PlanNode filter(PlanNode child, List<Expr> preds) {
            Expr all = ExprUtil.and(preds);
            Eval pred = compile(all, child.schema());
            Operators.Filter f = new Operators.Filter(child, pred, all.sql());
            f.estRows = Math.max(1, child.estRows * Math.pow(0.33, preds.size()));
            f.estCost = child.estCost + child.estRows * 0.01;
            return f;
        }

        // ------------------------------------------------------------ access path selection

        PlanNode scan(Src src, List<Expr> pushed, boolean withRid) {
            Table t = src.table();
            t.ensureFreshStats();
            SeqScan seq = new SeqScan(t, src.alias(), withRid);
            Candidate best = null;
            for (TableIndex ti : t.indexes()) {
                Candidate c = candidate(t, src.alias(), ti, pushed, withRid);
                if (c != null && (best == null || c.cost() < best.cost())) best = c;
            }
            PlanNode node = seq;
            List<Expr> remaining = new ArrayList<>(pushed);
            if (best != null && (best.forced() || best.cost() < seq.estCost)) {
                node = best.node();
                remaining.removeAll(best.consumed());
            }
            if (!remaining.isEmpty()) {
                PlanNode f = filter(node, remaining);
                // Filtering after an index scan keeps the scan's own (already narrowed) estimate.
                node = f;
            }
            return node;
        }

        private boolean isColumn(Expr e, String alias, String col) {
            return e instanceof ColumnRef c && c.name().equals(col) && (c.table() == null || c.table().equals(alias));
        }

        private Object constantValue(Expr e) {
            if (!ExprUtil.isConstant(e)) return null;
            try {
                return ExprCompiler.constant(e).eval(new Object[0]);
            } catch (SqlException ex) {
                return null;
            }
        }

        private boolean compatible(DataType keyType, Object v) {
            if (v == null) return false;
            switch (keyType) {
                case INT: case BIGINT: case DOUBLE: return v instanceof Number;
                case VARCHAR: return v instanceof String;
                case BOOLEAN: return v instanceof Boolean;
                default: return false;
            }
        }

        private String flip(String op) {
            switch (op) {
                case "<": return ">";
                case "<=": return ">=";
                case ">": return "<";
                case ">=": return "<=";
                default: return op;
            }
        }

        private List<Bound> boundsOf(Expr e, String alias, String col, DataType keyType) {
            List<Bound> out = new ArrayList<>();
            if (e instanceof Binary b && Set.of("=", "<", "<=", ">", ">=").contains(b.op())) {
                if (isColumn(b.l(), alias, col)) {
                    Object v = constantValue(b.r());
                    if (compatible(keyType, v)) out.add(new Bound(b.op(), v, e));
                } else if (isColumn(b.r(), alias, col)) {
                    Object v = constantValue(b.l());
                    if (compatible(keyType, v)) out.add(new Bound(flip(b.op()), v, e));
                }
            } else if (e instanceof Between bt && !bt.negated() && isColumn(bt.e(), alias, col)) {
                Object lo = constantValue(bt.lo()), hi = constantValue(bt.hi());
                if (compatible(keyType, lo) && compatible(keyType, hi)) {
                    out.add(new Bound(">=", lo, e));
                    out.add(new Bound("<=", hi, e));
                }
            }
            return out;
        }

        private Candidate candidate(Table t, String alias, TableIndex ti, List<Expr> pushed, boolean withRid) {
            DataType keyType = t.columns()[ti.column].type();
            List<Bound> all = new ArrayList<>();
            for (Expr e : pushed) all.addAll(boundsOf(e, alias, ti.info.column(), keyType));
            if (all.isEmpty()) return null;

            Object lo = null, hi = null;
            boolean loInc = true, hiInc = true, eq = false;
            List<Expr> consumed = new ArrayList<>();
            for (Bound b : all) {
                if (b.op().equals("=")) {
                    lo = hi = b.value();
                    loInc = hiInc = true;
                    consumed = new ArrayList<>(List.of(b.source()));
                    eq = true;
                    break;
                }
            }
            if (!eq) {
                for (Bound b : all) {
                    boolean isLo = b.op().startsWith(">");
                    boolean inc = b.op().endsWith("=");
                    if (isLo) {
                        int c = lo == null ? 1 : Values.compare(b.value(), lo);
                        if (lo == null || c > 0 || (c == 0 && !inc)) { lo = b.value(); loInc = inc; }
                    } else {
                        int c = hi == null ? -1 : Values.compare(b.value(), hi);
                        if (hi == null || c < 0 || (c == 0 && !inc)) { hi = b.value(); hiInc = inc; }
                    }
                    if (!consumed.contains(b.source())) consumed.add(b.source());
                }
            }

            double rows = Math.max(1, t.rowCount());
            double pages = Math.max(1, t.heap().numPages());
            double est;
            if (eq) {
                est = ti.info.unique() ? Math.min(1, rows) : rows / Math.max(1, ti.distinctKeys);
            } else {
                est = rows * rangeSelectivity(ti, lo, hi);
            }
            est = Math.max(1, est);
            double cost = ti.tree.height() + Math.min(est, pages) + est * 0.01;
            String cond = consumed.stream().map(Expr::sql).collect(Collectors.joining(" AND "));
            IndexScan node = new IndexScan(t, alias, ti, lo, loInc, hi, hiInc, withRid, cond);
            node.estRows = est;
            node.estCost = cost;
            return new Candidate(node, cost, eq && ti.info.unique(), consumed);
        }

        private double rangeSelectivity(TableIndex ti, Object lo, Object hi) {
            Object min = ti.minKey, max = ti.maxKey;
            if (min instanceof Number && max instanceof Number && (lo == null || lo instanceof Number) && (hi == null || hi instanceof Number)) {
                double mn = ((Number) min).doubleValue(), mx = ((Number) max).doubleValue();
                double span = mx - mn;
                if (span > 0) {
                    double l = lo == null ? mn : Math.max(mn, ((Number) lo).doubleValue());
                    double h = hi == null ? mx : Math.min(mx, ((Number) hi).doubleValue());
                    return Math.min(1, Math.max(0.001, (h - l) / span));
                }
            }
            return (lo != null && hi != null) ? 0.11 : 0.33;
        }

        // ------------------------------------------------------------ joins

        private PlanNode joinWith(PlanNode left, Set<String> leftAliases, Src j, List<Expr> pushedR, List<Expr> conds) {
            boolean leftJoin = j.type().equals("LEFT");
            List<Expr> eqL = new ArrayList<>(), eqR = new ArrayList<>(), residual = new ArrayList<>();
            for (Expr c : conds) {
                if (c instanceof Binary b && b.op().equals("=")) {
                    Set<String> ra = refs(b.l()), rb = refs(b.r());
                    if (!ra.isEmpty() && leftAliases.containsAll(ra) && rb.equals(Set.of(j.alias()))) {
                        eqL.add(b.l());
                        eqR.add(b.r());
                        continue;
                    }
                    if (!rb.isEmpty() && leftAliases.containsAll(rb) && ra.equals(Set.of(j.alias()))) {
                        eqL.add(b.r());
                        eqR.add(b.l());
                        continue;
                    }
                }
                residual.add(c);
            }
            PlanNode rightPlan = scan(j, new ArrayList<>(pushedR), false);
            Schema combined = left.schema().concat(rightPlan.schema());
            String text = conds.stream().map(Expr::sql).collect(Collectors.joining(" AND "));
            double l = Math.max(1, left.estRows), r = Math.max(1, rightPlan.estRows);

            if (eqL.isEmpty()) {
                Eval cond = conds.isEmpty() ? null : compile(ExprUtil.and(conds), combined);
                PlanNode n = new NestedLoopJoin(left, rightPlan, cond, leftJoin, text);
                n.estRows = conds.isEmpty() ? l * r : Math.max(1, l * r * 0.1);
                n.estCost = left.estCost + rightPlan.estCost + l * r * 0.01;
                return n;
            }

            int k = -1;
            TableIndex idx = null;
            for (int i = 0; i < eqR.size() && idx == null; i++) {
                if (eqR.get(i) instanceof ColumnRef cr) {
                    TableIndex ti = j.table().indexOn(j.table().info().columnIndex(cr.name()));
                    if (ti != null) {
                        k = i;
                        idx = ti;
                    }
                }
            }
            double hashCost = left.estCost + rightPlan.estCost + l + r;
            double inlCost = idx == null ? Double.MAX_VALUE : left.estCost + l * (idx.tree.height() + 1);

            if (idx != null && inlCost < hashCost) {
                List<Expr> res = new ArrayList<>(residual);
                for (int i = 0; i < eqL.size(); i++) {
                    if (i != k) res.add(new Binary("=", eqL.get(i), eqR.get(i)));
                }
                res.addAll(pushedR);
                Eval leftKey = compile(eqL.get(k), left.schema());
                Eval resid = res.isEmpty() ? null : compile(ExprUtil.and(res), left.schema().concat(j.table().schema(j.alias())));
                PlanNode n = new IndexNestedLoopJoin(left, j.table(), j.alias(), idx, leftKey, resid, leftJoin, text);
                double perProbe = idx.info.unique() ? 1 : Math.max(1, j.table().rowCount() / (double) Math.max(1, idx.distinctKeys));
                n.estRows = l * perProbe;
                n.estCost = inlCost;
                return n;
            }

            List<Eval> lk = new ArrayList<>(), rk = new ArrayList<>();
            for (int i = 0; i < eqL.size(); i++) {
                lk.add(compile(eqL.get(i), left.schema()));
                rk.add(compile(eqR.get(i), rightPlan.schema()));
            }
            Eval resid = residual.isEmpty() ? null : compile(ExprUtil.and(residual), combined);
            PlanNode n = new HashJoin(left, rightPlan, lk, rk, resid, leftJoin, text);
            n.estRows = Math.max(l, r);
            n.estCost = hashCost;
            return n;
        }

        // ------------------------------------------------------------ projection, aggregation, ordering

        private List<Named> expandItems(Schema in) {
            List<Named> out = new ArrayList<>();
            for (SelectItem it : s.items()) {
                if (it.star()) {
                    if (s.from() == null) throw new SqlException("SELECT * requires a FROM clause");
                    boolean any = false;
                    for (Schema.Col c : in.columns()) {
                        if (it.starTable() != null && !it.starTable().equals(c.table())) continue;
                        out.add(new Named(new ColumnRef(c.table(), c.name()), c.name()));
                        any = true;
                    }
                    if (!any) throw new SqlException("Unknown table or alias: " + it.starTable());
                } else {
                    String name = it.alias() != null ? it.alias()
                            : (it.expr() instanceof ColumnRef c ? c.name() : it.expr().sql());
                    out.add(new Named(it.expr(), name));
                }
            }
            return out;
        }

        /** Resolves ORDER BY / GROUP BY items: ordinals and select-list aliases refer to select expressions. */
        private Expr resolveRef(Expr e, List<Named> sel, Schema in) {
            if (e instanceof Literal lit && lit.value() instanceof Integer n) {
                if (n < 1 || n > sel.size()) throw new SqlException("Position " + n + " is not in the select list");
                return sel.get(n - 1).expr();
            }
            if (e instanceof ColumnRef c && c.table() == null && !in.has(null, c.name())) {
                for (Named nm : sel) {
                    if (nm.name().equals(c.name())) return nm.expr();
                }
            }
            return e;
        }

        private PlanNode finish(PlanNode root) {
            Schema in = root.schema();
            List<Named> sel = expandItems(in);
            List<Expr> orderExprs = new ArrayList<>();
            for (OrderItem o : s.orderBy()) orderExprs.add(resolveRef(o.expr(), sel, in));
            List<Expr> groupExprs = new ArrayList<>();
            for (Expr g : s.groupBy()) groupExprs.add(resolveRef(g, sel, in));

            boolean agg = !groupExprs.isEmpty() || s.having() != null;
            for (Named n : sel) agg |= ExprUtil.containsAggregate(n.expr());
            for (Expr e : orderExprs) agg |= ExprUtil.containsAggregate(e);

            Map<String, Integer> pre = null;
            if (agg) {
                Map<String, Func> calls = new LinkedHashMap<>();
                List<Expr> scan = new ArrayList<>();
                sel.forEach(n -> scan.add(n.expr()));
                if (s.having() != null) scan.add(s.having());
                scan.addAll(orderExprs);
                for (Expr e : scan) {
                    ExprUtil.walk(e, x -> {
                        if (ExprUtil.isAggregate(x)) {
                            Func f = (Func) x;
                            for (Expr a : f.args()) {
                                if (ExprUtil.containsAggregate(a)) throw new SqlException("Aggregate functions cannot be nested");
                            }
                            calls.putIfAbsent(f.sql(), f);
                        }
                    });
                }
                for (Expr g : groupExprs) {
                    if (ExprUtil.containsAggregate(g)) throw new SqlException("Aggregates are not allowed in GROUP BY");
                }
                pre = new HashMap<>();
                List<Schema.Col> cols = new ArrayList<>();
                List<Eval> groupEvals = new ArrayList<>();
                Set<String> seenGroups = new LinkedHashSet<>();
                for (Expr g : groupExprs) {
                    if (!seenGroups.add(g.sql())) continue;
                    groupEvals.add(compile(g, in));
                    if (g instanceof ColumnRef c) {
                        cols.add(in.get(in.resolve(c.table(), c.name())));
                    } else {
                        pre.put(g.sql(), cols.size());
                        cols.add(new Schema.Col(null, g.sql(), null));
                    }
                }
                List<AggSpec> specs = new ArrayList<>();
                for (Func f : calls.values()) {
                    if (!f.star() && f.args().size() != 1) throw new SqlException(f.name() + " takes exactly one argument");
                    if (f.star() && !f.name().equals("COUNT")) throw new SqlException(f.name() + "(*) is not valid");
                    Eval arg = f.star() ? null : compile(f.args().get(0), in);
                    specs.add(new AggSpec(f.name(), arg, f.star(), f.distinct(), f.sql()));
                    pre.put(f.sql(), cols.size());
                    cols.add(new Schema.Col(null, f.sql(), null));
                }
                String text = (groupExprs.isEmpty() ? "" : "GROUP BY " + groupExprs.stream().map(Expr::sql).collect(Collectors.joining(", ")) + " ")
                        + "[" + specs.stream().map(AggSpec::text).collect(Collectors.joining(", ")) + "]";
                HashAggregate ha = new HashAggregate(root, groupEvals, specs, new Schema(cols), text);
                ha.estRows = groupExprs.isEmpty() ? 1 : Math.max(1, Math.min(root.estRows, root.estRows / 10 + 1));
                ha.estCost = root.estCost + root.estRows * 0.02;
                root = ha;
                in = root.schema();
                if (s.having() != null) {
                    Eval h = new ExprCompiler(in, pre).compile(s.having());
                    Operators.Filter f = new Operators.Filter(root, h, s.having().sql());
                    f.estRows = Math.max(1, root.estRows * 0.33);
                    f.estCost = root.estCost;
                    root = f;
                }
            }
            ExprCompiler cc = new ExprCompiler(in, pre);

            if (!orderExprs.isEmpty()) {
                List<Eval> keys = new ArrayList<>();
                List<Boolean> desc = new ArrayList<>();
                for (int i = 0; i < orderExprs.size(); i++) {
                    keys.add(cc.compile(orderExprs.get(i)));
                    desc.add(s.orderBy().get(i).desc());
                }
                String text = s.orderBy().stream().map(o -> o.expr().sql() + (o.desc() ? " DESC" : "")).collect(Collectors.joining(", "));
                Operators.Sort sort = new Operators.Sort(root, keys, desc, text);
                sort.estRows = root.estRows;
                sort.estCost = root.estCost + root.estRows * Math.max(1, Math.log(Math.max(2, root.estRows))) * 0.01;
                root = sort;
            }

            List<Eval> evals = new ArrayList<>();
            List<Schema.Col> outCols = new ArrayList<>();
            for (Named n : sel) {
                evals.add(cc.compile(n.expr()));
                outCols.add(new Schema.Col(null, n.name(), null));
            }
            Operators.Project proj = new Operators.Project(root, evals, new Schema(outCols),
                    sel.stream().map(Named::name).collect(Collectors.joining(", ")));
            proj.estRows = root.estRows;
            proj.estCost = root.estCost + root.estRows * 0.005;
            root = proj;

            if (s.distinct()) {
                Operators.Distinct d = new Operators.Distinct(root);
                d.estRows = Math.max(1, root.estRows * 0.5);
                d.estCost = root.estCost + root.estRows * 0.02;
                root = d;
            }
            if (s.limit() != null || s.offset() != null) {
                Operators.Limit lim = new Operators.Limit(root, s.limit(), s.offset());
                lim.estRows = s.limit() == null ? root.estRows : Math.min(root.estRows, s.limit());
                lim.estCost = root.estCost;
                root = lim;
            }
            return root;
        }
    }
}

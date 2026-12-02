package com.harshkataria.minidb.exec;

import com.harshkataria.minidb.SqlException;
import com.harshkataria.minidb.index.BPlusTree;
import com.harshkataria.minidb.storage.HeapFile;
import com.harshkataria.minidb.storage.RecordId;
import com.harshkataria.minidb.types.Values;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The physical operators of the query engine. */
public final class Operators {
    private Operators() {}

    private static Object[] concat(Object[] a, Object[] b) {
        Object[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static Object[] row(Table t, byte[] data, RecordId rid, boolean withRid) {
        Object[] r = t.decode(data);
        if (!withRid) return r;
        Object[] out = Arrays.copyOf(r, r.length + 1);
        out[r.length] = rid;
        return out;
    }

    // ------------------------------------------------------------------ leaves

    /** Produces a single empty row: the source for SELECT without FROM. */
    public static final class OneRow extends PlanNode {
        public OneRow() {
            estRows = 1;
        }

        @Override protected Iterator<Object[]> open() { return List.<Object[]>of(new Object[0]).iterator(); }
        @Override public String describe() { return "OneRow"; }
    }

    /** Full table scan through the heap file. When {@code withRid}, the RecordId is appended as a hidden last element. */
    public static final class SeqScan extends PlanNode {
        private final Table table;
        private final String alias;
        private final boolean withRid;

        public SeqScan(Table table, String alias, boolean withRid) {
            this.table = table;
            this.alias = alias;
            this.withRid = withRid;
            this.schema = table.schema(alias);
            this.estRows = table.rowCount();
            this.estCost = Math.max(1, table.heap().numPages()) + table.rowCount() * 0.01;
        }

        @Override
        protected Iterator<Object[]> open() {
            Iterator<HeapFile.Entry> it = table.heap().scan();
            return new Iterator<>() {
                @Override public boolean hasNext() { return it.hasNext(); }
                @Override public Object[] next() {
                    HeapFile.Entry e = it.next();
                    return row(table, e.data(), e.rid(), withRid);
                }
            };
        }

        @Override
        public String describe() {
            return "SeqScan " + table.name() + (alias.equals(table.name()) ? "" : " AS " + alias);
        }
    }

    /** B+ Tree range or point lookup followed by heap fetches. */
    public static final class IndexScan extends PlanNode {
        private final Table table;
        private final String alias;
        private final TableIndex index;
        private final Object lo, hi;
        private final boolean loInc, hiInc, withRid;
        private final String condition;

        public IndexScan(Table table, String alias, TableIndex index, Object lo, boolean loInc, Object hi, boolean hiInc,
                         boolean withRid, String condition) {
            this.table = table;
            this.alias = alias;
            this.index = index;
            this.lo = lo;
            this.loInc = loInc;
            this.hi = hi;
            this.hiInc = hiInc;
            this.withRid = withRid;
            this.condition = condition;
            this.schema = table.schema(alias);
        }

        @Override
        protected Iterator<Object[]> open() {
            Iterator<BPlusTree.Entry> it = index.tree.range(lo, loInc, hi, hiInc);
            return new Lazy() {
                @Override
                protected Object[] compute() {
                    while (it.hasNext()) {
                        BPlusTree.Entry e = it.next();
                        byte[] data = table.heap().read(e.rid());
                        if (data != null) return row(table, data, e.rid(), withRid);
                    }
                    return null;
                }
            };
        }

        @Override
        public String describe() {
            return "IndexScan " + table.name() + (alias.equals(table.name()) ? "" : " AS " + alias)
                    + " USING " + index.info.name() + " (" + condition + ")";
        }
    }

    // ------------------------------------------------------------------ unary operators

    public static final class Filter extends PlanNode {
        private final PlanNode child;
        private final Eval predicate;
        private final String text;

        public Filter(PlanNode child, Eval predicate, String text) {
            this.child = child;
            this.predicate = predicate;
            this.text = text;
            this.schema = child.schema();
        }

        @Override
        protected Iterator<Object[]> open() {
            Iterator<Object[]> in = child.run();
            return new Lazy() {
                @Override
                protected Object[] compute() {
                    while (in.hasNext()) {
                        Object[] r = in.next();
                        if (Values.isTrue(predicate.eval(r))) return r;
                    }
                    return null;
                }
            };
        }

        @Override public String describe() { return "Filter " + text; }
        @Override public List<PlanNode> children() { return List.of(child); }
    }

    public static final class Project extends PlanNode {
        private final PlanNode child;
        private final List<Eval> exprs;
        private final String text;

        public Project(PlanNode child, List<Eval> exprs, Schema out, String text) {
            this.child = child;
            this.exprs = exprs;
            this.schema = out;
            this.text = text;
        }

        @Override
        protected Iterator<Object[]> open() {
            Iterator<Object[]> in = child.run();
            return new Iterator<>() {
                @Override public boolean hasNext() { return in.hasNext(); }
                @Override public Object[] next() {
                    Object[] r = in.next();
                    Object[] out = new Object[exprs.size()];
                    for (int i = 0; i < out.length; i++) out[i] = exprs.get(i).eval(r);
                    return out;
                }
            };
        }

        @Override public String describe() { return "Project " + text; }
        @Override public List<PlanNode> children() { return List.of(child); }
    }

    public static final class Sort extends PlanNode {
        private final PlanNode child;
        private final List<Eval> keys;
        private final List<Boolean> desc;
        private final String text;

        public Sort(PlanNode child, List<Eval> keys, List<Boolean> desc, String text) {
            this.child = child;
            this.keys = keys;
            this.desc = desc;
            this.text = text;
            this.schema = child.schema();
        }

        @Override
        protected Iterator<Object[]> open() {
            List<Object[]> rows = new ArrayList<>();
            Iterator<Object[]> in = child.run();
            while (in.hasNext()) rows.add(in.next());
            // Precompute keys once per row to avoid re-evaluating during the sort.
            int n = rows.size();
            Object[][] keyed = new Object[n][];
            Integer[] order = new Integer[n];
            for (int i = 0; i < n; i++) {
                Object[] ks = new Object[keys.size()];
                for (int k = 0; k < ks.length; k++) ks[k] = keys.get(k).eval(rows.get(i));
                keyed[i] = ks;
                order[i] = i;
            }
            Arrays.sort(order, (x, y) -> {
                for (int k = 0; k < keys.size(); k++) {
                    int c = Values.compare(keyed[x][k], keyed[y][k]);
                    if (c != 0) return desc.get(k) ? -c : c;
                }
                return 0;
            });
            List<Object[]> sorted = new ArrayList<>(n);
            for (Integer i : order) sorted.add(rows.get(i));
            return sorted.iterator();
        }

        @Override public String describe() { return "Sort " + text; }
        @Override public List<PlanNode> children() { return List.of(child); }
    }

    public static final class Limit extends PlanNode {
        private final PlanNode child;
        private final long limit, offset;

        public Limit(PlanNode child, Long limit, Long offset) {
            this.child = child;
            this.limit = limit == null ? Long.MAX_VALUE : limit;
            this.offset = offset == null ? 0 : offset;
            this.schema = child.schema();
        }

        @Override
        protected Iterator<Object[]> open() {
            Iterator<Object[]> in = child.run();
            return new Lazy() {
                private long skipped, emitted;
                @Override
                protected Object[] compute() {
                    while (skipped < offset && in.hasNext()) {
                        in.next();
                        skipped++;
                    }
                    if (emitted >= limit || !in.hasNext()) return null;
                    emitted++;
                    return in.next();
                }
            };
        }

        @Override
        public String describe() {
            return "Limit " + (limit == Long.MAX_VALUE ? "ALL" : limit) + (offset > 0 ? " OFFSET " + offset : "");
        }

        @Override public List<PlanNode> children() { return List.of(child); }
    }

    public static final class Distinct extends PlanNode {
        private final PlanNode child;

        public Distinct(PlanNode child) {
            this.child = child;
            this.schema = child.schema();
        }

        @Override
        protected Iterator<Object[]> open() {
            Iterator<Object[]> in = child.run();
            Set<List<Object>> seen = new HashSet<>();
            return new Lazy() {
                @Override
                protected Object[] compute() {
                    while (in.hasNext()) {
                        Object[] r = in.next();
                        List<Object> key = new ArrayList<>(r.length);
                        for (Object o : r) key.add(Values.hashKey(o));
                        if (seen.add(key)) return r;
                    }
                    return null;
                }
            };
        }

        @Override public String describe() { return "Distinct"; }
        @Override public List<PlanNode> children() { return List.of(child); }
    }

    // ------------------------------------------------------------------ aggregation

    /** One aggregate function call, e.g. SUM(price) or COUNT(DISTINCT city). */
    public record AggSpec(String func, Eval arg, boolean star, boolean distinct, String text) {}

    private interface Acc {
        void add(Object v);
        Object result();
    }

    private static Acc newAcc(AggSpec spec) {
        Acc base;
        switch (spec.func()) {
            case "COUNT":
                base = new Acc() {
                    long n;
                    @Override public void add(Object v) { if (spec.star() || v != null) n++; }
                    @Override public Object result() { return n; }
                };
                break;
            case "SUM":
                base = new Acc() {
                    long lsum; double dsum; boolean fp, any;
                    @Override public void add(Object v) {
                        if (v == null) return;
                        if (!(v instanceof Number num)) throw new SqlException("SUM needs a numeric argument");
                        any = true;
                        if (v instanceof Double || fp) {
                            if (!fp) { dsum = lsum; fp = true; }
                            dsum += num.doubleValue();
                        } else {
                            try { lsum = Math.addExact(lsum, num.longValue()); }
                            catch (ArithmeticException ex) { throw new SqlException("Numeric overflow in SUM"); }
                        }
                    }
                    @Override public Object result() { return !any ? null : (fp ? (Object) dsum : (Object) lsum); }
                };
                break;
            case "AVG":
                base = new Acc() {
                    double sum; long n;
                    @Override public void add(Object v) {
                        if (v == null) return;
                        if (!(v instanceof Number num)) throw new SqlException("AVG needs a numeric argument");
                        sum += num.doubleValue();
                        n++;
                    }
                    @Override public Object result() { return n == 0 ? null : (Object) (sum / n); }
                };
                break;
            case "MIN":
            case "MAX": {
                boolean min = spec.func().equals("MIN");
                base = new Acc() {
                    Object best;
                    @Override public void add(Object v) {
                        if (v == null) return;
                        if (best == null || (min ? Values.compare(v, best) < 0 : Values.compare(v, best) > 0)) best = v;
                    }
                    @Override public Object result() { return best; }
                };
                break;
            }
            default:
                throw new SqlException("Unknown aggregate " + spec.func());
        }
        if (!spec.distinct()) return base;
        Set<Object> seen = new HashSet<>();
        Acc inner = base;
        return new Acc() {
            @Override public void add(Object v) { if (v != null && seen.add(Values.hashKey(v))) inner.add(v); }
            @Override public Object result() { return inner.result(); }
        };
    }

    /** Hash-based GROUP BY. Output rows are the group-key values followed by the aggregate results. */
    public static final class HashAggregate extends PlanNode {
        private final PlanNode child;
        private final List<Eval> groupBy;
        private final List<AggSpec> aggs;
        private final String text;

        public HashAggregate(PlanNode child, List<Eval> groupBy, List<AggSpec> aggs, Schema out, String text) {
            this.child = child;
            this.groupBy = groupBy;
            this.aggs = aggs;
            this.schema = out;
            this.text = text;
        }

        @Override
        protected Iterator<Object[]> open() {
            Map<List<Object>, Object[]> keys = new LinkedHashMap<>();
            Map<List<Object>, Acc[]> groups = new LinkedHashMap<>();
            Iterator<Object[]> in = child.run();
            while (in.hasNext()) {
                Object[] r = in.next();
                List<Object> k = new ArrayList<>(groupBy.size());
                Object[] raw = new Object[groupBy.size()];
                for (int i = 0; i < raw.length; i++) {
                    raw[i] = groupBy.get(i).eval(r);
                    k.add(Values.hashKey(raw[i]));
                }
                Acc[] accs = groups.get(k);
                if (accs == null) {
                    accs = new Acc[aggs.size()];
                    for (int i = 0; i < accs.length; i++) accs[i] = newAcc(aggs.get(i));
                    groups.put(k, accs);
                    keys.put(k, raw);
                }
                for (int i = 0; i < accs.length; i++) {
                    AggSpec s = aggs.get(i);
                    accs[i].add(s.star() ? Boolean.TRUE : s.arg().eval(r));
                }
            }
            if (groups.isEmpty() && groupBy.isEmpty()) {
                Acc[] accs = new Acc[aggs.size()];
                for (int i = 0; i < accs.length; i++) accs[i] = newAcc(aggs.get(i));
                groups.put(Collections.emptyList(), accs);
                keys.put(Collections.emptyList(), new Object[0]);
            }
            List<Object[]> out = new ArrayList<>(groups.size());
            for (Map.Entry<List<Object>, Acc[]> e : groups.entrySet()) {
                Object[] raw = keys.get(e.getKey());
                Object[] row = new Object[raw.length + aggs.size()];
                System.arraycopy(raw, 0, row, 0, raw.length);
                for (int i = 0; i < aggs.size(); i++) row[raw.length + i] = e.getValue()[i].result();
                out.add(row);
            }
            return out.iterator();
        }

        @Override public String describe() { return "HashAggregate " + text; }
        @Override public List<PlanNode> children() { return List.of(child); }
    }

    // ------------------------------------------------------------------ joins

    private static Object[] nulls(int n) {
        return new Object[n];
    }

    /** Tuple-at-a-time join with the inner side materialised once. Used when no equality condition exists. */
    public static final class NestedLoopJoin extends PlanNode {
        private final PlanNode left, right;
        private final Eval cond;
        private final boolean leftJoin;
        private final String text;

        public NestedLoopJoin(PlanNode left, PlanNode right, Eval cond, boolean leftJoin, String text) {
            this.left = left;
            this.right = right;
            this.cond = cond;
            this.leftJoin = leftJoin;
            this.text = text;
            this.schema = left.schema().concat(right.schema());
        }

        @Override
        protected Iterator<Object[]> open() {
            List<Object[]> inner = new ArrayList<>();
            Iterator<Object[]> ri = right.run();
            while (ri.hasNext()) inner.add(ri.next());
            Iterator<Object[]> li = left.run();
            int rightWidth = right.schema().size();
            Deque<Object[]> pending = new ArrayDeque<>();
            return new Lazy() {
                @Override
                protected Object[] compute() {
                    while (pending.isEmpty()) {
                        if (!li.hasNext()) return null;
                        Object[] l = li.next();
                        boolean matched = false;
                        for (Object[] r : inner) {
                            Object[] c = concat(l, r);
                            if (cond == null || Values.isTrue(cond.eval(c))) {
                                pending.add(c);
                                matched = true;
                            }
                        }
                        if (!matched && leftJoin) pending.add(concat(l, nulls(rightWidth)));
                    }
                    return pending.poll();
                }
            };
        }

        @Override public String describe() { return "NestedLoopJoin" + (leftJoin ? " LEFT" : "") + (text.isEmpty() ? "" : " ON " + text); }
        @Override public List<PlanNode> children() { return List.of(left, right); }
    }

    /** Equi-join: builds an in-memory hash table on the right input and probes it with the left. */
    public static final class HashJoin extends PlanNode {
        private final PlanNode left, right;
        private final List<Eval> leftKeys, rightKeys;
        private final Eval residual;
        private final boolean leftJoin;
        private final String text;

        public HashJoin(PlanNode left, PlanNode right, List<Eval> leftKeys, List<Eval> rightKeys, Eval residual,
                        boolean leftJoin, String text) {
            this.left = left;
            this.right = right;
            this.leftKeys = leftKeys;
            this.rightKeys = rightKeys;
            this.residual = residual;
            this.leftJoin = leftJoin;
            this.text = text;
            this.schema = left.schema().concat(right.schema());
        }

        private static List<Object> key(List<Eval> evals, Object[] row) {
            List<Object> k = new ArrayList<>(evals.size());
            for (Eval e : evals) {
                Object v = e.eval(row);
                if (v == null) return null;
                k.add(Values.hashKey(v));
            }
            return k;
        }

        @Override
        protected Iterator<Object[]> open() {
            Map<List<Object>, List<Object[]>> table = new HashMap<>();
            Iterator<Object[]> ri = right.run();
            while (ri.hasNext()) {
                Object[] r = ri.next();
                List<Object> k = key(rightKeys, r);
                if (k != null) table.computeIfAbsent(k, x -> new ArrayList<>()).add(r);
            }
            Iterator<Object[]> li = left.run();
            int rightWidth = right.schema().size();
            Deque<Object[]> pending = new ArrayDeque<>();
            return new Lazy() {
                @Override
                protected Object[] compute() {
                    while (pending.isEmpty()) {
                        if (!li.hasNext()) return null;
                        Object[] l = li.next();
                        boolean matched = false;
                        List<Object> k = key(leftKeys, l);
                        List<Object[]> bucket = k == null ? null : table.get(k);
                        if (bucket != null) {
                            for (Object[] r : bucket) {
                                Object[] c = concat(l, r);
                                if (residual == null || Values.isTrue(residual.eval(c))) {
                                    pending.add(c);
                                    matched = true;
                                }
                            }
                        }
                        if (!matched && leftJoin) pending.add(concat(l, nulls(rightWidth)));
                    }
                    return pending.poll();
                }
            };
        }

        @Override public String describe() { return "HashJoin" + (leftJoin ? " LEFT" : "") + " ON " + text; }
        @Override public List<PlanNode> children() { return List.of(left, right); }
    }

    /** For each left row, probes a B+ Tree on the right table's join column. */
    public static final class IndexNestedLoopJoin extends PlanNode {
        private final PlanNode left;
        private final Table table;
        private final String alias;
        private final TableIndex index;
        private final Eval leftKey;
        private final Eval residual;
        private final boolean leftJoin;
        private final String text;

        public IndexNestedLoopJoin(PlanNode left, Table table, String alias, TableIndex index, Eval leftKey,
                                   Eval residual, boolean leftJoin, String text) {
            this.left = left;
            this.table = table;
            this.alias = alias;
            this.index = index;
            this.leftKey = leftKey;
            this.residual = residual;
            this.leftJoin = leftJoin;
            this.text = text;
            this.schema = left.schema().concat(table.schema(alias));
        }

        @Override
        protected Iterator<Object[]> open() {
            Iterator<Object[]> li = left.run();
            int rightWidth = table.columns().length;
            Deque<Object[]> pending = new ArrayDeque<>();
            return new Lazy() {
                @Override
                protected Object[] compute() {
                    while (pending.isEmpty()) {
                        if (!li.hasNext()) return null;
                        Object[] l = li.next();
                        boolean matched = false;
                        Object k = leftKey.eval(l);
                        if (k != null) {
                            Iterator<BPlusTree.Entry> it = index.tree.range(k, true, k, true);
                            while (it.hasNext()) {
                                byte[] data = table.heap().read(it.next().rid());
                                if (data == null) continue;
                                Object[] c = concat(l, table.decode(data));
                                if (residual == null || Values.isTrue(residual.eval(c))) {
                                    pending.add(c);
                                    matched = true;
                                }
                            }
                        }
                        if (!matched && leftJoin) pending.add(concat(l, nulls(rightWidth)));
                    }
                    return pending.poll();
                }
            };
        }

        @Override
        public String describe() {
            return "IndexNestedLoopJoin" + (leftJoin ? " LEFT" : "") + " " + table.name()
                    + (alias.equals(table.name()) ? "" : " AS " + alias) + " USING " + index.info.name() + " ON " + text;
        }

        @Override public List<PlanNode> children() { return List.of(left); }
    }
}

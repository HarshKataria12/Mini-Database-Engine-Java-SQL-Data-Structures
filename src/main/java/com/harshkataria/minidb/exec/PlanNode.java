package com.harshkataria.minidb.exec;

import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;

/** A physical operator in a Volcano-style (pull-based iterator) query plan. */
public abstract class PlanNode {
    protected Schema schema = Schema.EMPTY;
    public double estRows = 1;
    public double estCost = 0;
    public long actualRows;

    public Schema schema() { return schema; }

    /** Starts execution and returns the row stream. Call through {@link #run()} to record row counts. */
    protected abstract Iterator<Object[]> open();

    /** One-line description of the operator, used by EXPLAIN. */
    public abstract String describe();

    public List<PlanNode> children() { return List.of(); }

    public final Iterator<Object[]> run() {
        actualRows = 0;
        Iterator<Object[]> it = open();
        return new Iterator<>() {
            @Override public boolean hasNext() { return it.hasNext(); }
            @Override public Object[] next() { actualRows++; return it.next(); }
        };
    }

    /** Renders the plan tree. With {@code analyze}, actual row counts are included. */
    public String explain(boolean analyze) {
        StringBuilder sb = new StringBuilder();
        render(sb, "", true, true, analyze);
        return sb.toString();
    }

    private void render(StringBuilder sb, String prefix, boolean last, boolean root, boolean analyze) {
        sb.append(prefix);
        if (!root) sb.append(last ? "└─ " : "├─ ");
        sb.append(describe()).append("  (est rows=").append(Math.max(1, Math.round(estRows)))
                .append(", cost=").append(String.format("%.1f", estCost));
        if (analyze) sb.append(", actual rows=").append(actualRows);
        sb.append(")\n");
        List<PlanNode> kids = children();
        for (int i = 0; i < kids.size(); i++) {
            String childPrefix = root ? "" : prefix + (last ? "   " : "│  ");
            kids.get(i).render(sb, childPrefix, i == kids.size() - 1, false, analyze);
        }
    }

    /** Helper for operators that produce rows on demand. */
    protected abstract static class Lazy implements Iterator<Object[]> {
        private Object[] nextRow;
        private boolean done;

        /** Returns the next row, or null when exhausted. */
        protected abstract Object[] compute();

        @Override
        public boolean hasNext() {
            if (nextRow == null && !done) {
                nextRow = compute();
                if (nextRow == null) done = true;
            }
            return nextRow != null;
        }

        @Override
        public Object[] next() {
            if (!hasNext()) throw new NoSuchElementException();
            Object[] r = nextRow;
            nextRow = null;
            return r;
        }
    }
}

package com.harshkataria.minidb;

import com.harshkataria.minidb.catalog.IndexInfo;
import com.harshkataria.minidb.exec.Eval;
import com.harshkataria.minidb.exec.ExprCompiler;
import com.harshkataria.minidb.exec.PlanNode;
import com.harshkataria.minidb.exec.Planner;
import com.harshkataria.minidb.exec.Schema;
import com.harshkataria.minidb.exec.Table;
import com.harshkataria.minidb.sql.Ast;
import com.harshkataria.minidb.sql.Ast.*;
import com.harshkataria.minidb.storage.RecordId;
import com.harshkataria.minidb.tx.Transaction;
import com.harshkataria.minidb.types.Column;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/** Executes parsed statements against a database inside a given transaction. */
final class Executor {
    private final Database db;
    private final Planner planner;

    Executor(Database db) {
        this.db = db;
        this.planner = new Planner(db::table);
    }

    boolean isDdl(Statement st) {
        return st instanceof CreateTable || st instanceof DropTable || st instanceof CreateIndex
                || st instanceof DropIndex || st instanceof Ast.Checkpoint;
    }

    QueryResult ddl(Statement st) {
        if (st instanceof CreateTable ct) return QueryResult.message(db.createTable(ct));
        if (st instanceof DropTable dt) return QueryResult.message(db.dropTable(dt));
        if (st instanceof CreateIndex ci) return QueryResult.message(db.createIndex(ci));
        if (st instanceof DropIndex di) return QueryResult.message(db.dropIndex(di));
        db.checkpoint();
        return QueryResult.message("CHECKPOINT");
    }

    QueryResult run(Statement st, Transaction tx) {
        if (st instanceof Select s) return select(s);
        if (st instanceof Insert i) return insert(i, tx);
        if (st instanceof Update u) return update(u, tx);
        if (st instanceof Delete d) return delete(d, tx);
        if (st instanceof Explain e) return explain(e);
        if (st instanceof ShowTables) return showTables();
        if (st instanceof Describe d) return describe(d.table());
        if (st instanceof Analyze a) return analyze(a);
        throw new SqlException("Unsupported statement: " + st.getClass().getSimpleName());
    }

    // ------------------------------------------------------------------ queries

    private QueryResult select(Select s) {
        PlanNode plan = planner.planSelect(s);
        List<Object[]> rows = new ArrayList<>();
        Iterator<Object[]> it = plan.run();
        while (it.hasNext()) rows.add(it.next());
        List<String> names = new ArrayList<>();
        for (Schema.Col c : plan.schema().columns()) names.add(c.name());
        return QueryResult.rows(names, rows);
    }

    private QueryResult explain(Explain e) {
        PlanNode plan = planner.planSelect(e.select());
        BufferPoolSnapshot before = null;
        long start = 0;
        if (e.analyze()) {
            before = new BufferPoolSnapshot(db);
            start = System.nanoTime();
            Iterator<Object[]> it = plan.run();
            while (it.hasNext()) it.next();
        }
        StringBuilder text = new StringBuilder(plan.explain(e.analyze()));
        if (e.analyze()) {
            double ms = (System.nanoTime() - start) / 1e6;
            text.append(String.format("Execution time: %.2f ms | buffer pool: %d hits, %d misses%n", ms,
                    db.bufferPool().hits() - before.hits, db.bufferPool().misses() - before.misses));
        }
        List<Object[]> rows = new ArrayList<>();
        for (String line : text.toString().split("\n")) rows.add(new Object[]{line});
        return QueryResult.rows(List.of("QUERY PLAN"), rows);
    }

    private static final class BufferPoolSnapshot {
        final long hits, misses;
        BufferPoolSnapshot(Database db) {
            hits = db.bufferPool().hits();
            misses = db.bufferPool().misses();
        }
    }

    private QueryResult showTables() {
        List<Object[]> rows = new ArrayList<>();
        for (Table t : db.tables().values()) {
            StringBuilder idx = new StringBuilder();
            for (IndexInfo i : t.info().indexes()) {
                if (idx.length() > 0) idx.append(", ");
                idx.append(i.name()).append('(').append(i.column()).append(')');
            }
            rows.add(new Object[]{t.name(), t.rowCount(), t.columns().length, idx.toString()});
        }
        return QueryResult.rows(List.of("table", "rows", "columns", "indexes"), rows);
    }

    private QueryResult describe(String name) {
        Table t = db.table(name);
        List<Object[]> rows = new ArrayList<>();
        for (Column c : t.columns()) {
            String key = "";
            for (IndexInfo i : t.info().indexes()) {
                if (i.column().equals(c.name())) key = c.primaryKey() ? "PRI" : (i.unique() ? "UNI" : "IDX");
            }
            rows.add(new Object[]{c.name(), c.typeName(), c.notNull() ? "NO" : "YES", key});
        }
        return QueryResult.rows(List.of("column", "type", "nullable", "key"), rows);
    }

    private QueryResult analyze(Analyze a) {
        if (a.table() == null) {
            for (Table t : db.tables().values()) t.analyze();
            return QueryResult.message("ANALYZE " + db.tables().size() + " tables");
        }
        db.table(a.table()).analyze();
        return QueryResult.message("ANALYZE " + a.table());
    }

    // ------------------------------------------------------------------ DML

    private QueryResult insert(Insert ins, Transaction tx) {
        Table t = db.table(ins.table());
        int width = t.columns().length;
        int[] target;
        if (ins.columns() == null) {
            target = new int[width];
            for (int i = 0; i < width; i++) target[i] = i;
        } else {
            target = new int[ins.columns().size()];
            Set<Integer> used = new HashSet<>();
            for (int i = 0; i < target.length; i++) {
                int idx = t.info().columnIndex(ins.columns().get(i));
                if (idx < 0) throw new SqlException("Unknown column: " + ins.columns().get(i));
                if (!used.add(idx)) throw new SqlException("Column listed twice: " + ins.columns().get(i));
                target[i] = idx;
            }
        }
        long n = 0;
        for (List<Expr> exprs : ins.rows()) {
            if (exprs.size() != target.length) {
                throw new SqlException("INSERT has " + target.length + " target columns but " + exprs.size() + " values");
            }
            Object[] row = new Object[width];
            for (int i = 0; i < target.length; i++) row[target[i]] = ExprCompiler.constant(exprs.get(i)).eval(new Object[0]);
            t.insert(tx, row);
            n++;
        }
        return QueryResult.affected("INSERT " + n, n);
    }

    private List<Object[]> matching(Table t, Expr where) {
        PlanNode scan = planner.planDmlScan(t, where);
        List<Object[]> hits = new ArrayList<>();
        Iterator<Object[]> it = scan.run();
        while (it.hasNext()) hits.add(it.next());
        return hits;
    }

    private QueryResult update(Update u, Transaction tx) {
        Table t = db.table(u.table());
        Schema schema = t.schema(t.name());
        int[] cols = new int[u.sets().size()];
        Eval[] evals = new Eval[cols.length];
        for (int i = 0; i < cols.length; i++) {
            Assignment a = u.sets().get(i);
            cols[i] = t.info().columnIndex(a.column());
            if (cols[i] < 0) throw new SqlException("Unknown column: " + a.column());
            evals[i] = new ExprCompiler(schema, null).compile(a.value());
        }
        List<Object[]> hits = matching(t, u.where());
        for (Object[] hit : hits) {
            RecordId rid = (RecordId) hit[hit.length - 1];
            Object[] old = Arrays.copyOf(hit, hit.length - 1);
            Object[] row = old.clone();
            for (int i = 0; i < cols.length; i++) row[cols[i]] = evals[i].eval(old);
            t.update(tx, rid, row);
        }
        return QueryResult.affected("UPDATE " + hits.size(), hits.size());
    }

    private QueryResult delete(Delete d, Transaction tx) {
        Table t = db.table(d.table());
        List<Object[]> hits = matching(t, d.where());
        for (Object[] hit : hits) t.delete(tx, (RecordId) hit[hit.length - 1]);
        return QueryResult.affected("DELETE " + hits.size(), hits.size());
    }
}

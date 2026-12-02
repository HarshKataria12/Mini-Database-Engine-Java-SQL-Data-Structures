package com.harshkataria.minidb;

import com.harshkataria.minidb.sql.Ast;
import com.harshkataria.minidb.sql.Ast.Statement;
import com.harshkataria.minidb.sql.Parser;
import com.harshkataria.minidb.tx.Transaction;

import java.util.ArrayList;
import java.util.List;

/**
 * A connection to a {@link Database}. Outside an explicit transaction every statement runs in its own
 * atomic autocommit transaction. {@code BEGIN} holds the database gate until {@code COMMIT}/{@code ROLLBACK},
 * and a failing statement inside a transaction is undone on its own without aborting the transaction.
 */
public final class Session {
    private final Database db;
    private final Executor executor;
    private Transaction tx;
    private boolean explicit;

    Session(Database db) {
        this.db = db;
        this.executor = new Executor(db);
    }

    public boolean inTransaction() {
        return explicit;
    }

    public QueryResult execute(String sql) {
        return execute(Parser.parse(sql));
    }

    /** Executes a semicolon-separated script, stopping at the first error. */
    public List<QueryResult> executeScript(String sql) {
        List<QueryResult> out = new ArrayList<>();
        for (Statement st : Parser.parseScript(sql)) out.add(execute(st));
        return out;
    }

    /** Executes a script, handing each result to {@code sink} as soon as its statement finishes. */
    public void executeScript(String sql, java.util.function.Consumer<QueryResult> sink) {
        for (Statement st : Parser.parseScript(sql)) sink.accept(execute(st));
    }

    public QueryResult execute(Statement st) {
        if (st instanceof Ast.Begin) {
            if (explicit) throw new SqlException("Already in a transaction");
            db.acquire();
            tx = db.newTransaction();
            explicit = true;
            return QueryResult.message("BEGIN");
        }
        if (st instanceof Ast.Commit) {
            if (!explicit) return QueryResult.message("No active transaction");
            try {
                tx.commit();
            } finally {
                end();
            }
            return QueryResult.message("COMMIT");
        }
        if (st instanceof Ast.Rollback) {
            if (!explicit) return QueryResult.message("No active transaction");
            try {
                tx.rollback();
            } finally {
                end();
            }
            return QueryResult.message("ROLLBACK");
        }
        if (executor.isDdl(st)) {
            if (explicit) throw new SqlException("DDL statements cannot run inside a transaction; COMMIT or ROLLBACK first");
            db.acquire();
            try {
                return executor.ddl(st);
            } finally {
                db.release();
            }
        }
        if (explicit) {
            int mark = tx.mark();
            try {
                return executor.run(st, tx);
            } catch (RuntimeException e) {
                tx.rollbackTo(mark);
                throw e;
            }
        }
        db.acquire();
        try {
            Transaction t = db.newTransaction();
            QueryResult r;
            try {
                r = executor.run(st, t);
            } catch (RuntimeException e) {
                t.rollback();
                throw e;
            }
            t.commit();
            db.maybeCheckpoint();
            return r;
        } finally {
            db.release();
        }
    }

    private void end() {
        db.maybeCheckpoint();
        explicit = false;
        tx = null;
        db.release();
    }

    /** Rolls back any open transaction. */
    public void close() {
        if (explicit) {
            try {
                tx.rollback();
            } finally {
                end();
            }
        }
    }
}

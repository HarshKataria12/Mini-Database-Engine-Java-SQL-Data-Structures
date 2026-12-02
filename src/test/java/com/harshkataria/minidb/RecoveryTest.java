package com.harshkataria.minidb;

import com.harshkataria.minidb.tx.Recovery;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Crash-recovery tests. {@code simulateCrash(false)} loses every unflushed data page (forces REDO);
 * {@code simulateCrash(true)} writes all dirty pages including uncommitted changes first (forces UNDO).
 */
class RecoveryTest {
    @TempDir
    Path dir;

    private Path dbDir() {
        return dir.resolve("db");
    }

    private Database open() {
        return Database.open(dbDir());
    }

    private static List<List<Object>> rows(Database db, String sql) {
        List<List<Object>> out = new ArrayList<>();
        for (Object[] r : db.execute(sql).rows()) out.add(java.util.Arrays.asList(r));
        return out;
    }

    private static List<Object> row(Object... v) {
        return java.util.Arrays.asList(v);
    }

    private void seed(Database db) {
        Session s = db.session();
        s.execute("CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(20))");
        s.execute("CREATE INDEX idx_v ON t(v)");
        s.execute("INSERT INTO t VALUES (1, 'one'), (2, 'two'), (3, 'three')");
    }

    @Test
    void committedWorkSurvivesCrashWithNoPagesFlushed_redo() {
        Database db = open();
        seed(db);
        Session s = db.session();
        s.execute("INSERT INTO t VALUES (4, 'four')");
        s.execute("UPDATE t SET v = 'TWO' WHERE id = 2");
        s.execute("DELETE FROM t WHERE id = 1");
        db.simulateCrash(false);

        try (Database again = open()) {
            assertNotNull(again.recoveryReport(), "unclean shutdown must trigger recovery");
            assertTrue(again.recoveryReport().redone() > 0);
            assertEquals(List.of(row(2, "TWO"), row(3, "three"), row(4, "four")), rows(again, "SELECT id, v FROM t ORDER BY id"));
            // indexes were rebuilt and agree with the heap
            assertEquals(List.of(row(4)), rows(again, "SELECT id FROM t WHERE v = 'four'"));
            assertEquals(List.of(row(2)), rows(again, "SELECT id FROM t WHERE id = 2"));
            assertEquals(0, rows(again, "SELECT id FROM t WHERE v = 'two'").size());
        }
    }

    @Test
    void uncommittedWorkIsRolledBackEvenIfItsPagesReachedDisk_undo() {
        Database db = open();
        seed(db);
        Session s = db.session();
        s.execute("BEGIN");
        s.execute("INSERT INTO t VALUES (10, 'ten'), (11, 'eleven')");
        s.execute("DELETE FROM t WHERE id = 1");
        s.execute("UPDATE t SET v = 'changed' WHERE id = 3");
        db.simulateCrash(true); // dirty pages with uncommitted changes ARE written

        try (Database again = open()) {
            Recovery.Report r = again.recoveryReport();
            assertNotNull(r);
            assertEquals(1, r.losers());
            assertTrue(r.undone() >= 4);
            assertEquals(List.of(row(1, "one"), row(2, "two"), row(3, "three")), rows(again, "SELECT id, v FROM t ORDER BY id"));
            assertEquals(List.of(row(1)), rows(again, "SELECT id FROM t WHERE v = 'one'"));
            assertEquals(0, rows(again, "SELECT id FROM t WHERE v = 'changed'").size());
        }
    }

    @Test
    void mixOfCommittedRolledBackAndInFlightTransactions() {
        for (boolean flush : new boolean[]{false, true}) {
            Path d = dir.resolve("mix-" + flush);
            Database db = Database.open(d);
            Session s = db.session();
            s.execute("CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(20))");
            s.execute("BEGIN");
            s.execute("INSERT INTO t VALUES (1, 'A'), (2, 'A')");
            s.execute("COMMIT");
            s.execute("BEGIN");
            s.execute("INSERT INTO t VALUES (3, 'B')");
            s.execute("UPDATE t SET v = 'B' WHERE id = 1");
            s.execute("ROLLBACK");
            s.execute("BEGIN");
            s.execute("INSERT INTO t VALUES (4, 'C')");
            s.execute("DELETE FROM t WHERE id = 2");
            s.execute("COMMIT");
            s.execute("BEGIN");
            s.execute("INSERT INTO t VALUES (5, 'D')");
            s.execute("UPDATE t SET v = 'D' WHERE id = 4");
            db.simulateCrash(flush);

            try (Database again = Database.open(d)) {
                assertEquals(List.of(row(1, "A"), row(4, "C")), rows(again, "SELECT id, v FROM t ORDER BY id"), "flush=" + flush);
            }
        }
    }

    @Test
    void statementLevelUndoFollowedByCrashDoesNotDoubleUndo() {
        Database db = open();
        seed(db);
        Session s = db.session();
        s.execute("BEGIN");
        s.execute("INSERT INTO t VALUES (20, 'kept-until-crash')");
        assertThrows(SqlException.class, () -> s.execute("INSERT INTO t VALUES (21, 'x'), (22, 'y'), (1, 'dup')"));
        s.execute("UPDATE t SET v = 'later' WHERE id = 2");
        db.simulateCrash(true);

        try (Database again = open()) {
            assertEquals(List.of(row(1, "one"), row(2, "two"), row(3, "three")), rows(again, "SELECT id, v FROM t ORDER BY id"));
        }
    }

    @Test
    void recoveryIsIdempotentWhenTheSystemCrashesAgainImmediately() {
        Database db = open();
        seed(db);
        Session s = db.session();
        s.execute("INSERT INTO t VALUES (7, 'seven')");
        s.execute("BEGIN");
        s.execute("DELETE FROM t WHERE id = 3");
        db.simulateCrash(true);
        for (int i = 0; i < 3; i++) {
            Database again = open();
            assertEquals(List.of(row(1), row(2), row(3), row(7)), rows(again, "SELECT id FROM t ORDER BY id"), "round " + i);
            if (i < 2) again.simulateCrash(i == 0);
            else again.close();
        }
    }

    @Test
    void cleanShutdownNeedsNoRecovery() throws IOException {
        Database db = open();
        seed(db);
        db.execute("INSERT INTO t VALUES (9, 'nine')");
        db.close();
        assertTrue(Files.size(dbDir().resolve("wal.log")) <= 16, "log is truncated at a clean shutdown");
        try (Database again = open()) {
            assertNull(again.recoveryReport());
            assertEquals(4L, again.execute("SELECT COUNT(*) FROM t").scalar());
        }
    }

    @Test
    void tornLogTailIsIgnored() throws IOException {
        Database db = open();
        seed(db);
        db.execute("INSERT INTO t VALUES (5, 'five')");
        db.simulateCrash(false);
        // simulate a half-written record at the end of the log
        Files.write(dbDir().resolve("wal.log"), new byte[]{0, 0, 1, 0, 42, 42, 42, 42, 7, 7, 7}, StandardOpenOption.APPEND);
        try (Database again = open()) {
            assertEquals(List.of(row(1), row(2), row(3), row(5)), rows(again, "SELECT id FROM t ORDER BY id"));
        }
    }

    @Test
    void checkpointBoundsTheLog() throws IOException {
        Database db = Database.open(dbDir(), new Options(2048, false, 20_000));
        db.execute("CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(100))");
        Session s = db.session();
        for (int i = 0; i < 400; i++) s.execute("INSERT INTO t VALUES (" + i + ", '" + "x".repeat(80) + "')");
        assertTrue(Files.size(dbDir().resolve("wal.log")) < 60_000, "automatic checkpoints must keep the log small");
        db.simulateCrash(false);
        try (Database again = open()) {
            assertEquals(400L, again.execute("SELECT COUNT(*) FROM t").scalar());
        }
    }

    /**
     * Randomised crash test: run random transactions against the engine and a trivial in-memory model, crash at a
     * random moment (randomly flushing or dropping data pages), recover, and require exact equality with the
     * model of committed state. Repeats several crash/recover cycles on the same database.
     */
    @Test
    void randomizedCrashFuzzMatchesModelOfCommittedState() {
        for (long seed = 1; seed <= 24; seed++) {
            Path d = dir.resolve("fuzz-" + seed);
            Random rnd = new Random(seed);
            Map<Integer, String> committed = new TreeMap<>();
            // vary the pressure: tiny pools force dirty pages to be evicted mid-transaction (steal),
            // small checkpoint thresholds make the log restart often
            Options opts = new Options(seed % 2 == 0 ? 16 : 2048, false, seed % 3 == 0 ? 3000 : 8L << 20);
            Database db = Database.open(d, opts);
            db.execute("CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(30))");
            db.execute("CREATE INDEX idx_v ON t(v)");
            for (int cycle = 0; cycle < 4; cycle++) {
                Session s = db.session();
                int statements = 30 + rnd.nextInt(80);
                Map<Integer, String> shadow = null; // non-null while a transaction is open
                for (int i = 0; i < statements; i++) {
                    int action = rnd.nextInt(10);
                    if (shadow == null && action < 3) {
                        s.execute("BEGIN");
                        shadow = new TreeMap<>(committed);
                        continue;
                    }
                    if (shadow != null && action == 9) {
                        if (rnd.nextBoolean()) {
                            s.execute("COMMIT");
                            committed = shadow;
                        } else {
                            s.execute("ROLLBACK");
                        }
                        shadow = null;
                        continue;
                    }
                    Map<Integer, String> target = shadow != null ? shadow : committed;
                    int id = rnd.nextInt(40);
                    String v = "v" + rnd.nextInt(8) + "-" + "p".repeat(rnd.nextInt(24));
                    try {
                        switch (rnd.nextInt(3)) {
                            case 0:
                                s.execute("INSERT INTO t VALUES (" + id + ", '" + v + "')");
                                assertNull(target.put(id, v), "insert of existing id must have failed");
                                break;
                            case 1:
                                int n = (int) s.execute("UPDATE t SET v = '" + v + "' WHERE id = " + id).affected();
                                assertEquals(target.containsKey(id) ? 1 : 0, n);
                                if (n == 1) target.put(id, v);
                                break;
                            default:
                                int m = (int) s.execute("DELETE FROM t WHERE id = " + id).affected();
                                assertEquals(target.containsKey(id) ? 1 : 0, m);
                                target.remove(id);
                        }
                    } catch (SqlException e) {
                        assertTrue(e.getMessage().contains("unique constraint"), e.getMessage());
                        assertTrue(target.containsKey(id));
                    }
                }
                db.simulateCrash(rnd.nextBoolean());
                db = Database.open(d, opts);
                Map<Integer, String> actual = new TreeMap<>();
                for (Object[] r : db.execute("SELECT id, v FROM t").rows()) actual.put((Integer) r[0], (String) r[1]);
                assertEquals(committed, actual, "seed " + seed + " cycle " + cycle);
                // the rebuilt indexes must agree with the heap too
                for (Map.Entry<Integer, String> e : committed.entrySet()) {
                    assertEquals(e.getValue(), db.execute("SELECT v FROM t WHERE id = " + e.getKey()).scalar());
                }
                long viaIndex = 0;
                for (int k = 0; k < 8; k++) {
                    viaIndex += db.execute("SELECT COUNT(*) FROM t WHERE v LIKE 'v" + k + "-%'").rows().size() > 0
                            ? (Long) db.execute("SELECT COUNT(*) FROM t WHERE v LIKE 'v" + k + "-%'").scalar() : 0;
                }
                assertEquals(committed.size(), viaIndex);
            }
            db.close();
        }
    }
}

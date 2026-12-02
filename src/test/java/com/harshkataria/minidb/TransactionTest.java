package com.harshkataria.minidb;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TransactionTest extends DbTest {

    @BeforeEach
    void schema() {
        s.executeScript("CREATE TABLE acct (id INT PRIMARY KEY, owner VARCHAR(20), balance INT);"
                + "CREATE INDEX idx_owner ON acct(owner);"
                + "INSERT INTO acct VALUES (1, 'ann', 100), (2, 'bob', 50), (3, 'cat', 0)");
    }

    private long total() {
        return (Long) one("SELECT SUM(balance) FROM acct");
    }

    @Test
    void commitMakesChangesVisibleAndRollbackUndoesThem() {
        s.execute("BEGIN");
        assertTrue(s.inTransaction());
        s.execute("UPDATE acct SET balance = balance - 30 WHERE id = 1");
        s.execute("UPDATE acct SET balance = balance + 30 WHERE id = 2");
        assertEquals(70, one("SELECT balance FROM acct WHERE id = 1"), "a transaction sees its own writes");
        s.execute("COMMIT");
        assertFalse(s.inTransaction());
        assertEquals(70, one("SELECT balance FROM acct WHERE id = 1"));

        s.execute("BEGIN");
        s.execute("DELETE FROM acct WHERE id = 3");
        s.execute("INSERT INTO acct VALUES (4, 'dan', 5)");
        s.execute("UPDATE acct SET owner = 'zed' WHERE id = 1");
        assertEquals(3L, one("SELECT COUNT(*) FROM acct"));
        s.execute("ROLLBACK");
        assertEquals(3L, one("SELECT COUNT(*) FROM acct"));
        assertEquals("ann", one("SELECT owner FROM acct WHERE id = 1"));
        assertEquals(List.of(row(3)), q("SELECT id FROM acct WHERE id = 3"));
        assertEquals(0, q("SELECT * FROM acct WHERE id = 4").size());
        assertEquals(150L, total());
    }

    @Test
    void rollbackRestoresIndexesToo() {
        s.execute("BEGIN");
        for (int i = 0; i < 40; i++) {
            StringBuilder sb = new StringBuilder("INSERT INTO acct VALUES ");
            for (int j = 0; j < 50; j++) sb.append(j > 0 ? ", " : "").append("(").append(1000 + i * 50 + j).append(", 'filler").append(i * 50 + j).append("', 1)");
            s.execute(sb.toString());
        }
        s.execute("COMMIT");
        s.execute("BEGIN");
        s.execute("UPDATE acct SET owner = 'moved' WHERE id = 1");
        s.execute("DELETE FROM acct WHERE owner = 'bob'");
        s.execute("INSERT INTO acct VALUES (9, 'new', 1)");
        s.execute("ROLLBACK");
        assertTrue(plan("SELECT * FROM acct WHERE owner = 'ann'").contains("IndexScan"), "sanity: query below goes through the index");
        assertEquals(List.of(row(1)), q("SELECT id FROM acct WHERE owner = 'ann'"));
        assertEquals(List.of(row(2)), q("SELECT id FROM acct WHERE owner = 'bob'"));
        assertEquals(0, q("SELECT id FROM acct WHERE owner = 'moved'").size());
        assertEquals(0, q("SELECT id FROM acct WHERE id = 9").size());
        // the primary key slot freed by the rolled-back insert is usable again
        s.execute("INSERT INTO acct VALUES (9, 'later', 1)");
    }

    @Test
    void failedStatementInsideTransactionIsUndoneButTransactionContinues() {
        s.execute("BEGIN");
        s.execute("INSERT INTO acct VALUES (10, 'ok', 1)");
        // the 2nd row violates the primary key: the whole statement (including row 11) must be undone
        assertThrows(SqlException.class, () -> s.execute("INSERT INTO acct VALUES (11, 'half', 1), (1, 'dup', 1)"));
        assertEquals(0, q("SELECT * FROM acct WHERE id = 11").size());
        assertEquals(1, q("SELECT * FROM acct WHERE id = 10").size());
        assertThrows(SqlException.class, () -> s.execute("UPDATE acct SET id = 2 WHERE id IN (1, 3)"));
        assertEquals(List.of(row(1), row(2), row(3), row(10)), q("SELECT id FROM acct ORDER BY id"));
        s.execute("COMMIT");
        assertEquals(4L, one("SELECT COUNT(*) FROM acct"));
    }

    @Test
    void autocommitStatementsAreAtomic() {
        assertThrows(SqlException.class, () -> s.execute("INSERT INTO acct VALUES (20, 'a', 1), (21, 'b', 1), (1, 'dup', 1)"));
        assertEquals(3L, one("SELECT COUNT(*) FROM acct"));
        assertThrows(SqlException.class, () -> s.execute("UPDATE acct SET balance = balance / (balance - 50)"));
        assertEquals(150L, total(), "a statement that fails half-way must not leave partial updates");
    }

    @Test
    void transactionControlErrors() {
        assertEquals("No active transaction", s.execute("COMMIT").message());
        assertEquals("No active transaction", s.execute("ROLLBACK").message());
        s.execute("BEGIN");
        assertTrue(assertThrows(SqlException.class, () -> s.execute("BEGIN")).getMessage().contains("Already"));
        assertTrue(assertThrows(SqlException.class, () -> s.execute("CREATE TABLE x (a INT)")).getMessage().contains("inside a transaction"));
        s.execute("ROLLBACK");
        s.execute("CREATE TABLE x (a INT)");
    }

    @Test
    void anotherSessionWaitsForOpenTransaction() throws Exception {
        Session other = db.session();
        s.execute("BEGIN");
        s.execute("UPDATE acct SET balance = 0 WHERE id = 1");
        long[] seen = {-1};
        Thread t = new Thread(() -> seen[0] = ((Number) other.execute("SELECT balance FROM acct WHERE id = 1").scalar()).longValue());
        t.start();
        Thread.sleep(200);
        assertTrue(t.isAlive(), "reader must block while the writer's transaction is open (serializable isolation)");
        s.execute("ROLLBACK");
        t.join(5000);
        assertEquals(100L, seen[0], "reader never sees uncommitted data");
    }

    @Test
    void closingSessionRollsBackOpenTransaction() {
        s.execute("BEGIN");
        s.execute("DELETE FROM acct");
        s.close();
        assertEquals(3L, one("SELECT COUNT(*) FROM acct"));
    }

    @Test
    void manyConcurrentAutocommitWritersDoNotCorruptData() throws Exception {
        s.execute("CREATE TABLE ctr (id INT PRIMARY KEY, who INT)");
        int threads = 6, per = 150;
        Thread[] ts = new Thread[threads];
        Throwable[] failure = {null};
        for (int t = 0; t < threads; t++) {
            int id = t;
            ts[t] = new Thread(() -> {
                try {
                    Session mine = db.session();
                    for (int i = 0; i < per; i++) mine.execute("INSERT INTO ctr VALUES (" + (id * 1000 + i) + ", " + id + ")");
                } catch (Throwable e) {
                    failure[0] = e;
                }
            });
            ts[t].start();
        }
        for (Thread t : ts) t.join();
        assertNull(failure[0]);
        assertEquals((long) threads * per, one("SELECT COUNT(*) FROM ctr"));
        assertEquals((long) threads, one("SELECT COUNT(DISTINCT who) FROM ctr"));
    }
}

package com.harshkataria.minidb;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class PersistenceTest {
    @TempDir
    Path dir;

    @Test
    void dataSchemaAndIndexesSurviveCleanRestart() {
        Path d = dir.resolve("db");
        try (Database db = Database.open(d)) {
            Session s = db.session();
            s.execute("CREATE TABLE people (id INT PRIMARY KEY, name VARCHAR(30) NOT NULL, age INT)");
            s.execute("CREATE INDEX idx_age ON people(age)");
            s.execute("INSERT INTO people VALUES (1, 'a', 30), (2, 'b', 40)");
            s.execute("CREATE TABLE gone (x INT)");
            s.execute("DROP TABLE gone");
        }
        try (Database db = Database.open(d)) {
            assertEquals(1, db.tables().size());
            assertFalse(Files.exists(d.resolve("gone.tbl")));
            Session s = db.session();
            assertEquals(2L, s.execute("SELECT COUNT(*) FROM people").scalar());
            assertEquals("b", s.execute("SELECT name FROM people WHERE id = 2").scalar());
            assertTrue(s.execute("EXPLAIN SELECT * FROM people WHERE id = 2").rows().get(1)[0].toString().contains("IndexScan"));
            assertTrue(assertThrows(SqlException.class, () -> s.execute("INSERT INTO people VALUES (1, 'dup', 1)")).getMessage().contains("unique"));
            assertTrue(assertThrows(SqlException.class, () -> s.execute("INSERT INTO people VALUES (3, NULL, 1)")).getMessage().contains("NULL"));
            s.execute("INSERT INTO people VALUES (3, 'c', 40)");
        }
        try (Database db = Database.open(d)) {
            assertEquals(2L, db.execute("SELECT COUNT(*) FROM people WHERE age = 40").scalar());
        }
    }

    @Test
    void secondOpenOfSameDirectoryIsRejected() {
        Path d = dir.resolve("locked");
        try (Database db = Database.open(d)) {
            assertNotNull(db.directory());
            assertTrue(assertThrows(SqlException.class, () -> Database.open(d)).getMessage().contains("already open"));
        }
        Database.open(d).close(); // lock released on close
    }

    @Test
    void largeDatasetWithTinyBufferPoolStaysCorrect() {
        Path d = dir.resolve("big");
        int n = 8000;
        Random rnd = new Random(5);
        try (Database db = Database.open(d, Options.defaults().withBufferPoolPages(16).withSyncOnCommit(false))) {
            Session s = db.session();
            s.execute("CREATE TABLE t (id INT PRIMARY KEY, grp INT, pad VARCHAR(60))");
            s.execute("CREATE INDEX idx_grp ON t(grp)");
            s.execute("BEGIN");
            for (int i = 0; i < n; i += 100) {
                StringBuilder sb = new StringBuilder("INSERT INTO t VALUES ");
                for (int j = i; j < i + 100; j++) sb.append(j > i ? "," : "").append("(").append(j).append(",").append(j % 97).append(",'").append("x".repeat(40)).append("')");
                s.execute(sb.toString());
            }
            s.execute("COMMIT");
            assertTrue(db.bufferPool().evictions() > 100, "a 16-page pool must be evicting constantly");
            assertEquals((long) n, s.execute("SELECT COUNT(*) FROM t").scalar());
            for (int i = 0; i < 200; i++) {
                int id = rnd.nextInt(n);
                assertEquals(id % 97, s.execute("SELECT grp FROM t WHERE id = " + id).scalar());
            }
            s.execute("DELETE FROM t WHERE id % 2 = 0");
            assertEquals((long) n / 2, s.execute("SELECT COUNT(*) FROM t").scalar());
        }
        try (Database db = Database.open(d, Options.defaults().withBufferPoolPages(16))) {
            assertEquals(n / 2L, db.execute("SELECT COUNT(*) FROM t").scalar());
            assertEquals(0L, db.execute("SELECT COUNT(*) FROM t WHERE id = 10").scalar());
            assertEquals(1L, db.execute("SELECT COUNT(*) FROM t WHERE id = 11").scalar());
        }
    }

    @Test
    void deletedSpaceIsReusedSoFilesDoNotGrowForever() throws Exception {
        Path d = dir.resolve("churn");
        try (Database db = Database.open(d, Options.defaults().withSyncOnCommit(false))) {
            Session s = db.session();
            s.execute("CREATE TABLE t (id INT PRIMARY KEY, pad VARCHAR(100))");
            for (int round = 0; round < 8; round++) {
                s.execute("BEGIN");
                for (int i = 0; i < 1000; i += 100) {
                    StringBuilder sb = new StringBuilder("INSERT INTO t VALUES ");
                    for (int j = i; j < i + 100; j++) sb.append(j > i ? "," : "").append("(").append(j).append(",'").append("p".repeat(90)).append("')");
                    s.execute(sb.toString());
                }
                s.execute("COMMIT");
                s.execute("DELETE FROM t");
            }
        }
        assertTrue(Files.size(d.resolve("t.tbl")) < 4096L * 80, "heap grew to " + Files.size(d.resolve("t.tbl")) + " bytes despite constant live size");
    }
}

package com.harshkataria.minidb;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Verifies access-path and join-strategy decisions, and that indexed and non-indexed plans agree on results. */
class PlannerTest extends DbTest {
    private static final int N = 3000;

    @BeforeEach
    void data() {
        s.execute("CREATE TABLE a (id INT PRIMARY KEY, grp INT, label VARCHAR(20))");
        s.execute("CREATE TABLE b (id INT PRIMARY KEY, a_id INT, v INT)");
        s.execute("CREATE TABLE plain (id INT, grp INT, label VARCHAR(20))");
        s.execute("BEGIN");
        for (int i = 0; i < N; i += 100) {
            StringBuilder ra = new StringBuilder("INSERT INTO a VALUES "), rp = new StringBuilder("INSERT INTO plain VALUES "), rb = new StringBuilder("INSERT INTO b VALUES ");
            for (int j = i; j < i + 100; j++) {
                String sep = j > i ? ", " : "";
                String row = "(" + j + ", " + (j % 30) + ", 'L" + j + "')";
                ra.append(sep).append(row);
                rp.append(sep).append(row);
                rb.append(sep).append("(").append(j).append(", ").append((j * 7) % N).append(", ").append(j % 10).append(")");
            }
            s.execute(ra.toString());
            s.execute(rp.toString());
            s.execute(rb.toString());
        }
        s.execute("COMMIT");
        s.execute("ANALYZE");
    }

    @Test
    void primaryKeyEqualityUsesIndexScan() {
        String p = plan("SELECT * FROM a WHERE id = 1234");
        assertTrue(p.contains("IndexScan a USING pk_a"), p);
        assertFalse(p.contains("SeqScan"), p);
        assertEquals(row(1234, 4, "L1234"), q("SELECT * FROM a WHERE id = 1234").get(0));
        assertTrue(plan("SELECT * FROM a WHERE 1234 = id").contains("IndexScan"), "constant on the left works too");
    }

    @Test
    void withoutIndexItScansAndFilters() {
        String p = plan("SELECT * FROM plain WHERE id = 1234");
        assertTrue(p.contains("SeqScan plain"), p);
        assertTrue(p.contains("Filter"), p);
        assertEquals(1, q("SELECT * FROM plain WHERE id = 1234").size());
    }

    @Test
    void narrowRangeUsesIndexAndWideRangeDoesNot() {
        assertTrue(plan("SELECT * FROM a WHERE id BETWEEN 100 AND 110").contains("IndexScan"));
        assertTrue(plan("SELECT * FROM a WHERE id >= 100 AND id < 105").contains("IndexScan"));
        String wide = plan("SELECT * FROM a WHERE id > 5");
        assertTrue(wide.contains("SeqScan"), "a range covering ~everything should not use the index:\n" + wide);
    }

    @Test
    void secondaryIndexIsChosenOnceCreatedAndGivesSameAnswers() {
        List<List<Object>> before = q("SELECT id FROM a WHERE grp = 7 ORDER BY id");
        assertTrue(plan("SELECT id FROM a WHERE grp = 7").contains("SeqScan"));
        s.execute("CREATE INDEX idx_a_grp ON a(grp)");
        String p = plan("SELECT id FROM a WHERE grp = 7");
        assertTrue(p.contains("IndexScan a USING idx_a_grp"), p);
        assertEquals(before, q("SELECT id FROM a WHERE grp = 7 ORDER BY id"));
        assertEquals(N / 30, before.size());
        s.execute("DROP INDEX idx_a_grp");
        assertTrue(plan("SELECT id FROM a WHERE grp = 7").contains("SeqScan"));
    }

    @Test
    void indexedAndNonIndexedQueriesAlwaysAgree() {
        String[][] pairs = {
                {"id = 77", "id = 77"}, {"id > 2990", "id > 2990"}, {"id <= 3", "id <= 3"}, {"id BETWEEN 10 AND 20", "id BETWEEN 10 AND 20"},
                {"id >= 10 AND id < 10", "id >= 10 AND id < 10"}, {"id = 5 AND grp = 5", "id = 5 AND grp = 5"},
                {"id = 5 OR id = 6", "id = 5 OR id = 6"}, {"id > 100 AND id > 200 AND id < 210", "id > 100 AND id > 200 AND id < 210"},
                {"id = 1.5", "id = 1.5"}, {"id < 2.5", "id < 2.5"}, {"id >= -5 AND id <= 2", "id >= -5 AND id <= 2"}
        };
        for (String[] p : pairs) {
            assertEquals(q("SELECT id FROM plain WHERE " + p[1] + " ORDER BY id"), q("SELECT id FROM a WHERE " + p[0] + " ORDER BY id"), p[0]);
        }
    }

    @Test
    void pushdownKeepsResidualPredicates() {
        String p = plan("SELECT * FROM a WHERE id = 10 AND label = 'L10'");
        assertTrue(p.contains("IndexScan"), p);
        assertTrue(p.contains("Filter") && p.contains("label"), p);
        assertEquals(1, q("SELECT * FROM a WHERE id = 10 AND label = 'L10'").size());
        assertEquals(0, q("SELECT * FROM a WHERE id = 10 AND label = 'nope'").size());
    }

    @Test
    void joinPicksIndexNestedLoopForSelectiveOuterSide() {
        String p = plan("SELECT * FROM a JOIN b ON b.a_id = a.id WHERE a.id = 5");
        assertTrue(p.contains("IndexScan a"), p);
        // b has no index on a_id yet: hash join
        assertTrue(p.contains("HashJoin"), p);
        s.execute("CREATE INDEX idx_b_a ON b(a_id)");
        String p2 = plan("SELECT * FROM a JOIN b ON b.a_id = a.id WHERE a.id BETWEEN 5 AND 9");
        assertTrue(p2.contains("IndexNestedLoopJoin b"), p2);
    }

    @Test
    void joinStrategiesReturnIdenticalResults() {
        String query = "SELECT a.id, b.id FROM a JOIN b ON b.a_id = a.id WHERE a.id BETWEEN 100 AND 140 ORDER BY a.id, b.id";
        List<List<Object>> hash = q(query);
        assertTrue(plan(query).contains("HashJoin"));
        s.execute("CREATE INDEX idx_b_a ON b(a_id)");
        assertTrue(plan(query).contains("IndexNestedLoopJoin"));
        assertEquals(hash, q(query));
        assertFalse(hash.isEmpty());
        // LEFT JOIN through each strategy
        String left = "SELECT a.id, b.id FROM a LEFT JOIN b ON b.a_id = a.id WHERE a.id BETWEEN 0 AND 40 ORDER BY a.id, b.id";
        List<List<Object>> viaIndex = q(left);
        s.execute("DROP INDEX idx_b_a");
        assertEquals(viaIndex, q(left));
    }

    @Test
    void explainAnalyzeReportsActualRowCounts() {
        String p = plan("SELECT * FROM a WHERE id BETWEEN 1 AND 3");
        assertFalse(p.contains("actual"));
        String analyzed = s.execute("EXPLAIN ANALYZE SELECT * FROM a WHERE id BETWEEN 1 AND 3").rows().stream()
                .map(r -> (String) r[0]).reduce("", (x, y) -> x + y + "\n");
        assertTrue(analyzed.contains("actual rows=3"), analyzed);
        assertTrue(analyzed.contains("Execution time"), analyzed);
        assertTrue(analyzed.contains("buffer pool"), analyzed);
    }

    @Test
    void estimatesTrackDataChanges() {
        String before = plan("SELECT * FROM plain");
        assertTrue(before.contains("est rows=" + N), before);
        s.execute("DELETE FROM plain WHERE id >= 1000");
        String after = plan("SELECT * FROM plain");
        assertTrue(after.contains("est rows=1000"), after);
    }

    @Test
    void indexesStayConsistentThroughUpdatesAndDeletes() {
        s.execute("CREATE INDEX idx_a_grp ON a(grp)");
        s.execute("UPDATE a SET grp = 99 WHERE id < 50");
        assertEquals(50L, one("SELECT COUNT(*) FROM a WHERE grp = 99"));
        assertTrue(plan("SELECT * FROM a WHERE grp = 99").contains("IndexScan"));
        s.execute("DELETE FROM a WHERE grp = 99 AND id < 25");
        assertEquals(25L, one("SELECT COUNT(*) FROM a WHERE grp = 99"));
        assertEquals(0L, one("SELECT COUNT(*) FROM a WHERE id = 3"));
        assertEquals(N - 25L, one("SELECT COUNT(*) FROM a"));
        // primary key can be reused after delete
        s.execute("INSERT INTO a VALUES (3, 0, 'again')");
        assertEquals("again", one("SELECT label FROM a WHERE id = 3"));
    }
}

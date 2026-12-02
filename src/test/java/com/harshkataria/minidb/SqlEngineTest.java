package com.harshkataria.minidb;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SqlEngineTest extends DbTest {

    @BeforeEach
    void schema() {
        s.executeScript("CREATE TABLE emp (id INT PRIMARY KEY, name VARCHAR(30) NOT NULL, dept VARCHAR(20), salary DOUBLE, boss INT);"
                + "INSERT INTO emp VALUES (1, 'Ada', 'eng', 120.0, NULL), (2, 'Bob', 'eng', 100.0, 1), (3, 'Cy', 'ops', 80.0, 1),"
                + "(4, 'Di', 'ops', 90.0, 3), (5, 'Ed', NULL, 70.0, 3), (6, 'Flo', 'eng', NULL, 2);"
                + "CREATE TABLE dept (code VARCHAR(20) PRIMARY KEY, title VARCHAR(40));"
                + "INSERT INTO dept VALUES ('eng', 'Engineering'), ('ops', 'Operations'), ('hr', 'People');");
    }

    @Test
    void selectStarAndProjection() {
        assertEquals(6, q("SELECT * FROM emp").size());
        assertEquals(List.of("id", "name"), s.execute("SELECT id, name FROM emp").columns());
        assertEquals(row("Ada", 240.0), q("SELECT name, salary * 2 AS double_pay FROM emp WHERE id = 1").get(0));
        assertEquals(List.of("name", "double_pay"), s.execute("SELECT name, salary * 2 AS double_pay FROM emp").columns());
    }

    @Test
    void selectWithoutFrom() {
        assertEquals(row(3, "ab"), q("SELECT 1 + 2, 'a' || 'b'").get(0));
    }

    @Test
    void whereOperatorsAndNullSemantics() {
        assertEquals(List.of(row("Ada"), row("Bob")), q("SELECT name FROM emp WHERE dept = 'eng' AND salary >= 100 ORDER BY id"));
        assertEquals(5, q("SELECT * FROM emp WHERE dept = 'eng' OR salary < 85").size());
        assertEquals(List.of(row("Ed")), q("SELECT name FROM emp WHERE dept IS NULL"));
        assertEquals(5, q("SELECT name FROM emp WHERE dept IS NOT NULL").size());
        // NULL comparisons are unknown, so they never match
        assertEquals(0, q("SELECT * FROM emp WHERE salary = NULL").size());
        assertEquals(4, q("SELECT * FROM emp WHERE salary <> 100").size(), "Flo's NULL salary is neither equal nor unequal");
        assertEquals(List.of(row("Bob"), row("Cy")), q("SELECT name FROM emp WHERE id IN (2, 3, 99) ORDER BY id"));
        assertEquals(4, q("SELECT name FROM emp WHERE id NOT IN (2, 3)").size());
        assertEquals(List.of(row("Cy"), row("Di")), q("SELECT name FROM emp WHERE salary BETWEEN 75 AND 95 ORDER BY id"));
        assertEquals(List.of(row("Ada")), q("SELECT name FROM emp WHERE name LIKE 'A%'"));
        assertEquals(List.of(row("Bob"), row("Cy"), row("Di"), row("Ed"), row("Flo")), q("SELECT name FROM emp WHERE name NOT LIKE 'A_a' ORDER BY id"));
        assertEquals(List.of(row("Ed")), q("SELECT name FROM emp WHERE NOT (id <> 5)"));
        // three-valued logic: FALSE AND NULL = FALSE, TRUE OR NULL = TRUE
        assertEquals(6, q("SELECT * FROM emp WHERE id > 0 OR salary = NULL").size());
        assertEquals(0, q("SELECT * FROM emp WHERE id < 0 AND salary = NULL").size());
    }

    @Test
    void arithmeticAndFunctions() {
        assertEquals(row(7, 1, 2.5, 3, -4), q("SELECT 1 + 2 * 3, 7 % 3, 5 / 2.0, 7 / 2, -(2 + 2)").get(0));
        assertEquals(row("ADA", "bob", 3, 4.0, "x-y"), q("SELECT UPPER(name), LOWER('BOB'), LENGTH('abc'), ABS(-4.0), CONCAT('x', '-', 'y') FROM emp WHERE id = 1").get(0));
        assertEquals(row("fallback"), q("SELECT COALESCE(dept, 'fallback') FROM emp WHERE id = 5").get(0));
        assertEquals(row(3.14), q("SELECT ROUND(3.14159, 2)").get(0));
        assertEquals(row("da"), q("SELECT SUBSTR('Ada', 2)").get(0));
        assertTrue(fails("SELECT 1 / 0").getMessage().contains("Division by zero"));
        assertTrue(fails("SELECT 2147483647 * 4000000000 * 4000000000").getMessage().contains("overflow"));
        assertTrue(fails("SELECT NOPE(1)").getMessage().contains("Unknown function"));
    }

    @Test
    void orderByLimitOffsetDistinct() {
        assertEquals(List.of(row(6), row(5), row(4)), q("SELECT id FROM emp ORDER BY id DESC LIMIT 3"));
        assertEquals(List.of(row(3), row(4)), q("SELECT id FROM emp ORDER BY id LIMIT 2 OFFSET 2"));
        // NULLs sort first ascending and last descending
        assertNull(q("SELECT salary FROM emp ORDER BY salary").get(0).get(0));
        assertNull(q("SELECT salary FROM emp ORDER BY salary DESC").get(5).get(0));
        assertEquals(List.of(row("ops"), row("eng"), row((Object) null)), q("SELECT DISTINCT dept FROM emp ORDER BY dept DESC"));
        assertEquals(3, q("SELECT DISTINCT dept FROM emp").size());
        assertEquals(List.of(row("Ada"), row("Bob"), row("Cy"), row("Di"), row("Ed"), row("Flo")), q("SELECT name FROM emp ORDER BY 1"));
        assertEquals(List.of(row("Ada"), row("Bob")), q("SELECT name AS n FROM emp ORDER BY n LIMIT 2"));
        assertEquals(List.of(row("eng", "Ada"), row("eng", "Bob"), row("eng", "Flo")), q("SELECT dept, name FROM emp WHERE dept = 'eng' ORDER BY dept, name"));
    }

    @Test
    void aggregates() {
        assertEquals(row(6L, 5L, 460.0, 92.0, 70.0, 120.0), q("SELECT COUNT(*), COUNT(salary), SUM(salary), AVG(salary), MIN(salary), MAX(salary) FROM emp").get(0));
        assertEquals(row(2L), q("SELECT COUNT(DISTINCT dept) FROM emp").get(0));
        assertEquals(row(0L, null), q("SELECT COUNT(*), SUM(salary) FROM emp WHERE id > 100").get(0));
        assertEquals(row(15L), q("SELECT SUM(id) + 0 FROM emp WHERE id < 6").get(0));
        assertEquals(row("Ada", "Flo"), q("SELECT MIN(name), MAX(name) FROM emp").get(0));
    }

    @Test
    void groupByHavingAndOrdering() {
        assertEquals(List.of(row("eng", 3L, 110.0), row("ops", 2L, 85.0)),
                q("SELECT dept, COUNT(*), AVG(salary) FROM emp WHERE dept IS NOT NULL GROUP BY dept ORDER BY dept"));
        assertEquals(List.of(row("eng", 3L)), q("SELECT dept, COUNT(*) AS n FROM emp GROUP BY dept HAVING COUNT(*) > 2"));
        assertEquals(List.of(row("eng"), row("ops")), q("SELECT dept FROM emp GROUP BY dept HAVING SUM(salary) > 100 ORDER BY SUM(salary) DESC"));
        assertEquals(List.of(row(1L, 3L), row(0L, 3L)).size(), q("SELECT id / 4 AS bucket, COUNT(*) FROM emp GROUP BY bucket").size());
        assertEquals(row(3L), q("SELECT COUNT(*) FROM emp GROUP BY dept ORDER BY COUNT(*) DESC").get(0));
        assertTrue(fails("SELECT name, COUNT(*) FROM emp").getMessage().contains("GROUP BY"));
        assertTrue(fails("SELECT dept FROM emp WHERE COUNT(*) > 1").getMessage().contains("not allowed"));
    }

    @Test
    void joins() {
        assertEquals(List.of(row("Ada", "Engineering"), row("Bob", "Engineering"), row("Cy", "Operations")),
                q("SELECT e.name, d.title FROM emp e JOIN dept d ON e.dept = d.code WHERE e.id <= 3 ORDER BY e.id"));
        // LEFT JOIN keeps unmatched left rows (Ed has no dept) padded with NULLs
        assertEquals(List.of(row("Ed", null)), q("SELECT e.name, d.title FROM emp e LEFT JOIN dept d ON e.dept = d.code WHERE e.id = 5"));
        // hr has no employees: appears only from the right side of a RIGHT-style query via LEFT JOIN reversed
        assertEquals(List.of(row("People", 0L)), q("SELECT d.title, COUNT(e.id) FROM dept d LEFT JOIN emp e ON e.dept = d.code GROUP BY d.title HAVING COUNT(e.id) = 0"));
        // self join through the boss column
        assertEquals(List.of(row("Bob", "Ada"), row("Cy", "Ada"), row("Di", "Cy"), row("Ed", "Cy"), row("Flo", "Bob")),
                q("SELECT e.name, b.name FROM emp e JOIN emp b ON e.boss = b.id ORDER BY e.id"));
        // comma join with the condition in WHERE
        assertEquals(5, q("SELECT e.name FROM emp e, dept d WHERE e.dept = d.code").size());
        // non-equi join falls back to nested loops
        assertEquals(3, q("SELECT a.id FROM emp a JOIN emp b ON a.id < b.id WHERE b.id = 4").size());
        // cross join
        assertEquals(18, q("SELECT * FROM emp CROSS JOIN dept").size());
        // join + aggregation
        assertEquals(List.of(row("Engineering", 3L), row("Operations", 2L)),
                q("SELECT d.title, COUNT(*) FROM emp e JOIN dept d ON e.dept = d.code GROUP BY d.title ORDER BY d.title"));
        assertTrue(fails("SELECT id FROM emp e JOIN emp b ON e.boss = b.id").getMessage().contains("Ambiguous"));
        assertTrue(fails("SELECT * FROM emp JOIN emp ON emp.id = emp.id").getMessage().contains("more than once"));
    }

    @Test
    void updateAndDelete() {
        assertEquals(2, s.execute("UPDATE emp SET salary = salary + 10 WHERE dept = 'ops'").affected());
        assertEquals(List.of(row(90.0), row(100.0)), q("SELECT salary FROM emp WHERE dept = 'ops' ORDER BY id"));
        assertEquals(1, s.execute("UPDATE emp SET id = 60 WHERE id = 6").affected());
        assertEquals(List.of(row("Flo")), q("SELECT name FROM emp WHERE id = 60"));
        assertEquals(0, q("SELECT * FROM emp WHERE id = 6").size());
        assertEquals(6, s.execute("UPDATE emp SET dept = 'x'").affected());
        assertEquals(2, s.execute("DELETE FROM emp WHERE id < 3").affected());
        assertEquals(4L, one("SELECT COUNT(*) FROM emp"));
        assertEquals(4, s.execute("DELETE FROM emp").affected());
        assertEquals(0L, one("SELECT COUNT(*) FROM emp"));
    }

    @Test
    void insertWithColumnListAndDefaults() {
        s.execute("INSERT INTO emp (id, name) VALUES (10, 'Zed')");
        assertEquals(row(10, "Zed", null, null, null), q("SELECT * FROM emp WHERE id = 10").get(0));
        assertTrue(fails("INSERT INTO emp (id) VALUES (11)").getMessage().contains("cannot be NULL"));
        assertTrue(fails("INSERT INTO emp (id, name, id) VALUES (1, 'a', 2)").getMessage().contains("twice"));
        assertTrue(fails("INSERT INTO emp VALUES (1, 'a')").getMessage().contains("values"));
        assertTrue(fails("INSERT INTO emp (nope) VALUES (1)").getMessage().contains("Unknown column"));
    }

    @Test
    void constraintsAndTypeChecking() {
        assertTrue(fails("INSERT INTO emp VALUES (1, 'dup', 'x', 1.0, NULL)").getMessage().contains("unique constraint"));
        assertTrue(fails("INSERT INTO emp VALUES (20, NULL, 'x', 1.0, NULL)").getMessage().contains("cannot be NULL"));
        assertTrue(fails("INSERT INTO emp VALUES (21, '" + "n".repeat(31) + "', 'x', 1.0, NULL)").getMessage().contains("too long"));
        assertTrue(fails("INSERT INTO emp VALUES ('abc', 'n', 'x', 1.0, NULL)").getMessage().contains("Cannot store"));
        assertTrue(fails("INSERT INTO emp VALUES (3000000000, 'n', 'x', 1.0, NULL)").getMessage().contains("Cannot store"));
        assertTrue(fails("UPDATE emp SET id = 1 WHERE id = 2").getMessage().contains("unique constraint"));
        assertEquals(6L, one("SELECT COUNT(*) FROM emp"), "failed statements must leave no trace");
        assertEquals(row(2, "Bob"), q("SELECT id, name FROM emp WHERE id = 2").get(0));
        // numeric coercions that are lossless are fine
        s.execute("INSERT INTO emp VALUES (30, 'ok', 'x', 5, NULL)");
        assertEquals(5.0, one("SELECT salary FROM emp WHERE id = 30"));
    }

    @Test
    void ddlStatements() {
        assertTrue(fails("CREATE TABLE emp (a INT)").getMessage().contains("already exists"));
        assertEquals("Table emp already exists, skipped", s.execute("CREATE TABLE IF NOT EXISTS emp (a INT)").message());
        assertTrue(fails("CREATE TABLE bad (a INT, a INT)").getMessage().contains("Duplicate column"));
        assertTrue(fails("CREATE TABLE \"Bad Name\" (a INT)").getMessage().contains("Invalid name"));
        s.execute("DROP TABLE dept");
        assertTrue(fails("SELECT * FROM dept").getMessage().contains("Unknown table"));
        assertTrue(fails("DROP TABLE dept").getMessage().contains("Unknown table"));
        s.execute("DROP TABLE IF EXISTS dept");
        s.execute("CREATE UNIQUE INDEX ux_emp_name ON emp(name)");
        assertTrue(fails("INSERT INTO emp VALUES (40, 'Ada', 'x', 1.0, NULL)").getMessage().contains("unique constraint"));
        assertTrue(fails("CREATE UNIQUE INDEX ux_emp_dept ON emp(dept)").getMessage().contains("duplicate value"),
                "building a unique index over duplicate data must fail");
        s.execute("DROP INDEX ux_emp_name");
        s.execute("INSERT INTO emp VALUES (40, 'Ada', 'x', 1.0, NULL)");
        assertTrue(fails("DROP INDEX pk_emp").getMessage().contains("constraint"));
        assertTrue(fails("CREATE INDEX pk_mine ON emp(name)").getMessage().contains("reserved"));
        assertTrue(fails("CREATE INDEX i2 ON emp(id)").getMessage().contains("already indexed"));
    }

    @Test
    void describeShowAndAnalyze() {
        assertEquals(List.of(row("emp", 6L, 5, "pk_emp(id)"), row("dept", 3L, 2, "pk_dept(code)")).size(), q("SHOW TABLES").size());
        List<List<Object>> d = q("DESCRIBE emp");
        assertEquals(row("id", "INT", "NO", "PRI"), d.get(0));
        assertEquals(row("name", "VARCHAR(30)", "NO", ""), d.get(1));
        assertEquals("ANALYZE emp", s.execute("ANALYZE emp").message());
        assertTrue(fails("DESCRIBE nope").getMessage().contains("Unknown table"));
    }

    @Test
    void errorMessagesForBadReferences() {
        assertTrue(fails("SELECT nope FROM emp").getMessage().contains("Unknown column"));
        assertTrue(fails("SELECT x.id FROM emp").getMessage().contains("Unknown table or alias"));
        assertTrue(fails("SELECT * FROM nope").getMessage().contains("Unknown table"));
        assertTrue(fails("SELECT name + 1 FROM emp").getMessage().contains("numeric"));
        assertTrue(fails("SELECT * FROM emp WHERE name > 5").getMessage().contains("Cannot compare"));
        assertTrue(fails("SELECT").getMessage().contains("Syntax error"));
    }

    @Test
    void unicodeAndQuotesRoundTrip() {
        s.execute("INSERT INTO emp VALUES (50, 'Zoë ☃ O''Brien', 'x', 1.0, NULL)");
        assertEquals("Zoë ☃ O'Brien", one("SELECT name FROM emp WHERE id = 50"));
        assertEquals(List.of(row(50)), q("SELECT id FROM emp WHERE name LIKE 'Zo%Brien'"));
    }

    @Test
    void booleanColumns() {
        s.executeScript("CREATE TABLE flags (id INT PRIMARY KEY, on_off BOOLEAN);INSERT INTO flags VALUES (1, TRUE), (2, FALSE), (3, NULL)");
        assertEquals(List.of(row(1)), q("SELECT id FROM flags WHERE on_off"));
        assertEquals(List.of(row(2)), q("SELECT id FROM flags WHERE NOT on_off"));
        assertEquals(List.of(row(1)), q("SELECT id FROM flags WHERE on_off = TRUE"));
    }
}

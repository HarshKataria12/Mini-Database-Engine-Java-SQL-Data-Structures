package com.harshkataria.minidb;

import com.harshkataria.minidb.sql.Ast;
import com.harshkataria.minidb.sql.Ast.*;
import com.harshkataria.minidb.sql.Lexer;
import com.harshkataria.minidb.sql.Parser;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ParserTest {

    @Test
    void lexerHandlesStringsCommentsAndOperators() {
        List<Lexer.Token> t = Lexer.tokenize("SELECT 'it''s' -- comment\n, 1.5e2 /* x */ <> 3 >= \"My Col\"");
        assertEquals("it's", t.get(1).text());
        assertEquals(Lexer.Type.STRING, t.get(1).type());
        assertEquals("1.5e2", t.get(3).text());
        assertEquals("<>", t.get(4).text());
        assertEquals(">=", t.get(6).text());
        assertEquals(Lexer.Type.QIDENT, t.get(7).type());
    }

    @Test
    void lexerReportsBadInput() {
        assertTrue(assertThrows(SqlException.class, () -> Lexer.tokenize("SELECT 'oops")).getMessage().contains("Unterminated"));
        assertTrue(assertThrows(SqlException.class, () -> Lexer.tokenize("SELECT #")).getMessage().contains("Unexpected character"));
    }

    @Test
    void precedenceOfBooleanAndArithmeticOperators() {
        Expr e = Parser.parseExpression("a OR b AND NOT c = 1 + 2 * 3");
        assertEquals("(a OR (b AND (NOT (c = (1 + (2 * 3))))))", e.sql());
    }

    @Test
    void negativeLiteralsAreFolded() {
        assertEquals(new Literal(-5), Parser.parseExpression("-5"));
        assertEquals(new Literal(-2.5), Parser.parseExpression("-2.5"));
        assertEquals("(1 - -2)", Parser.parseExpression("1 - -2").sql());
    }

    @Test
    void parsesPredicates() {
        assertEquals("(x BETWEEN 1 AND 5)", Parser.parseExpression("x BETWEEN 1 AND 5").sql());
        assertEquals("(x NOT IN (1, 2, 3))", Parser.parseExpression("x NOT IN (1,2,3)").sql());
        assertEquals("(n NOT LIKE 'a%')", Parser.parseExpression("n NOT LIKE 'a%'").sql());
        assertEquals("(z IS NOT NULL)", Parser.parseExpression("z IS NOT NULL").sql());
        assertEquals("(a <> 1)", Parser.parseExpression("a != 1").sql());
        assertEquals("COUNT(DISTINCT x)", Parser.parseExpression("count(distinct x)").sql());
    }

    @Test
    void parsesCreateTable() {
        CreateTable ct = (CreateTable) Parser.parse(
                "CREATE TABLE IF NOT EXISTS Users (id INT PRIMARY KEY, name VARCHAR(40) NOT NULL, email TEXT UNIQUE, score DOUBLE, ok BOOLEAN)");
        assertEquals("users", ct.name());
        assertTrue(ct.ifNotExists());
        assertEquals(5, ct.columns().size());
        assertTrue(ct.columns().get(0).primaryKey() && ct.columns().get(0).notNull());
        assertEquals(40, ct.columns().get(1).length());
        assertEquals(List.of("email"), ct.uniqueColumns());
    }

    @Test
    void tableLevelPrimaryKeyMarksColumn() {
        CreateTable ct = (CreateTable) Parser.parse("CREATE TABLE t (a INT, b INT, PRIMARY KEY (b))");
        assertFalse(ct.columns().get(0).primaryKey());
        assertTrue(ct.columns().get(1).primaryKey());
        assertThrows(SqlException.class, () -> Parser.parse("CREATE TABLE t (a INT PRIMARY KEY, b INT PRIMARY KEY)"));
    }

    @Test
    void parsesFullSelect() {
        Select s = (Select) Parser.parse(
                "SELECT DISTINCT c.name AS n, COUNT(*) FROM customers c LEFT JOIN orders o ON o.cid = c.id, items i "
                        + "WHERE c.age > 30 GROUP BY c.name HAVING COUNT(*) > 1 ORDER BY n DESC, 2 LIMIT 10 OFFSET 5;");
        assertTrue(s.distinct());
        assertEquals("n", s.items().get(0).alias());
        assertEquals("c", s.from().alias());
        assertEquals(2, s.joins().size());
        assertEquals("LEFT", s.joins().get(0).type());
        assertEquals("CROSS", s.joins().get(1).type());
        assertEquals(1, s.groupBy().size());
        assertNotNull(s.having());
        assertTrue(s.orderBy().get(0).desc());
        assertEquals(10L, s.limit());
        assertEquals(5L, s.offset());
    }

    @Test
    void parsesDmlAndTransactionStatements() {
        Insert ins = (Insert) Parser.parse("INSERT INTO t (a, b) VALUES (1, 'x'), (2, NULL)");
        assertEquals(2, ins.rows().size());
        assertEquals(List.of("a", "b"), ins.columns());
        Update up = (Update) Parser.parse("UPDATE t SET a = a + 1, b = 'y' WHERE id = 3");
        assertEquals(2, up.sets().size());
        assertInstanceOf(Delete.class, Parser.parse("DELETE FROM t WHERE a < 5"));
        assertInstanceOf(Ast.Begin.class, Parser.parse("BEGIN"));
        assertInstanceOf(Ast.Begin.class, Parser.parse("START TRANSACTION"));
        assertInstanceOf(Ast.Commit.class, Parser.parse("COMMIT;"));
        assertInstanceOf(Ast.Rollback.class, Parser.parse("rollback"));
        Explain ex = (Explain) Parser.parse("EXPLAIN ANALYZE SELECT 1");
        assertTrue(ex.analyze());
    }

    @Test
    void parseScriptSplitsStatements() {
        List<Statement> st = Parser.parseScript("CREATE TABLE a (x INT); ; INSERT INTO a VALUES (1);\nSELECT * FROM a");
        assertEquals(3, st.size());
    }

    @Test
    void syntaxErrorsMentionPositionAndExpectation() {
        SqlException e = assertThrows(SqlException.class, () -> Parser.parse("SELECT FROM"));
        assertTrue(e.getMessage().contains("Syntax error"), e.getMessage());
        e = assertThrows(SqlException.class, () -> Parser.parse("SELECT * FROM t WHERE"));
        assertTrue(e.getMessage().contains("position"), e.getMessage());
        assertThrows(SqlException.class, () -> Parser.parse("SELECT 1 garbage garbage"));
        assertThrows(SqlException.class, () -> Parser.parse("DROP DATABASE x"));
        assertThrows(SqlException.class, () -> Parser.parse("CREATE TABLE t (a FOO)"));
    }
}

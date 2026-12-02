package com.harshkataria.minidb.sql;

import com.harshkataria.minidb.SqlException;
import com.harshkataria.minidb.sql.Ast.*;
import com.harshkataria.minidb.sql.Lexer.Token;
import com.harshkataria.minidb.sql.Lexer.Type;
import com.harshkataria.minidb.types.Column;
import com.harshkataria.minidb.types.DataType;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Recursive-descent parser producing {@link Ast} nodes. Identifiers are case-insensitive (lower-cased). */
public final class Parser {

    private static final Set<String> RESERVED = Set.of(
            "SELECT", "FROM", "WHERE", "GROUP", "HAVING", "ORDER", "LIMIT", "OFFSET", "JOIN", "INNER", "LEFT", "RIGHT",
            "OUTER", "CROSS", "ON", "AND", "OR", "NOT", "AS", "SET", "VALUES", "UNION", "BY", "IS", "IN", "LIKE",
            "BETWEEN", "NULL", "DISTINCT", "ASC", "DESC");

    private final List<Token> toks;
    private int pos;

    private Parser(String sql) {
        this.toks = Lexer.tokenize(sql);
    }

    /** Parses exactly one statement (an optional trailing semicolon is allowed). */
    public static Statement parse(String sql) {
        Parser p = new Parser(sql);
        Statement s = p.statement();
        p.acceptSymbol(";");
        if (p.peek().type() != Type.EOF) throw p.error("end of statement");
        return s;
    }

    /** Parses a script of semicolon-separated statements. */
    public static List<Statement> parseScript(String sql) {
        Parser p = new Parser(sql);
        List<Statement> out = new ArrayList<>();
        while (p.peek().type() != Type.EOF) {
            if (p.acceptSymbol(";")) continue;
            out.add(p.statement());
            if (p.peek().type() != Type.EOF && !p.acceptSymbol(";")) throw p.error("';'");
        }
        return out;
    }

    // ------------------------------------------------------------------ token helpers

    private Token peek() { return toks.get(pos); }
    private Token peek(int k) { return toks.get(Math.min(pos + k, toks.size() - 1)); }
    private Token next() { return toks.get(pos++); }

    private SqlException error(String expected) {
        Token t = peek();
        return new SqlException("Syntax error at position " + t.pos() + ": expected " + expected + " but found " + t);
    }

    private boolean acceptKw(String kw) {
        if (peek().isKeyword(kw)) { pos++; return true; }
        return false;
    }

    private void expectKw(String kw) {
        if (!acceptKw(kw)) throw error(kw);
    }

    private boolean acceptSymbol(String s) {
        if (peek().isSymbol(s)) { pos++; return true; }
        return false;
    }

    private void expectSymbol(String s) {
        if (!acceptSymbol(s)) throw error("'" + s + "'");
    }

    private String identifier() {
        Token t = peek();
        if (t.type() == Type.QIDENT) { pos++; return t.text().toLowerCase(); }
        if (t.type() == Type.IDENT && !RESERVED.contains(t.text().toUpperCase())) { pos++; return t.text().toLowerCase(); }
        throw error("identifier");
    }

    // ------------------------------------------------------------------ statements

    private Statement statement() {
        Token t = peek();
        if (t.type() != Type.IDENT) throw error("a statement");
        switch (t.text().toUpperCase()) {
            case "SELECT": return select();
            case "INSERT": return insert();
            case "UPDATE": return update();
            case "DELETE": return delete();
            case "CREATE": return create();
            case "DROP": return drop();
            case "BEGIN": pos++; acceptKw("TRANSACTION"); return new Begin();
            case "START": pos++; expectKw("TRANSACTION"); return new Begin();
            case "COMMIT": pos++; return new Commit();
            case "ROLLBACK": pos++; return new Rollback();
            case "EXPLAIN": {
                pos++;
                boolean analyze = acceptKw("ANALYZE");
                if (!peek().isKeyword("SELECT")) throw error("SELECT");
                return new Explain(select(), analyze);
            }
            case "SHOW": pos++; expectKw("TABLES"); return new ShowTables();
            case "DESCRIBE":
            case "DESC": pos++; return new Describe(identifier());
            case "ANALYZE": pos++; return new Analyze(peek().type() == Type.EOF || peek().isSymbol(";") ? null : identifier());
            case "CHECKPOINT": pos++; return new Checkpoint();
            default: throw error("a statement");
        }
    }

    private Statement create() {
        expectKw("CREATE");
        boolean unique = acceptKw("UNIQUE");
        if (acceptKw("INDEX")) {
            String name = identifier();
            expectKw("ON");
            String table = identifier();
            expectSymbol("(");
            String col = identifier();
            expectSymbol(")");
            return new CreateIndex(name, table, col, unique);
        }
        if (unique) throw error("INDEX");
        expectKw("TABLE");
        boolean ine = false;
        if (acceptKw("IF")) { expectKw("NOT"); expectKw("EXISTS"); ine = true; }
        String name = identifier();
        expectSymbol("(");
        List<Column> cols = new ArrayList<>();
        List<String> uniques = new ArrayList<>();
        String tablePk = null;
        do {
            if (peek().isKeyword("PRIMARY")) {
                pos++; expectKw("KEY"); expectSymbol("(");
                tablePk = identifier();
                expectSymbol(")");
            } else if (peek().isKeyword("UNIQUE")) {
                pos++; expectSymbol("(");
                uniques.add(identifier());
                expectSymbol(")");
            } else {
                cols.add(columnDef(uniques));
            }
        } while (acceptSymbol(","));
        expectSymbol(")");
        if (cols.isEmpty()) throw new SqlException("A table needs at least one column");
        if (tablePk != null) {
            boolean found = false;
            for (int i = 0; i < cols.size(); i++) {
                Column c = cols.get(i);
                if (c.name().equals(tablePk)) {
                    cols.set(i, new Column(c.name(), c.type(), c.length(), true, true));
                    found = true;
                }
            }
            if (!found) throw new SqlException("PRIMARY KEY column not found: " + tablePk);
        }
        long pks = cols.stream().filter(Column::primaryKey).count();
        if (pks > 1) throw new SqlException("Composite primary keys are not supported");
        return new CreateTable(name, cols, uniques, ine);
    }

    private Column columnDef(List<String> uniques) {
        String name = identifier();
        Token t = next();
        if (t.type() != Type.IDENT) throw error("a data type");
        DataType type = DataType.fromKeyword(t.text());
        int length = 0;
        if (type == DataType.VARCHAR) length = t.text().equalsIgnoreCase("TEXT") ? 2000 : Column.DEFAULT_VARCHAR_LENGTH;
        if (acceptSymbol("(")) {
            Token n = next();
            if (n.type() != Type.NUMBER) throw error("a length");
            if (type == DataType.VARCHAR) length = Integer.parseInt(n.text());
            if (acceptSymbol(",")) next();
            expectSymbol(")");
        }
        if (type == DataType.VARCHAR && (length < 1 || length > 2000)) throw new SqlException("VARCHAR length must be 1..2000");
        boolean notNull = false, pk = false;
        while (true) {
            if (acceptKw("PRIMARY")) { expectKw("KEY"); pk = true; notNull = true; }
            else if (acceptKw("NOT")) { expectKw("NULL"); notNull = true; }
            else if (acceptKw("NULL")) { /* default */ }
            else if (acceptKw("UNIQUE")) { uniques.add(name); }
            else break;
        }
        return new Column(name, type, length, notNull, pk);
    }

    private Statement drop() {
        expectKw("DROP");
        if (acceptKw("TABLE")) {
            boolean ie = false;
            if (acceptKw("IF")) { expectKw("EXISTS"); ie = true; }
            return new DropTable(identifier(), ie);
        }
        expectKw("INDEX");
        return new DropIndex(identifier());
    }

    private Statement insert() {
        expectKw("INSERT");
        expectKw("INTO");
        String table = identifier();
        List<String> cols = null;
        if (acceptSymbol("(")) {
            cols = new ArrayList<>();
            do { cols.add(identifier()); } while (acceptSymbol(","));
            expectSymbol(")");
        }
        expectKw("VALUES");
        List<List<Expr>> rows = new ArrayList<>();
        do {
            expectSymbol("(");
            List<Expr> row = new ArrayList<>();
            do { row.add(expr()); } while (acceptSymbol(","));
            expectSymbol(")");
            rows.add(row);
        } while (acceptSymbol(","));
        return new Insert(table, cols, rows);
    }

    private Statement update() {
        expectKw("UPDATE");
        String table = identifier();
        expectKw("SET");
        List<Assignment> sets = new ArrayList<>();
        do {
            String col = identifier();
            expectSymbol("=");
            sets.add(new Assignment(col, expr()));
        } while (acceptSymbol(","));
        Expr where = acceptKw("WHERE") ? expr() : null;
        return new Update(table, sets, where);
    }

    private Statement delete() {
        expectKw("DELETE");
        expectKw("FROM");
        String table = identifier();
        Expr where = acceptKw("WHERE") ? expr() : null;
        return new Delete(table, where);
    }

    private Select select() {
        expectKw("SELECT");
        boolean distinct = acceptKw("DISTINCT");
        List<SelectItem> items = new ArrayList<>();
        do { items.add(selectItem()); } while (acceptSymbol(","));

        TableRef from = null;
        List<Join> joins = new ArrayList<>();
        if (acceptKw("FROM")) {
            from = tableRef();
            while (true) {
                if (acceptSymbol(",")) {
                    joins.add(new Join("CROSS", tableRef(), null));
                } else if (peek().isKeyword("JOIN") || peek().isKeyword("INNER") || peek().isKeyword("LEFT") || peek().isKeyword("CROSS")) {
                    String type = "INNER";
                    if (acceptKw("LEFT")) { acceptKw("OUTER"); type = "LEFT"; }
                    else if (acceptKw("CROSS")) type = "CROSS";
                    else acceptKw("INNER");
                    expectKw("JOIN");
                    TableRef ref = tableRef();
                    Expr on = null;
                    if (type.equals("CROSS")) {
                        if (acceptKw("ON")) on = expr();
                    } else {
                        expectKw("ON");
                        on = expr();
                    }
                    joins.add(new Join(type, ref, on));
                } else {
                    break;
                }
            }
        }
        Expr where = acceptKw("WHERE") ? expr() : null;
        List<Expr> groupBy = new ArrayList<>();
        if (acceptKw("GROUP")) {
            expectKw("BY");
            do { groupBy.add(expr()); } while (acceptSymbol(","));
        }
        Expr having = acceptKw("HAVING") ? expr() : null;
        List<OrderItem> orderBy = new ArrayList<>();
        if (acceptKw("ORDER")) {
            expectKw("BY");
            do {
                Expr e = expr();
                boolean desc = false;
                if (acceptKw("DESC")) desc = true; else acceptKw("ASC");
                orderBy.add(new OrderItem(e, desc));
            } while (acceptSymbol(","));
        }
        Long limit = null, offset = null;
        if (acceptKw("LIMIT")) {
            limit = longLiteral();
            if (acceptKw("OFFSET")) offset = longLiteral();
        }
        return new Select(distinct, items, from, joins, where, groupBy, having, orderBy, limit, offset);
    }

    private long longLiteral() {
        Token t = next();
        if (t.type() != Type.NUMBER || t.text().contains(".")) throw new SqlException("Expected an integer at position " + t.pos());
        return Long.parseLong(t.text());
    }

    private SelectItem selectItem() {
        if (acceptSymbol("*")) return new SelectItem(null, null, true, null);
        if ((peek().type() == Type.IDENT || peek().type() == Type.QIDENT) && peek(1).isSymbol(".") && peek(2).isSymbol("*")) {
            String t = identifier();
            pos += 2;
            return new SelectItem(null, null, true, t);
        }
        Expr e = expr();
        String alias = null;
        if (acceptKw("AS")) alias = identifier();
        else if (peek().type() == Type.QIDENT || (peek().type() == Type.IDENT && !RESERVED.contains(peek().text().toUpperCase()))) alias = identifier();
        return new SelectItem(e, alias, false, null);
    }

    private TableRef tableRef() {
        String table = identifier();
        String alias = null;
        if (acceptKw("AS")) alias = identifier();
        else if (peek().type() == Type.QIDENT || (peek().type() == Type.IDENT && !RESERVED.contains(peek().text().toUpperCase()))) alias = identifier();
        return new TableRef(table, alias);
    }

    // ------------------------------------------------------------------ expressions

    public static Expr parseExpression(String text) {
        Parser p = new Parser(text);
        Expr e = p.expr();
        if (p.peek().type() != Type.EOF) throw p.error("end of expression");
        return e;
    }

    private Expr expr() { return or(); }

    private Expr or() {
        Expr l = and();
        while (acceptKw("OR")) l = new Binary("OR", l, and());
        return l;
    }

    private Expr and() {
        Expr l = not();
        while (acceptKw("AND")) l = new Binary("AND", l, not());
        return l;
    }

    private Expr not() {
        if (acceptKw("NOT")) return new Unary("NOT", not());
        return comparison();
    }

    private Expr comparison() {
        Expr l = concat();
        while (true) {
            Token t = peek();
            if (t.type() == Type.SYMBOL && (t.text().equals("=") || t.text().equals("<>") || t.text().equals("!=")
                    || t.text().equals("<") || t.text().equals("<=") || t.text().equals(">") || t.text().equals(">="))) {
                pos++;
                String op = t.text().equals("!=") ? "<>" : t.text();
                l = new Binary(op, l, concat());
            } else if (acceptKw("IS")) {
                boolean neg = acceptKw("NOT");
                expectKw("NULL");
                l = new IsNull(l, neg);
            } else {
                boolean neg = false;
                int save = pos;
                if (peek().isKeyword("NOT") && (peek(1).isKeyword("LIKE") || peek(1).isKeyword("IN") || peek(1).isKeyword("BETWEEN"))) {
                    pos++;
                    neg = true;
                }
                if (acceptKw("LIKE")) {
                    l = new Like(l, concat(), neg);
                } else if (acceptKw("IN")) {
                    expectSymbol("(");
                    List<Expr> list = new ArrayList<>();
                    do { list.add(expr()); } while (acceptSymbol(","));
                    expectSymbol(")");
                    l = new InList(l, list, neg);
                } else if (acceptKw("BETWEEN")) {
                    Expr lo = concat();
                    expectKw("AND");
                    Expr hi = concat();
                    l = new Between(l, lo, hi, neg);
                } else {
                    pos = save;
                    return l;
                }
            }
        }
    }

    private Expr concat() {
        Expr l = additive();
        while (acceptSymbol("||")) l = new Binary("||", l, additive());
        return l;
    }

    private Expr additive() {
        Expr l = multiplicative();
        while (true) {
            if (acceptSymbol("+")) l = new Binary("+", l, multiplicative());
            else if (acceptSymbol("-")) l = new Binary("-", l, multiplicative());
            else return l;
        }
    }

    private Expr multiplicative() {
        Expr l = unary();
        while (true) {
            if (acceptSymbol("*")) l = new Binary("*", l, unary());
            else if (acceptSymbol("/")) l = new Binary("/", l, unary());
            else if (acceptSymbol("%")) l = new Binary("%", l, unary());
            else return l;
        }
    }

    private Expr unary() {
        if (acceptSymbol("-")) {
            Expr e = unary();
            if (e instanceof Literal lit && lit.value() instanceof Integer i) return new Literal(-i);
            if (e instanceof Literal lit && lit.value() instanceof Long l) return new Literal(-l);
            if (e instanceof Literal lit && lit.value() instanceof Double d) return new Literal(-d);
            return new Unary("-", e);
        }
        if (acceptSymbol("+")) return unary();
        return primary();
    }

    private Expr primary() {
        Token t = peek();
        switch (t.type()) {
            case NUMBER: {
                pos++;
                String s = t.text();
                if (s.contains(".") || s.contains("e") || s.contains("E")) return new Literal(Double.parseDouble(s));
                long v;
                try {
                    v = Long.parseLong(s);
                } catch (NumberFormatException ex) {
                    throw new SqlException("Number out of range: " + s);
                }
                return new Literal(v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE ? (Object) (int) v : (Object) v);
            }
            case STRING:
                pos++;
                return new Literal(t.text());
            case SYMBOL:
                if (t.text().equals("(")) {
                    pos++;
                    Expr e = expr();
                    expectSymbol(")");
                    return e;
                }
                throw error("an expression");
            case QIDENT:
                return columnRef();
            case IDENT: {
                String up = t.text().toUpperCase();
                if (up.equals("NULL")) { pos++; return new Literal(null); }
                if (up.equals("TRUE")) { pos++; return new Literal(true); }
                if (up.equals("FALSE")) { pos++; return new Literal(false); }
                if (peek(1).isSymbol("(")) return function();
                return columnRef();
            }
            default:
                throw error("an expression");
        }
    }

    private Expr columnRef() {
        String first = identifier();
        if (acceptSymbol(".")) return new ColumnRef(first, identifier());
        return new ColumnRef(null, first);
    }

    private Expr function() {
        String name = next().text().toUpperCase();
        expectSymbol("(");
        if (acceptSymbol("*")) {
            expectSymbol(")");
            return new Func(name, List.of(), true, false);
        }
        boolean distinct = acceptKw("DISTINCT");
        List<Expr> args = new ArrayList<>();
        if (!peek().isSymbol(")")) {
            do { args.add(expr()); } while (acceptSymbol(","));
        }
        expectSymbol(")");
        return new Func(name, args, false, distinct);
    }
}

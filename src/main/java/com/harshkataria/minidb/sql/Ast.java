package com.harshkataria.minidb.sql;

import com.harshkataria.minidb.types.Column;
import com.harshkataria.minidb.types.Values;

import java.util.List;
import java.util.stream.Collectors;

/** Abstract syntax tree for the supported SQL dialect. */
public final class Ast {
    private Ast() {}

    // ------------------------------------------------------------------ expressions

    public sealed interface Expr {
        /** Canonical SQL text; also used as the identity of an expression (e.g. matching aggregates). */
        String sql();
    }

    public record Literal(Object value) implements Expr {
        @Override
        public String sql() {
            if (value == null) return "NULL";
            if (value instanceof String s) return "'" + s.replace("'", "''") + "'";
            return Values.format(value);
        }
    }

    public record ColumnRef(String table, String name) implements Expr {
        @Override
        public String sql() {
            return table == null ? name : table + "." + name;
        }
    }

    public record Unary(String op, Expr e) implements Expr {
        @Override
        public String sql() {
            return op.equals("NOT") ? "(NOT " + e.sql() + ")" : "(-" + e.sql() + ")";
        }
    }

    public record Binary(String op, Expr l, Expr r) implements Expr {
        @Override
        public String sql() {
            return "(" + l.sql() + " " + op + " " + r.sql() + ")";
        }
    }

    public record IsNull(Expr e, boolean negated) implements Expr {
        @Override
        public String sql() {
            return "(" + e.sql() + " IS " + (negated ? "NOT " : "") + "NULL)";
        }
    }

    public record Like(Expr e, Expr pattern, boolean negated) implements Expr {
        @Override
        public String sql() {
            return "(" + e.sql() + (negated ? " NOT" : "") + " LIKE " + pattern.sql() + ")";
        }
    }

    public record InList(Expr e, List<Expr> list, boolean negated) implements Expr {
        @Override
        public String sql() {
            return "(" + e.sql() + (negated ? " NOT" : "") + " IN ("
                    + list.stream().map(Expr::sql).collect(Collectors.joining(", ")) + "))";
        }
    }

    public record Between(Expr e, Expr lo, Expr hi, boolean negated) implements Expr {
        @Override
        public String sql() {
            return "(" + e.sql() + (negated ? " NOT" : "") + " BETWEEN " + lo.sql() + " AND " + hi.sql() + ")";
        }
    }

    public record Func(String name, List<Expr> args, boolean star, boolean distinct) implements Expr {
        @Override
        public String sql() {
            if (star) return name + "(*)";
            return name + "(" + (distinct ? "DISTINCT " : "")
                    + args.stream().map(Expr::sql).collect(Collectors.joining(", ")) + ")";
        }
    }

    // ------------------------------------------------------------------ statements

    public sealed interface Statement {}

    public record CreateTable(String name, List<Column> columns, List<String> uniqueColumns, boolean ifNotExists) implements Statement {}
    public record DropTable(String name, boolean ifExists) implements Statement {}
    public record CreateIndex(String name, String table, String column, boolean unique) implements Statement {}
    public record DropIndex(String name) implements Statement {}
    public record Insert(String table, List<String> columns, List<List<Expr>> rows) implements Statement {}

    public record SelectItem(Expr expr, String alias, boolean star, String starTable) {}
    public record TableRef(String table, String alias) {
        public String effectiveAlias() { return alias != null ? alias : table; }
    }
    /** {@code type} is INNER, LEFT or CROSS (comma join). */
    public record Join(String type, TableRef ref, Expr on) {}
    public record OrderItem(Expr expr, boolean desc) {}

    public record Select(boolean distinct, List<SelectItem> items, TableRef from, List<Join> joins, Expr where,
                         List<Expr> groupBy, Expr having, List<OrderItem> orderBy, Long limit, Long offset)
            implements Statement {}

    public record Assignment(String column, Expr value) {}
    public record Update(String table, List<Assignment> sets, Expr where) implements Statement {}
    public record Delete(String table, Expr where) implements Statement {}

    public record Begin() implements Statement {}
    public record Commit() implements Statement {}
    public record Rollback() implements Statement {}
    public record Explain(Select select, boolean analyze) implements Statement {}
    public record ShowTables() implements Statement {}
    public record Describe(String table) implements Statement {}
    public record Analyze(String table) implements Statement {}
    public record Checkpoint() implements Statement {}
}

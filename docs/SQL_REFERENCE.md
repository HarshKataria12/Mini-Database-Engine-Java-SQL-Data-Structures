# SQL reference

Keywords are case-insensitive. Unquoted identifiers are folded to lower case; `"quoted"` identifiers are also folded
(names may contain only letters, digits and underscores when creating objects). Comments: `-- line` and `/* block */`.
Statements are separated by `;`.

## Data types

| Type | Java value | Notes |
|---|---|---|
| `INT` / `INTEGER` | `Integer` | 32-bit |
| `BIGINT` | `Long` | 64-bit |
| `DOUBLE` / `FLOAT` / `REAL` | `Double` | |
| `BOOLEAN` / `BOOL` | `Boolean` | `TRUE`, `FALSE` |
| `VARCHAR(n)` / `CHAR(n)` / `TEXT` | `String` | n ≤ 2000 characters (`TEXT` = 2000); default 255 |

Values are coerced to the column type on write when lossless (`5` → `5.0` for a `DOUBLE` column); lossy or incompatible
values are rejected. Column modifiers: `PRIMARY KEY`, `NOT NULL`, `NULL`, `UNIQUE`; table constraints
`PRIMARY KEY (col)` and `UNIQUE (col)`. Only single-column keys are supported. A primary key or `UNIQUE` column gets an
automatic unique B+ Tree index named `pk_<table>` / `uq_<table>_<column>` (names starting `pk_`/`uq_` are reserved).

## Statements

```sql
CREATE TABLE [IF NOT EXISTS] t (col type [constraints], ..., [PRIMARY KEY (col)], [UNIQUE (col)]);
DROP TABLE [IF EXISTS] t;
CREATE [UNIQUE] INDEX name ON t (col);
DROP INDEX name;

INSERT INTO t [(col, ...)] VALUES (expr, ...), (expr, ...);
UPDATE t SET col = expr [, col = expr ...] [WHERE cond];
DELETE FROM t [WHERE cond];

SELECT [DISTINCT] item [, item ...]
  [FROM t [[AS] alias]
     { [INNER] JOIN t2 [[AS] alias] ON cond
     | LEFT [OUTER] JOIN t2 [[AS] alias] ON cond
     | CROSS JOIN t2 [[AS] alias]
     | , t2 [[AS] alias] }...]
  [WHERE cond]
  [GROUP BY expr [, ...]]
  [HAVING cond]
  [ORDER BY expr [ASC|DESC] [, ...]]
  [LIMIT n [OFFSET m]];
-- item: * | alias.* | expr [[AS] name]

BEGIN | START TRANSACTION;   COMMIT;   ROLLBACK;
EXPLAIN [ANALYZE] SELECT ...;
SHOW TABLES;   DESCRIBE t;   ANALYZE [t];   CHECKPOINT;
```

`ORDER BY` and `GROUP BY` accept select-list aliases and 1-based ordinals. DDL and `CHECKPOINT` cannot run inside an
explicit transaction.

## Expressions

| Category | Syntax |
|---|---|
| Arithmetic | `+ - * / %` (integer division for integer operands; overflow and divide-by-zero are errors) |
| Comparison | `= <> != < <= > >=` |
| Logic | `AND OR NOT` with SQL three-valued logic |
| Predicates | `x [NOT] IN (a, b, ...)`, `x [NOT] BETWEEN a AND b`, `x [NOT] LIKE 'a%b_'`, `x IS [NOT] NULL` |
| Strings | `a \|\| b` |
| Scalar functions | `UPPER`, `LOWER`, `LENGTH`, `ABS`, `ROUND(x [, digits])`, `COALESCE(a, b, ...)`, `CONCAT(...)`, `SUBSTR(s, from [, len])` |
| Aggregates | `COUNT(*)`, `COUNT(x)`, `COUNT(DISTINCT x)`, `SUM`, `AVG`, `MIN`, `MAX` |

`NULL` sorts first in ascending order. `NULL` never matches an equality, never appears in an index, and `COUNT(x)` /
`SUM` / `AVG` ignore it. `LIKE` is case-sensitive; `%` matches any sequence and `_` any single character.

## Not supported

Subqueries, `UNION`, `RIGHT`/`FULL JOIN`, window functions, `ALTER TABLE`, views, foreign keys, composite keys,
default values, auto-increment, and prepared statements.

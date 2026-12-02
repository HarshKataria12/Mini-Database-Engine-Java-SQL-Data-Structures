# MiniDB Studio — a relational database engine built from scratch in Java

[![CI](https://github.com/HarshKataria12/Mini-Database-Engine-Java-SQL-Data-Structures/actions/workflows/ci.yml/badge.svg)](https://github.com/HarshKataria12/Mini-Database-Engine-Java-SQL-Data-Structures/actions/workflows/ci.yml)
![Java 17+](https://img.shields.io/badge/Java-17%2B-orange)
![Dependencies](https://img.shields.io/badge/runtime%20dependencies-0-brightgreen)
![License: MIT](https://img.shields.io/badge/license-MIT-blue)

MiniDB Studio is a small but complete relational database management system: SQL parser, cost-based query
planner, volcano-style executor, **page-based storage**, **persistent B+ Tree indexes**, **ACID transactions with a
write-ahead log** and **ARIES-style crash recovery**. It has zero runtime dependencies (just the JDK), a
command-line shell, and a local web UI ("Studio") with a query editor, schema browser and `EXPLAIN` viewer.

It was written to understand how databases actually work, so the code favours clarity over cleverness and every
layer can be read and tested in isolation.

```text
minidb> EXPLAIN ANALYZE SELECT c.name, o.status FROM customers c
   ...>   JOIN orders o ON o.customer_id = c.id WHERE c.id BETWEEN 10 AND 12;
QUERY PLAN
Project name, status  (est rows=6, cost=9.1, actual rows=9)
└─ IndexNestedLoopJoin orders AS o USING idx_orders_customer ON (o.customer_id = c.id)  (est rows=6, cost=9.1, actual rows=9)
   └─ IndexScan customers AS c USING pk_customers ((c.id BETWEEN 10 AND 12))  (est rows=2, cost=3.0, actual rows=3)
Execution time: 2.12 ms | buffer pool: 23 hits, 0 misses
```

## Features

| Area | What is implemented |
|---|---|
| **SQL** | `CREATE/DROP TABLE`, `CREATE [UNIQUE]/DROP INDEX`, `INSERT`, `UPDATE`, `DELETE`, `SELECT` with `WHERE`, `JOIN` (inner / left / cross / comma), `GROUP BY`, `HAVING`, aggregates (`COUNT`, `SUM`, `AVG`, `MIN`, `MAX`, `COUNT(DISTINCT …)`), `ORDER BY`, `LIMIT/OFFSET`, `DISTINCT`, `BEGIN/COMMIT/ROLLBACK`, `EXPLAIN [ANALYZE]`, `SHOW TABLES`, `DESCRIBE`, `ANALYZE` |
| **Expressions** | arithmetic, comparison, `AND/OR/NOT` with correct three-valued NULL logic, `IN`, `BETWEEN`, `LIKE`, `IS [NOT] NULL`, `\|\|`, `UPPER/LOWER/LENGTH/ABS/ROUND/COALESCE/CONCAT/SUBSTR` |
| **Types** | `INT`, `BIGINT`, `DOUBLE`, `BOOLEAN`, `VARCHAR(n)` / `TEXT`; `NOT NULL`, `PRIMARY KEY`, `UNIQUE` constraints |
| **Storage** | 4 KiB slotted pages, heap files, LRU buffer pool with pin counts, stable record ids, free-space reuse |
| **Indexing** | persistent **B+ Tree** (page-based, leaf-chained, duplicate keys, borrow/merge on delete, free-page recycling) |
| **Transactions** | write-ahead logging, atomic autocommit statements, statement-level rollback inside a transaction, serializable isolation |
| **Recovery** | CRC-framed WAL, analysis → redo (pageLSN-idempotent) → undo, compensation records, torn-tail detection, automatic checkpoints |
| **Planner** | predicate pushdown, cost-based `SeqScan` vs `IndexScan`, join strategy choice (index nested-loop / hash / nested-loop), statistics (row counts, distinct keys, min/max) |
| **Tooling** | interactive shell, web Studio, `EXPLAIN ANALYZE`, reproducible benchmark suite, 80+ JUnit tests incl. a randomised crash fuzzer |

## Quick start

Requires **Java 17+** and Maven.

```bash
mvn package                      # builds target/minidb-studio.jar and runs the tests
java -jar target/minidb-studio.jar --demo          # interactive shell with demo data loaded
java -jar target/minidb-studio.jar studio --demo   # web UI at http://127.0.0.1:8080
java -jar target/minidb-studio.jar run examples/demo.sql --db /tmp/tour   # scripted tour
java -jar target/minidb-studio.jar bench           # benchmark suite (see below)
```

Use it as a library:

```java
try (Database db = Database.open(Path.of("mydb"))) {
    Session s = db.session();
    s.execute("CREATE TABLE users (id INT PRIMARY KEY, name VARCHAR(40), age INT)");
    s.execute("CREATE INDEX idx_age ON users(age)");
    s.execute("INSERT INTO users VALUES (1, 'ada', 36), (2, 'alan', 41)");

    s.execute("BEGIN");
    s.execute("UPDATE users SET age = age + 1");
    s.execute("ROLLBACK");                       // nothing changed

    QueryResult r = s.execute("SELECT name FROM users WHERE age > 40");
}
```

## Architecture

```mermaid
flowchart TD
    UI["CLI shell · Studio web UI"] --> SES["Session (transactions, autocommit)"]
    SES --> PARSE["Lexer → Parser → AST"]
    SES --> PLAN["Planner (cost-based)"]
    PLAN --> OPS["Operators: SeqScan · IndexScan · Filter · Joins · Aggregate · Sort · Limit"]
    OPS --> TBL["Table (constraints, row logging, undo)"]
    TBL --> HEAP["HeapFile (slotted pages)"]
    TBL --> BT["B+ Tree indexes"]
    TBL --> TX["Transaction + WAL"]
    HEAP --> BP["BufferPool (LRU, pins, WAL hook)"]
    BT --> BP
    BP --> DM["DiskManager (4 KiB pages)"]
    TX --> LOG[("wal.log")]
    DM --> FILES[("*.tbl · *.idx")]
```

| Package | Responsibility |
|---|---|
| `storage` | `DiskManager`, `BufferPool`, `SlottedPage`, `HeapFile`, `RecordId` |
| `index` | `BPlusTree` |
| `types` | `DataType`, `Column`, `Values` (comparison/coercion), `RowCodec` (binary row format) |
| `catalog` | table/index metadata, atomically persisted catalog file |
| `tx` | `LogManager` (WAL), `Transaction`, `Recovery` |
| `sql` | `Lexer`, `Parser`, `Ast` |
| `exec` | `Planner`, `Operators`, `ExprCompiler`, `Table` |
| `cli`, `studio`, `bench` | shell, web UI, benchmark runner |

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for on-disk formats, the recovery algorithm and the planner's cost model,
and [docs/SQL_REFERENCE.md](docs/SQL_REFERENCE.md) for the SQL dialect.

### Design highlights

- **B+ Tree on pages, not objects.** Every node is a 4 KiB page fetched through the buffer pool, so indexes are
  persistent and bounded by disk, not heap. Entries are ordered by `(key, recordId)`, which makes duplicate keys
  and exact-pair deletes simple while keeping every operation `O(log n)`. Deletes rebalance by borrowing from or
  merging with siblings and collapse the root; freed pages go on a free list. A randomised test checks every
  structural invariant against a `TreeSet` model for node capacities 3–32.
- **Write-ahead logging done properly.** The buffer pool calls a hook to flush the log *before* any dirty page is
  written (the WAL rule); the log record is appended while the target page is still pinned, and its LSN is stamped
  into the page header so redo can tell whether a page already contains a change.
- **Recovery by repeating history.** On open after an unclean shutdown the engine analyses the log, redoes every
  change (skipping pages whose pageLSN is newer), then undoes transactions that never finished, newest first and
  skipping operations already compensated by a CLR. Indexes are derived data and are rebuilt from the recovered
  heap, so they never need their own logging.
- **A planner that explains itself.** `EXPLAIN` prints the chosen plan with row/cost estimates; `EXPLAIN ANALYZE`
  adds actual row counts, time and buffer-pool hits/misses so you can see where estimates are off.

## Benchmarks

`java -jar target/minidb-studio.jar bench` (or `scripts/run-benchmark.sh`) runs a **seeded, reproducible** workload:
for the same `--rows` and `--seed` every table and every query parameter is identical. Each indexed query is compared
with the same query on an identical table that has no indexes. Full output, including p95 latencies and the plan
chosen for each query, is in [docs/BENCHMARKS.md](docs/BENCHMARKS.md).

Excerpt from one run on 50,000-row tables (Apple Silicon, Java 25, warm 32 MiB buffer pool; timings include parsing
and planning, and vary a little from run to run):

| Workload | With indexes (median) | Without indexes (median) | Result |
| --- | --- | --- | --- |
| Bulk insert 50000 rows (1 txn, 200 rows/stmt) | 61,233 rows/s | 403,456 rows/s | 6.59x slower with PK + secondary index |
| Point lookup by id | 23 µs (p95 105 µs, n=2000) | 4.54 ms (p95 7.75 ms, n=30) | 194x faster |
| Range scan (100 ids) | 55 µs (p95 199 µs, n=500) | 4.67 ms (p95 5.06 ms, n=30) | 85x faster |
| Secondary index equality (age, ~833 rows) | 214 µs (p95 373 µs, n=200) | 4.36 ms (p95 4.58 ms, n=20) | 20x faster |
| Join: 50 users x orders | 351 µs (p95 413 µs, n=200) | 11.13 ms (p95 15.20 ms, n=10) | 32x faster |
| UPDATE by id (autocommit, fsync per statement) | 3.94 ms (p95 4.97 ms, n=500) | 9.97 ms (p95 10.04 ms, n=20) | 2.5x faster |
| Full-scan GROUP BY (25 groups) | 8.59 ms (p95 10.18 ms, n=5) | (no index applies) | — |

Honest reading of these numbers: index speedups are large because the baseline is a full scan of 50,000 rows;
a scan costs O(n) while a B+ Tree lookup costs O(log n), so the gap widens as tables grow. Writes pay for index maintenance (bulk insert is several times slower
with a primary key and a secondary index), and durable commits are bounded by `fsync` latency, which is why
batching inserts in one transaction was roughly 50x faster than autocommitting each row in the run above (13k vs 0.3k inserts/s).

## Testing

```bash
mvn test        # 80+ tests, ~15 s
```

- **Unit tests** for pages, buffer pool, heap file, lexer and parser.
- **B+ Tree model tests**: random insert/delete/range workloads at node capacities 3–32 compared with a
  `TreeSet`, with all invariants (ordering, bounds, uniform depth, fill factor, leaf chain, size) verified.
- **End-to-end SQL tests**: NULL semantics, joins (every strategy returns identical results), aggregates,
  constraints, error messages.
- **Planner tests**: asserts which access path and join strategy are chosen, and that indexed and non-indexed
  plans always agree.
- **Transaction tests**: rollback restores heap *and* indexes, failed statements are undone atomically, a second
  session blocks on an open transaction, concurrent writers don't corrupt data.
- **Recovery tests**: redo-only and undo-only crashes, mixes of committed / rolled-back / in-flight transactions,
  repeated crashes during recovery, torn log tails, and a **randomised crash fuzzer** that runs random
  transactions, crashes at a random point (randomly flushing or dropping dirty pages, with tiny buffer pools and
  frequent checkpoints) and requires the recovered database to equal an in-memory model of committed state.
  (This fuzzing found a genuine bug during development: LSNs restarted after a log truncation, so redo skipped
  newer records. LSNs are now monotonic across checkpoints.)

## Limitations

This is an educational engine, not a production database. Known limits:

- One transaction at a time (a global gate gives serializable isolation but no write concurrency).
- DDL is not transactional (it checkpoints and cannot run inside `BEGIN`).
- Single-column indexes and primary keys only; no foreign keys, views, subqueries, `UNION`, `RIGHT/FULL JOIN`, or window functions.
- Rows must fit in one page (~4 KB); indexed `VARCHAR` values are limited to 100 bytes.
- Indexes are rebuilt (not replayed) after a crash, so recovery time grows with table size.
- Planner statistics are simple (row count, distinct keys, min/max) and refreshed lazily.

## License

[MIT](LICENSE)

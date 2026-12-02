## Benchmark results

- Rows per table: **50,000** (users, orders) · seed **42** · buffer pool 8192 pages (32 MiB) · warm cache
- Environment: Mac OS X aarch64 · 8 cores · Java 25.0.5
- Each timing includes SQL parsing, planning, execution and (for DML) a durable fsync'd commit.

| Workload | With indexes (median) | Without indexes (median) | Result | Plan |
|---|---|---|---|---|
| Bulk insert 50000 rows (1 txn, 200 rows/stmt) | 61,233 rows/s | 403,456 rows/s | 6.59x slower with PK + secondary index | — |
| Point lookup by id | 23 µs (p95 105 µs, n=2000) | 4.54 ms (p95 7.75 ms, n=30) | 194x faster | IndexScan users_idx pk_users_idx |
| Range scan (100 ids) | 55 µs (p95 199 µs, n=500) | 4.67 ms (p95 5.06 ms, n=30) | 85x faster | IndexScan users_idx pk_users_idx |
| Secondary index equality (age, ~833 rows) | 214 µs (p95 373 µs, n=200) | 4.36 ms (p95 4.58 ms, n=20) | 20x faster | IndexScan users_idx idx_users_age |
| Join: 50 users x orders | 351 µs (p95 413 µs, n=200) | 11.13 ms (p95 15.20 ms, n=10) | 32x faster | IndexNestedLoopJoin orders_idx AS o idx_orders_user → IndexScan users_idx AS u pk_users_idx |
| UPDATE by id (autocommit, fsync per statement) | 3.94 ms (p95 4.97 ms, n=500) | 9.97 ms (p95 10.04 ms, n=20) | 2.5x faster | IndexScan users_idx pk_users_idx (access path; fsync dominates both) |
| Full-scan GROUP BY (25 groups) | 8.59 ms (p95 10.18 ms, n=5) | (no index applies) | — | HashAggregate |

### Durability cost (WAL fsync per commit)

| Mode | Throughput |
|---|---|
| 200 single-row autocommit inserts | 266 inserts/s |
| 200 inserts in one transaction | 13,321 inserts/s |

### Crash recovery

| Scenario | Recovery time | What recovery did | Rows after recovery |
|---|---|---|---|
| Power loss, no data pages flushed (redo of 20,000 committed rows) | 182 ms | **20,000 committed changes redone** from the log (no data pages had been flushed) | 20,000 (expected 20,000) |
| Power loss with dirty pages on disk + 5,000 uncommitted rows (undo) | 179 ms | 25,000 changes redone-or-skipped by pageLSN, **5,000 uncommitted operations undone** | 20,000 (expected 20,000) |

Recovery time includes rebuilding every B+ Tree index from the recovered heap files.

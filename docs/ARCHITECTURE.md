# Architecture

This document describes how MiniDB Studio is put together, from bytes on disk up to the query planner.

## Directory layout of a database

```
mydb/
├── catalog.meta        table / column / index definitions (text, replaced atomically)
├── wal.log             write-ahead log (truncated at every checkpoint)
├── minidb.lock         OS file lock: one process per database
├── <table>.tbl         heap file: slotted pages holding rows
└── <index>.idx         B+ Tree file: page 0 = meta, other pages = nodes
```

All data files are arrays of 4096-byte pages addressed by page number.

## Pages

### Heap pages (slotted)

```
offset 0   numSlots   u16
offset 2   dataBytes  u16     bytes used by the record area, garbage included
offset 4   pageLsn    u64     LSN of the last logged change applied to this page
offset 12  slot[0..n) 4 bytes each: offset u16, length u16     (length 0 = empty slot)
           ...free space...
           records, packed from the end of the page towards the front
```

- A record id is `(page, slot)`. Deleting a record only zeroes its slot, so other records never move and ids
  stay valid; the page compacts lazily when an insert needs contiguous space.
- An all-zero page is a valid empty page, which lets the file grow without initialisation.
- The table's free-space bookkeeping is in memory: the "last page" plus a set of pages that lost records.

### Row format

`[null bitmap: ceil(n/8) bytes][values of non-null columns]` with `INT` = 4 bytes, `BIGINT`/`DOUBLE` = 8,
`BOOLEAN` = 1, `VARCHAR` = 2-byte length + UTF-8. Rows larger than 4000 bytes are rejected.

### B+ Tree pages

```
meta page 0:  magic u32 | root u32 | maxKeys u32 | height u32 | freeHead u32 | size u64
node page:    type u8 (1=leaf, 2=internal) | count u16 | next u32 (leaf chain)
              leaf:     count × (key, page u32, slot u16)
              internal: child0 u32, then count × (key, page u32, slot u16, child u32)
```

- Entries are compared on `(key, recordId)`, so duplicates of a key are distinct entries and separators are exact.
- Fan-out is 200 keys per node for fixed-width keys and 32 for `VARCHAR` (keys ≤ 100 bytes).
- **Insert** descends recursively, splitting full nodes and pushing the median up; a root split adds a level.
- **Delete** removes from the leaf; an under-full node (< `maxKeys/2`) first borrows from a sibling that has spare keys,
  otherwise merges with a sibling. An internal root left with no keys is replaced by its only child.
  Freed pages are chained through the meta page's `freeHead` and reused by later splits.
- **Range scans** locate the first leaf with one root-to-leaf descent and then follow the `next` pointers.
- `checkInvariants()` validates ordering, key bounds, uniform leaf depth, fill factor, leaf-chain order and the entry
  count; tests call it after random workloads.

## Buffer pool

A fixed number of frames (default 2048 = 8 MiB) shared by all files and keyed by `(fileId, pageNo)`. Replacement is LRU
among unpinned frames; every `fetch` must be paired with an `unpin`, and a leaked pin eventually surfaces as
"buffer pool exhausted" (tests run with 16-page pools to catch this). Before any dirty frame is written to disk the pool
runs a hook that flushes the write-ahead log, which is what enforces the WAL rule.

## Transactions and the write-ahead log

**Log record framing**: `[length u32][crc32 u32][payload]`. The file header holds a magic string and a *base LSN*;
`LSN = base + file offset`. Truncating the log after a checkpoint advances the base so LSNs never decrease (pages remember
LSNs across checkpoints, so this matters for redo correctness).

| Record | Meaning |
|---|---|
| `BEGIN` / `COMMIT` / `ABORT` | transaction boundaries (BEGIN is written lazily at the first data change) |
| `INSERT(table, rid, row)` | row written to a slot; also the redo image |
| `DELETE(table, rid, row)` | row removed; the old row is the undo image |
| `CLR(table, rid, row?, undoneLsn)` | compensation record written while undoing, so undo never repeats |

An `UPDATE` is logged as a `DELETE` plus an `INSERT`.

**Write path** (`Table.insert`): validate constraints → encode row → `HeapFile.insert`, which, while the target page is
pinned, appends the log record and stamps its LSN into the page header → update every index → bump counters.

**Commit** appends `COMMIT` and `fsync`s the log; data pages are written lazily (no-force) and may be written before commit
(steal). **Rollback** walks the transaction's operations newest-first, applies the inverse change to heap and indexes,
and logs a `CLR` for each. A failed statement inside a transaction rolls back to a savepoint taken at statement start, so
statements are atomic even in explicit transactions.

**Isolation**: a single gate serialises transactions, giving serializable isolation without locks. Autocommit statements
take the gate for their duration; `BEGIN` holds it until `COMMIT`/`ROLLBACK`.

**Checkpoints** (flush all pages, then truncate the log) happen on clean shutdown, after every DDL statement and when the
log passes 8 MiB.

## Crash recovery

Run automatically by `Database.open` when `wal.log` contains records:

1. **Analysis** - a transaction is *finished* if it has a `COMMIT` or `ABORT` record; any other transaction that logged
   data changes is a *loser*.
2. **Redo (repeat history)** - every `INSERT`, `DELETE` and `CLR` is re-applied in log order, except when the target page's
   `pageLsn` is already ≥ the record's LSN. This makes redo idempotent and means recovery can itself crash and restart safely.
3. **Undo** - each loser's operations that have no matching `CLR` are reversed, newest first, across all losers.
4. **Rebuild indexes** from the recovered heap files (indexes are not logged), flush everything, then truncate the log.

`Database.simulateCrash(flushPages)` is a test hook that drops all in-memory state: with `false` no data pages reach
disk (exercises redo); with `true` every dirty page, including uncommitted changes, is written first (exercises undo).

## Query processing

```
SQL text → Lexer → Parser → AST → Planner → PlanNode tree → iterators → rows
```

**Operators** follow the Volcano model: each `PlanNode` opens an `Iterator<Object[]>` that pulls from its children.
`SeqScan`, `IndexScan`, `Filter`, `Project`, `Sort`, `Limit`, `Distinct`, `HashAggregate`, `NestedLoopJoin`, `HashJoin`,
`IndexNestedLoopJoin`, `OneRow`. Expressions are compiled once into closures bound to column positions.

**Planner steps**

1. Split `WHERE` into AND-ed conjuncts and push each one that references a single table down to that table's scan
   (not below the nullable side of a `LEFT JOIN`).
2. For every table, derive index bounds from conjuncts of the form `col op constant` / `col BETWEEN a AND b` and cost each
   candidate index against a sequential scan:
   - sequential scan: `pages + 0.01 × rows`
   - index scan: `height + min(estimatedRows, pages) + 0.01 × estimatedRows`
   - equality on a unique index always wins (exactly one row)
   - selectivity: `1 / distinctKeys` for equality; `(hi − lo) / (max − min)` for numeric ranges; 1/3 or 0.11 otherwise
3. Join left-deep. Conditions from `ON` (and, for inner joins, cross-table conjuncts from `WHERE`) are split into equality
   pairs and residuals. With equality pairs the planner picks `IndexNestedLoopJoin` when the inner column has an index and
   `leftCost + leftRows × (height + 1)` beats the hash join's `leftCost + rightCost + leftRows + rightRows`; otherwise
   `HashJoin`. No equality → `NestedLoopJoin`.
4. Add `HashAggregate` (group keys and aggregate calls become columns of an intermediate schema, which `HAVING`, `ORDER BY`
   and the select list are then compiled against), `Sort`, `Project`, `Distinct`, `Limit`.

Statistics (row count, distinct key count and min/max per index) are recomputed by `ANALYZE` and automatically once a table
has changed by more than max(20, 20 %) of its rows since the last analysis.

## Web Studio

`StudioServer` uses the JDK's built-in `HttpServer`: `GET /` serves one static HTML page, `POST /api/query` runs SQL on a
shared session, `GET /api/schema` lists tables. Because it executes arbitrary SQL it binds to loopback only and rejects
requests whose `Host` is not `localhost`/`127.0.0.1` or whose `Origin` differs from the host (DNS-rebinding / CSRF guard).

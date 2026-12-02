package com.harshkataria.minidb.bench;

import com.harshkataria.minidb.Database;
import com.harshkataria.minidb.Options;
import com.harshkataria.minidb.QueryResult;
import com.harshkataria.minidb.Session;
import com.harshkataria.minidb.tx.Recovery;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.function.IntFunction;
import java.util.stream.Stream;

/**
 * Reproducible benchmark suite. All data and query parameters come from a seeded {@link Random}, so a given
 * ({@code rows}, {@code seed}) pair produces identical workloads; timings of course vary with the machine.
 *
 * <p>Every indexed workload is compared against the same query on an identical table without indexes. Medians
 * and 95th percentiles are reported per operation, including SQL parsing and planning. The buffer pool is large
 * enough to hold the data set, so these are warm-cache numbers.
 */
public final class BenchmarkRunner {
    private BenchmarkRunner() {}

    private record Stat(double medianMs, double p95Ms, int reps) {}

    private static final String[] CITIES = {"Berlin", "Munich", "Hamburg", "Cologne", "Frankfurt", "Stuttgart", "Leipzig",
            "Dresden", "Bremen", "Hannover", "Nuremberg", "Essen", "Dortmund", "Bonn", "Mannheim", "Karlsruhe", "Augsburg",
            "Wiesbaden", "Aachen", "Kiel", "Rostock", "Erfurt", "Mainz", "Lübeck", "Potsdam"};

    public static void run(int rows, long seed, Path outFile) throws IOException {
        Path dir = Files.createTempDirectory("minidb-bench");
        StringBuilder md = new StringBuilder();
        try {
            Options opts = Options.defaults().withBufferPoolPages(8192);
            try (Database db = Database.open(dir.resolve("main"), opts)) {
                Session s = db.session();
                Random rnd = new Random(seed);
                List<String[]> table = new ArrayList<>();

                System.out.println("== Loading " + rows + " users and " + rows + " orders (seed " + seed + ")");
                s.execute("CREATE TABLE users_idx (id INT PRIMARY KEY, name VARCHAR(40), age INT, city VARCHAR(30), balance DOUBLE)");
                s.execute("CREATE INDEX idx_users_age ON users_idx(age)");
                s.execute("CREATE TABLE users_scan (id INT, name VARCHAR(40), age INT, city VARCHAR(30), balance DOUBLE)");
                s.execute("CREATE TABLE orders_idx (id INT PRIMARY KEY, user_id INT, amount DOUBLE)");
                s.execute("CREATE INDEX idx_orders_user ON orders_idx(user_id)");
                s.execute("CREATE TABLE orders_scan (id INT, user_id INT, amount DOUBLE)");

                List<Integer> ids = new ArrayList<>();
                for (int i = 1; i <= rows; i++) ids.add(i);
                Collections.shuffle(ids, rnd);
                String[] userRows = new String[rows];
                for (int i = 0; i < rows; i++) {
                    int id = ids.get(i);
                    userRows[i] = String.format(Locale.ROOT, "(%d, 'user_%d', %d, '%s', %.2f)", id, id, 18 + rnd.nextInt(60),
                            CITIES[rnd.nextInt(CITIES.length)], rnd.nextInt(1_000_000) / 100.0);
                }
                String[] orderRows = new String[rows];
                for (int i = 0; i < rows; i++) {
                    orderRows[i] = String.format(Locale.ROOT, "(%d, %d, %.2f)", i + 1, 1 + rnd.nextInt(rows), rnd.nextInt(50_000) / 100.0);
                }

                double tIdx = load(s, "users_idx", userRows);
                double tScan = load(s, "users_scan", userRows);
                load(s, "orders_idx", orderRows);
                load(s, "orders_scan", orderRows);
                s.execute("ANALYZE");
                table.add(new String[]{"Bulk insert " + rows + " rows (1 txn, 200 rows/stmt)",
                        String.format(Locale.ROOT, "%,.0f rows/s", rows / tIdx),
                        String.format(Locale.ROOT, "%,.0f rows/s", rows / tScan),
                        String.format(Locale.ROOT, "%.2fx slower with PK + secondary index", tScan > 0 ? tIdx / tScan : 0), "—"});

                // ---- point lookups
                String[] pointIdx = new String[2000], pointScan = new String[30];
                for (int i = 0; i < pointIdx.length; i++) pointIdx[i] = "SELECT * FROM users_idx WHERE id = " + (1 + rnd.nextInt(rows));
                for (int i = 0; i < pointScan.length; i++) pointScan[i] = "SELECT * FROM users_scan WHERE id = " + (1 + rnd.nextInt(rows));
                compare(table, "Point lookup by id", s, pointIdx, pointScan);

                // ---- range scan
                String[] rangeIdx = new String[500], rangeScan = new String[30];
                for (int i = 0; i < rangeIdx.length; i++) {
                    int lo = 1 + rnd.nextInt(rows - 100);
                    rangeIdx[i] = "SELECT COUNT(*) FROM users_idx WHERE id BETWEEN " + lo + " AND " + (lo + 99);
                }
                for (int i = 0; i < rangeScan.length; i++) {
                    int lo = 1 + rnd.nextInt(rows - 100);
                    rangeScan[i] = "SELECT COUNT(*) FROM users_scan WHERE id BETWEEN " + lo + " AND " + (lo + 99);
                }
                compare(table, "Range scan (100 ids)", s, rangeIdx, rangeScan);

                // ---- secondary index equality
                String[] ageIdx = new String[200], ageScan = new String[20];
                for (int i = 0; i < ageIdx.length; i++) ageIdx[i] = "SELECT COUNT(*) FROM users_idx WHERE age = " + (18 + rnd.nextInt(60));
                for (int i = 0; i < ageScan.length; i++) ageScan[i] = "SELECT COUNT(*) FROM users_scan WHERE age = " + (18 + rnd.nextInt(60));
                compare(table, "Secondary index equality (age, ~" + rows / 60 + " rows)", s, ageIdx, ageScan);

                // ---- join
                String[] joinIdx = new String[200], joinScan = new String[10];
                for (int i = 0; i < joinIdx.length; i++) {
                    int lo = 1 + rnd.nextInt(rows - 50);
                    joinIdx[i] = "SELECT u.name, o.amount FROM users_idx u JOIN orders_idx o ON o.user_id = u.id WHERE u.id BETWEEN " + lo + " AND " + (lo + 49);
                }
                for (int i = 0; i < joinScan.length; i++) {
                    int lo = 1 + rnd.nextInt(rows - 50);
                    joinScan[i] = "SELECT u.name, o.amount FROM users_scan u JOIN orders_scan o ON o.user_id = u.id WHERE u.id BETWEEN " + lo + " AND " + (lo + 49);
                }
                compare(table, "Join: 50 users x orders", s, joinIdx, joinScan);

                // ---- update by key
                String[] updIdx = new String[500], updScan = new String[20];
                for (int i = 0; i < updIdx.length; i++) updIdx[i] = "UPDATE users_idx SET balance = balance + 1 WHERE id = " + (1 + rnd.nextInt(rows));
                for (int i = 0; i < updScan.length; i++) updScan[i] = "UPDATE users_scan SET balance = balance + 1 WHERE id = " + (1 + rnd.nextInt(rows));
                compareDml(table, "UPDATE by id (autocommit, fsync per statement)", s, updIdx, updScan);

                // ---- full-scan aggregate (same for both: no index helps)
                Stat agg = measure(5, 1, i -> "SELECT city, COUNT(*), AVG(balance) FROM users_scan GROUP BY city", s);
                table.add(new String[]{"Full-scan GROUP BY (25 groups)", fmt(agg), "(no index applies)", "—", "HashAggregate"});

                md.append(render(rows, seed, table));
                md.append(commitCost(db));
                s.close();
            }
            md.append(recovery(dir.resolve("recovery"), Math.min(rows, 20_000), seed));
        } finally {
            deleteRecursively(dir);
        }
        System.out.println();
        System.out.println(md);
        if (outFile != null) {
            Files.writeString(outFile, md.toString());
            System.out.println("Wrote " + outFile.toAbsolutePath());
        }
    }

    private static double load(Session s, String table, String[] rows) {
        long t0 = System.nanoTime();
        s.execute("BEGIN");
        for (int i = 0; i < rows.length; i += 200) {
            s.execute("INSERT INTO " + table + " VALUES " + String.join(", ", Arrays.copyOfRange(rows, i, Math.min(rows.length, i + 200))));
        }
        s.execute("COMMIT");
        double sec = (System.nanoTime() - t0) / 1e9;
        System.out.printf(Locale.ROOT, "   %-12s %6.2f s%n", table, sec);
        return sec;
    }

    private static Stat measure(int reps, int warmup, IntFunction<String> sql, Session s) {
        for (int i = 0; i < warmup; i++) s.execute(sql.apply(i));
        long[] ns = new long[reps];
        for (int i = 0; i < reps; i++) {
            String q = sql.apply(i);
            long t0 = System.nanoTime();
            s.execute(q);
            ns[i] = System.nanoTime() - t0;
        }
        Arrays.sort(ns);
        return new Stat(ns[reps / 2] / 1e6, ns[Math.min(reps - 1, (int) Math.ceil(reps * 0.95) - 1)] / 1e6, reps);
    }

    private static String fmt(Stat st) {
        return String.format(Locale.ROOT, "%s (p95 %s, n=%d)", ms(st.medianMs), ms(st.p95Ms), st.reps);
    }

    private static String ms(double v) {
        return v < 1 ? String.format(Locale.ROOT, "%.0f µs", v * 1000) : String.format(Locale.ROOT, "%.2f ms", v);
    }

    private static void compare(List<String[]> table, String name, Session s, String[] indexed, String[] scan) {
        Stat a = measure(indexed.length, 5, i -> indexed[i], s);
        Stat b = measure(scan.length, 2, i -> scan[i], s);
        table.add(new String[]{name, fmt(a), fmt(b), String.format(Locale.ROOT, "%.0fx faster", b.medianMs / a.medianMs), planOf(s, indexed[0])});
        System.out.println("   done: " + name);
    }

    private static void compareDml(List<String[]> table, String name, Session s, String[] indexed, String[] scan) {
        Stat a = measure(indexed.length, 5, i -> indexed[i], s);
        Stat b = measure(scan.length, 2, i -> scan[i], s);
        String where = indexed[0].substring(indexed[0].indexOf(" WHERE "));
        String access = planOf(s, "SELECT * FROM users_idx" + where);
        table.add(new String[]{name, fmt(a), fmt(b), String.format(Locale.ROOT, "%.1fx faster", b.medianMs / a.medianMs),
                access + " (access path; fsync dominates both)"});
        System.out.println("   done: " + name);
    }

    private static String planOf(Session s, String sql) {
        QueryResult r = s.execute("EXPLAIN " + sql);
        StringBuilder sb = new StringBuilder();
        for (Object[] row : r.rows()) {
            String line = row[0].toString().replaceAll("\\s*\\(est rows.*\\)$", "").replaceAll("^[ │├└─]+", "").trim();
            if (line.startsWith("Project") || line.startsWith("HashAggregate") && sb.length() == 0) continue;
            if (line.startsWith("Filter")) continue;
            if (sb.length() > 0) sb.append(" → ");
            sb.append(line.replaceAll("\\(.*\\)", "").replaceAll("USING ", "").trim().replaceAll(" ON$", ""));
        }
        return sb.toString();
    }

    private static String render(int rows, long seed, List<String[]> table) {
        StringBuilder sb = new StringBuilder();
        sb.append("## Benchmark results\n\n");
        sb.append(String.format(Locale.ROOT, "- Rows per table: **%,d** (users, orders) · seed **%d** · buffer pool 8192 pages (32 MiB) · warm cache%n", rows, seed));
        sb.append("- Environment: ").append(System.getProperty("os.name")).append(' ').append(System.getProperty("os.arch"))
                .append(" · ").append(Runtime.getRuntime().availableProcessors()).append(" cores · Java ")
                .append(System.getProperty("java.version")).append("\n");
        sb.append("- Each timing includes SQL parsing, planning, execution and (for DML) a durable fsync'd commit.\n\n");
        sb.append("| Workload | With indexes (median) | Without indexes (median) | Result | Plan |\n");
        sb.append("|---|---|---|---|---|\n");
        for (String[] r : table) sb.append("| ").append(String.join(" | ", r)).append(" |\n");
        sb.append('\n');
        return sb.toString();
    }

    private static String commitCost(Database db) {
        Session s = db.session();
        s.execute("CREATE TABLE commit_test (id INT PRIMARY KEY, v VARCHAR(20))");
        int n = 200;
        long t0 = System.nanoTime();
        for (int i = 0; i < n; i++) s.execute("INSERT INTO commit_test VALUES (" + i + ", 'x')");
        double autocommit = (System.nanoTime() - t0) / 1e9;
        t0 = System.nanoTime();
        s.execute("BEGIN");
        for (int i = n; i < 2 * n; i++) s.execute("INSERT INTO commit_test VALUES (" + i + ", 'x')");
        s.execute("COMMIT");
        double batched = (System.nanoTime() - t0) / 1e9;
        return String.format(Locale.ROOT, "### Durability cost (WAL fsync per commit)%n%n"
                        + "| Mode | Throughput |%n|---|---|%n"
                        + "| %d single-row autocommit inserts | %,.0f inserts/s |%n"
                        + "| %d inserts in one transaction | %,.0f inserts/s |%n%n",
                n, n / autocommit, n, n / batched);
    }

    private static String recovery(Path base, int rows, long seed) throws IOException {
        StringBuilder sb = new StringBuilder("### Crash recovery\n\n");
        sb.append("| Scenario | Recovery time | What recovery did | Rows after recovery |\n|---|---|---|---|\n");
        for (boolean flushPages : new boolean[]{false, true}) {
            Path dir = base.resolve(flushPages ? "undo" : "redo");
            Random rnd = new Random(seed);
            int inFlight = 5000;
            try (Database db = Database.open(dir)) {
                Session s = db.session();
                s.execute("CREATE TABLE t (id INT PRIMARY KEY, payload VARCHAR(40))");
                s.execute("BEGIN");
                for (int i = 0; i < rows; i += 200) {
                    StringBuilder ins = new StringBuilder("INSERT INTO t VALUES ");
                    for (int j = i; j < Math.min(rows, i + 200); j++) {
                        if (j > i) ins.append(", ");
                        ins.append('(').append(j).append(", 'p").append(rnd.nextInt(1000)).append("')");
                    }
                    s.execute(ins.toString());
                }
                s.execute("COMMIT");
                s.execute("BEGIN");
                for (int i = 0; i < inFlight; i += 200) {
                    StringBuilder ins = new StringBuilder("INSERT INTO t VALUES ");
                    for (int j = i; j < i + 200; j++) ins.append(j > i ? ", " : "").append('(').append(rows + 1 + j).append(", 'in-flight')");
                    s.execute(ins.toString());
                }
                db.simulateCrash(flushPages);
            }
            long t0 = System.nanoTime();
            try (Database db = Database.open(dir)) {
                double ms = (System.nanoTime() - t0) / 1e6;
                Recovery.Report r = db.recoveryReport();
                Object count = db.execute("SELECT COUNT(*) FROM t").scalar();
                String what = flushPages
                        ? String.format(Locale.ROOT, "%,d changes redone-or-skipped by pageLSN, **%,d uncommitted operations undone**", r.redone(), r.undone())
                        : String.format(Locale.ROOT, "**%,d committed changes redone** from the log (no data pages had been flushed)", r.redone());
                sb.append(String.format(Locale.ROOT, "| %s | %.0f ms | %s | %s (expected %,d) |%n",
                        flushPages ? "Power loss with dirty pages on disk + " + String.format(Locale.ROOT, "%,d", inFlight) + " uncommitted rows (undo)"
                                : "Power loss, no data pages flushed (redo of " + String.format(Locale.ROOT, "%,d", rows) + " committed rows)",
                        ms, what, String.format(Locale.ROOT, "%,d", (Long) count), rows));
            }
        }
        sb.append("\nRecovery time includes rebuilding every B+ Tree index from the recovered heap files.\n");
        return sb.toString();
    }

    private static void deleteRecursively(Path dir) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // temp directory cleanup is best-effort
                }
            });
        }
    }
}

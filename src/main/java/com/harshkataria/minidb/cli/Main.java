package com.harshkataria.minidb.cli;

import com.harshkataria.minidb.Database;
import com.harshkataria.minidb.Session;
import com.harshkataria.minidb.SqlException;
import com.harshkataria.minidb.bench.BenchmarkRunner;
import com.harshkataria.minidb.studio.StudioServer;

import java.nio.file.Files;
import java.nio.file.Path;

/** Command-line entry point: {@code shell} (default), {@code studio}, {@code exec}, {@code run}, {@code bench}. */
public final class Main {
    private Main() {}

    private static final String USAGE = String.join("\n",
            "MiniDB Studio — a relational database engine in Java",
            "",
            "Usage: java -jar minidb-studio.jar [command] [options]",
            "",
            "Commands:",
            "  shell            interactive SQL shell (default)",
            "  studio           web UI at http://127.0.0.1:8080",
            "  exec \"<sql>\"     run SQL statements and exit",
            "  run <file.sql>   run a SQL script file",
            "  bench            run the reproducible benchmark suite",
            "",
            "Options:",
            "  --db <dir>       database directory (default ./minidb-data)",
            "  --port <n>       Studio port (default 8080)",
            "  --demo           load demo data if the database is empty",
            "  --rows <n>       benchmark table size (default 50000)",
            "  --seed <n>       benchmark random seed (default 42)",
            "  --out <file>     write benchmark results (markdown) to a file");

    public static void main(String[] args) throws Exception {
        String command = "shell";
        Path dbDir = Path.of("minidb-data");
        int port = 8080, rows = 50_000;
        long seed = 42;
        boolean demo = false;
        Path outFile = null;
        String positional = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--db": dbDir = Path.of(args[++i]); break;
                case "--port": port = Integer.parseInt(args[++i]); break;
                case "--rows": rows = Integer.parseInt(args[++i]); break;
                case "--seed": seed = Long.parseLong(args[++i]); break;
                case "--out": outFile = Path.of(args[++i]); break;
                case "--demo": demo = true; break;
                case "-h": case "--help": case "help": System.out.println(USAGE); return;
                case "shell": case "studio": case "exec": case "run": case "bench": command = args[i]; break;
                default:
                    if (args[i].startsWith("--")) {
                        System.err.println("Unknown option: " + args[i]);
                        System.err.println(USAGE);
                        System.exit(2);
                    }
                    positional = args[i];
            }
        }
        try {
            switch (command) {
                case "bench":
                    BenchmarkRunner.run(rows, seed, outFile);
                    return;
                case "exec": {
                    if (positional == null) throw new SqlException("exec needs a SQL string");
                    try (Database db = Database.open(dbDir)) {
                        Session s = db.session();
                        if (demo && db.tables().isEmpty()) System.out.println(DemoData.load(s));
                        s.executeScript(positional, r -> System.out.println(ResultFormatter.format(r)));
                    }
                    return;
                }
                case "run": {
                    if (positional == null) throw new SqlException("run needs a file path");
                    try (Database db = Database.open(dbDir)) {
                        Session s = db.session();
                        s.executeScript(Files.readString(Path.of(positional)), r -> System.out.println(ResultFormatter.format(r)));
                    }
                    return;
                }
                case "studio": {
                    Database db = Database.open(dbDir);
                    if (demo && db.tables().isEmpty()) System.out.println(DemoData.load(db.session()));
                    StudioServer server = new StudioServer(db, port);
                    Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                        server.stop();
                        try {
                            db.close();
                        } catch (RuntimeException ignored) {
                            // already closing
                        }
                    }));
                    server.start();
                    System.out.println("MiniDB Studio running at http://127.0.0.1:" + port + "  (database: " + dbDir.toAbsolutePath() + ")");
                    System.out.println("Press Ctrl+C to stop.");
                    Thread.currentThread().join();
                    return;
                }
                default:
                    try (Database db = Database.open(dbDir)) {
                        if (demo && db.tables().isEmpty()) System.out.println(DemoData.load(db.session()));
                        new Shell(db, System.out).run(System.in, System.console() != null);
                    }
            }
        } catch (SqlException e) {
            System.err.println("Error: " + e.getMessage());
            System.exit(1);
        }
    }
}

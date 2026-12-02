package com.harshkataria.minidb.cli;

import com.harshkataria.minidb.Database;
import com.harshkataria.minidb.Session;
import com.harshkataria.minidb.SqlException;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

/** Interactive SQL shell (REPL). Statements end with a semicolon; lines starting with '.' are shell commands. */
public final class Shell {
    private final Database db;
    private final Session session;
    private final PrintStream out;
    private boolean timer = true;

    public Shell(Database db, PrintStream out) {
        this.db = db;
        this.session = db.session();
        this.out = out;
    }

    public void run(InputStream in, boolean interactive) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        if (interactive) {
            out.println("MiniDB Studio 1.0 — database: " + db.directory().toAbsolutePath());
            if (db.recoveryReport() != null) out.println("Recovered from an unclean shutdown (" + db.recoveryReport() + ")");
            out.println("Type .help for commands. End SQL statements with ';'.");
        }
        StringBuilder buffer = new StringBuilder();
        while (true) {
            if (interactive) {
                out.print(buffer.length() == 0 ? (session.inTransaction() ? "minidb*> " : "minidb> ") : "     ...> ");
                out.flush();
            }
            String line = reader.readLine();
            if (line == null) break;
            if (buffer.length() == 0 && line.trim().startsWith(".")) {
                if (!command(line.trim())) break;
                continue;
            }
            if (line.isBlank() && buffer.length() == 0) continue;
            buffer.append(line).append('\n');
            if (endsStatement(buffer)) {
                execute(buffer.toString());
                buffer.setLength(0);
            }
        }
        if (buffer.toString().isBlank() == false) execute(buffer.toString());
        session.close();
    }

    /** True when the buffer ends with ';' that is not inside a string literal. */
    private static boolean endsStatement(StringBuilder sb) {
        boolean inString = false;
        int last = -1;
        for (int i = 0; i < sb.length(); i++) {
            char c = sb.charAt(i);
            if (c == '\'') inString = !inString;
            else if (!inString && !Character.isWhitespace(c)) last = i;
        }
        return !inString && last >= 0 && sb.charAt(last) == ';';
    }

    private void execute(String sql) {
        long t0 = System.nanoTime();
        try {
            session.executeScript(sql, r -> out.println(ResultFormatter.format(r)));
            if (timer) out.printf("Time: %.2f ms%n", (System.nanoTime() - t0) / 1e6);
        } catch (SqlException e) {
            out.println("Error: " + e.getMessage());
        } catch (RuntimeException e) {
            out.println("Internal error: " + e);
        }
    }

    private boolean command(String line) {
        String[] p = line.split("\\s+", 2);
        try {
            switch (p[0]) {
                case ".quit":
                case ".exit":
                    return false;
                case ".help":
                    out.println(".tables              list tables\n.schema [table]      describe a table (or all)\n"
                            + ".stats               buffer pool statistics\n.checkpoint          flush pages and truncate the log\n"
                            + ".demo                load the demo e-commerce dataset\n.timer on|off      toggle timing output\n.quit                exit");
                    break;
                case ".tables":
                    out.println(ResultFormatter.format(session.execute("SHOW TABLES")));
                    break;
                case ".schema":
                    if (p.length > 1) {
                        out.println(ResultFormatter.format(session.execute("DESCRIBE " + p[1])));
                    } else {
                        for (String t : db.tables().keySet()) {
                            out.println(t);
                            out.println(ResultFormatter.format(session.execute("DESCRIBE " + t)));
                        }
                    }
                    break;
                case ".stats":
                    out.printf("buffer pool: %d/%d pages cached, %d hits, %d misses, %d evictions%n", db.bufferPool().cached(),
                            db.bufferPool().capacity(), db.bufferPool().hits(), db.bufferPool().misses(), db.bufferPool().evictions());
                    break;
                case ".checkpoint":
                    out.println(ResultFormatter.format(session.execute("CHECKPOINT")));
                    break;
                case ".demo":
                    out.println(DemoData.load(session));
                    break;
                case ".timer":
                    timer = p.length < 2 || p[1].equalsIgnoreCase("on");
                    out.println("timer " + (timer ? "on" : "off"));
                    break;
                default:
                    out.println("Unknown command: " + p[0] + " (try .help)");
            }
        } catch (SqlException e) {
            out.println("Error: " + e.getMessage());
        }
        return true;
    }
}

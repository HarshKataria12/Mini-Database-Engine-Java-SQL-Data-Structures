package com.harshkataria.minidb.studio;

import com.harshkataria.minidb.Database;
import com.harshkataria.minidb.QueryResult;
import com.harshkataria.minidb.Session;
import com.harshkataria.minidb.SqlException;
import com.harshkataria.minidb.catalog.IndexInfo;
import com.harshkataria.minidb.cli.DemoData;
import com.harshkataria.minidb.exec.Table;
import com.harshkataria.minidb.types.Column;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * MiniDB Studio: a small local web UI (SQL editor, schema browser, EXPLAIN viewer) served by the JDK's
 * built-in HTTP server. It binds to the loopback interface only and rejects cross-origin requests, since it
 * executes arbitrary SQL against the database.
 */
public final class StudioServer {
    private final Database db;
    private final int port;
    private final Session session;
    private HttpServer server;

    public StudioServer(Database db, int port) {
        this.db = db;
        this.port = port;
        this.session = db.session();
    }

    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        server.createContext("/", this::page);
        server.createContext("/api/schema", ex -> guarded(ex, "GET", this::schema));
        server.createContext("/api/query", ex -> guarded(ex, "POST", this::query));
        server.createContext("/api/demo", ex -> guarded(ex, "POST", this::demo));
        server.setExecutor(Executors.newFixedThreadPool(4));
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public void stop() {
        if (server != null) server.stop(0);
        session.close();
    }

    private interface Handler {
        Object handle(HttpExchange ex) throws IOException;
    }

    private void guarded(HttpExchange ex, String method, Handler h) throws IOException {
        try {
            if (!ex.getRequestMethod().equals(method)) {
                send(ex, 405, "text/plain", "Method not allowed");
                return;
            }
            String host = ex.getRequestHeaders().getFirst("Host");
            String origin = ex.getRequestHeaders().getFirst("Origin");
            boolean hostOk = host != null && (host.startsWith("127.0.0.1:") || host.startsWith("localhost:"));
            boolean originOk = origin == null || origin.equals("http://" + host);
            if (!hostOk || !originOk) {
                send(ex, 403, "text/plain", "Forbidden");
                return;
            }
            Object body;
            try {
                body = h.handle(ex);
            } catch (SqlException e) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("ok", false);
                err.put("error", e.getMessage());
                body = err;
            } catch (RuntimeException e) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("ok", false);
                err.put("error", "Internal error: " + e);
                body = err;
            }
            send(ex, 200, "application/json; charset=utf-8", Json.write(body));
        } finally {
            ex.close();
        }
    }

    private void page(HttpExchange ex) throws IOException {
        try {
            if (!ex.getRequestURI().getPath().equals("/")) {
                send(ex, 404, "text/plain", "Not found");
                return;
            }
            try (InputStream in = StudioServer.class.getResourceAsStream("/studio/index.html")) {
                if (in == null) {
                    send(ex, 500, "text/plain", "UI resource missing");
                    return;
                }
                send(ex, 200, "text/html; charset=utf-8", new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        } finally {
            ex.close();
        }
    }

    private static void send(HttpExchange ex, int status, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", type);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    // ------------------------------------------------------------------ API

    private Object query(HttpExchange ex) throws IOException {
        String sql = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        long t0 = System.nanoTime();
        List<Map<String, Object>> results = new ArrayList<>();
        synchronized (session) {
            for (QueryResult r : session.executeScript(sql)) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("columns", r.columns());
                m.put("rows", r.rows());
                m.put("message", r.message());
                results.add(m);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("results", results);
            out.put("ms", (System.nanoTime() - t0) / 1e6);
            out.put("inTransaction", session.inTransaction());
            return out;
        }
    }

    private Object schema(HttpExchange ex) {
        List<Object> tables = new ArrayList<>();
        synchronized (session) {
            for (Table t : db.tables().values()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", t.name());
                m.put("rows", t.rowCount());
                List<Object> cols = new ArrayList<>();
                for (Column c : t.columns()) {
                    Map<String, Object> cm = new LinkedHashMap<>();
                    cm.put("name", c.name());
                    cm.put("type", c.typeName());
                    cm.put("pk", c.primaryKey());
                    cols.add(cm);
                }
                m.put("columns", cols);
                List<Object> idx = new ArrayList<>();
                for (IndexInfo i : t.info().indexes()) idx.add(i.name() + " (" + i.column() + ")" + (i.unique() ? " unique" : ""));
                m.put("indexes", idx);
                tables.add(m);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("tables", tables);
        return out;
    }

    private Object demo(HttpExchange ex) {
        synchronized (session) {
            if (!db.tables().isEmpty()) throw new SqlException("Demo data can only be loaded into an empty database");
            String msg = DemoData.load(session);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("message", msg);
            return out;
        }
    }
}

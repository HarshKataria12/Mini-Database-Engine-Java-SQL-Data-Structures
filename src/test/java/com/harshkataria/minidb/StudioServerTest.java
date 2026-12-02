package com.harshkataria.minidb;

import com.harshkataria.minidb.studio.StudioServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class StudioServerTest {
    @TempDir
    Path dir;
    Database db;
    StudioServer server;
    HttpClient http = HttpClient.newHttpClient();
    String base;

    @BeforeEach
    void start() throws Exception {
        db = Database.open(dir.resolve("db"), Options.defaults().withSyncOnCommit(false));
        server = new StudioServer(db, 0);
        server.start();
        base = "http://127.0.0.1:" + server.port();
    }

    @AfterEach
    void stop() {
        server.stop();
        db.close();
    }

    private HttpResponse<String> post(String path, String body, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).POST(HttpRequest.BodyPublishers.ofString(body));
        for (int i = 0; i < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void servesThePage() throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base + "/")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("MiniDB Studio"));
        assertEquals(404, http.send(HttpRequest.newBuilder(URI.create(base + "/nope")).build(), HttpResponse.BodyHandlers.ofString()).statusCode());
    }

    @Test
    void runsQueriesAndReportsErrorsAsJson() throws Exception {
        HttpResponse<String> r = post("/api/query", "CREATE TABLE t (id INT PRIMARY KEY, s VARCHAR(20)); INSERT INTO t VALUES (1, 'a\"b'); SELECT * FROM t;");
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("\"ok\":true"), r.body());
        assertTrue(r.body().contains("[[1,\"a\\\"b\"]]"), "values must be JSON-escaped: " + r.body());
        String bad = post("/api/query", "SELEC 1").body();
        assertTrue(bad.contains("\"ok\":false") && bad.contains("Syntax error"), bad);
        String schema = http.send(HttpRequest.newBuilder(URI.create(base + "/api/schema")).build(), HttpResponse.BodyHandlers.ofString()).body();
        assertTrue(schema.contains("\"name\":\"t\"") && schema.contains("pk_t"), schema);
    }

    @Test
    void explainGoesThroughTheSameApi() throws Exception {
        post("/api/query", "CREATE TABLE t (id INT PRIMARY KEY)");
        String body = post("/api/query", "EXPLAIN SELECT * FROM t WHERE id = 1").body();
        assertTrue(body.contains("QUERY PLAN") && body.contains("IndexScan"), body);
    }

    @Test
    void loadsDemoDataOnlyIntoAnEmptyDatabase() throws Exception {
        assertTrue(post("/api/demo", "x").body().contains("\"ok\":true"));
        assertTrue(post("/api/demo", "x").body().contains("\"ok\":false"));
        assertEquals(200L, db.execute("SELECT COUNT(*) FROM customers").scalar());
    }

    @Test
    void rejectsCrossOriginRequests() throws Exception {
        HttpResponse<String> r = post("/api/query", "DROP TABLE t", "Origin", "http://evil.example");
        assertEquals(403, r.statusCode());
    }

    @Test
    void rejectsForeignHostHeaders() throws Exception {
        try (Socket sock = new Socket("127.0.0.1", server.port())) {
            OutputStream out = sock.getOutputStream();
            out.write(("POST /api/query HTTP/1.1\r\nHost: evil.example\r\nContent-Length: 8\r\nConnection: close\r\n\r\nSELECT 1").getBytes(StandardCharsets.UTF_8));
            out.flush();
            InputStream in = sock.getInputStream();
            String status = new String(in.readNBytes(15), StandardCharsets.UTF_8);
            assertTrue(status.startsWith("HTTP/1.1 403"), status);
        }
    }

    @Test
    void onlyAllowedMethods() throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base + "/api/query")).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(405, r.statusCode());
    }
}

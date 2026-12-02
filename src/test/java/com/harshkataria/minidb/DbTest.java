package com.harshkataria.minidb;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertThrows;

/** Base class: opens a fresh database in a temp directory for every test. */
abstract class DbTest {
    @TempDir
    Path dir;
    Database db;
    Session s;

    @BeforeEach
    void openDb() {
        db = Database.open(dir.resolve("db"), Options.defaults().withSyncOnCommit(false));
        s = db.session();
    }

    @AfterEach
    void closeDb() {
        if (db != null && db.isOpen()) db.close();
    }

    List<List<Object>> q(String sql) {
        return s.execute(sql).rows().stream().map(Arrays::asList).collect(Collectors.toList());
    }

    Object one(String sql) {
        return s.execute(sql).scalar();
    }

    SqlException fails(String sql) {
        return assertThrows(SqlException.class, () -> s.execute(sql));
    }

    static List<Object> row(Object... v) {
        return Arrays.asList(v);
    }

    String plan(String sql) {
        return s.execute("EXPLAIN " + sql).rows().stream().map(r -> (String) r[0]).collect(Collectors.joining("\n"));
    }
}

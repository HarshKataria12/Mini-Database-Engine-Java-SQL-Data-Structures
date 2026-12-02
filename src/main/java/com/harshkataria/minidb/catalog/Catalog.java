package com.harshkataria.minidb.catalog;

import com.harshkataria.minidb.types.Column;
import com.harshkataria.minidb.types.DataType;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The system catalog: table and index definitions, persisted in a small text file that is replaced
 * atomically (write temp file, then rename), so a crash never leaves a half-written catalog.
 */
public final class Catalog {
    private final Path file;
    private final Map<String, TableInfo> tables = new TreeMap<>();

    public Catalog(Path file) {
        this.file = file;
        if (Files.exists(file)) load();
    }

    public Map<String, TableInfo> tables() { return tables; }

    public TableInfo table(String name) { return tables.get(name); }

    public IndexInfo findIndex(String indexName) {
        for (TableInfo t : tables.values()) {
            for (IndexInfo i : t.indexes()) {
                if (i.name().equals(indexName)) return i;
            }
        }
        return null;
    }

    private void load() {
        try {
            TableInfo current = null;
            String name = null;
            List<Column> cols = new ArrayList<>();
            List<IndexInfo> idx = new ArrayList<>();
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                String[] p = line.split(" ");
                switch (p[0]) {
                    case "TABLE":
                        name = p[1];
                        cols = new ArrayList<>();
                        idx = new ArrayList<>();
                        break;
                    case "COLUMN":
                        cols.add(new Column(p[1], DataType.valueOf(p[2]), Integer.parseInt(p[3]),
                                p[4].equals("1"), p[5].equals("1")));
                        break;
                    case "INDEX":
                        idx.add(new IndexInfo(p[1], name, p[2], p[3].equals("1")));
                        break;
                    case "END":
                        current = new TableInfo(name, cols);
                        current.indexes().addAll(idx);
                        tables.put(name, current);
                        break;
                    default:
                        throw new IllegalStateException("Corrupt catalog line: " + line);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public void save() {
        StringBuilder sb = new StringBuilder();
        for (TableInfo t : tables.values()) {
            sb.append("TABLE ").append(t.name()).append('\n');
            for (Column c : t.columns()) {
                sb.append("COLUMN ").append(c.name()).append(' ').append(c.type()).append(' ').append(c.length())
                        .append(' ').append(c.notNull() ? 1 : 0).append(' ').append(c.primaryKey() ? 1 : 0).append('\n');
            }
            for (IndexInfo i : t.indexes()) {
                sb.append("INDEX ").append(i.name()).append(' ').append(i.column()).append(' ')
                        .append(i.unique() ? 1 : 0).append('\n');
            }
            sb.append("END\n");
        }
        try {
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}

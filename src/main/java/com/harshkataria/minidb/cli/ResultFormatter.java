package com.harshkataria.minidb.cli;

import com.harshkataria.minidb.QueryResult;
import com.harshkataria.minidb.types.Values;

import java.util.ArrayList;
import java.util.List;

/** Renders query results as an aligned ASCII table. */
public final class ResultFormatter {
    private static final int MAX_CELL = 60;

    private ResultFormatter() {}

    public static String format(QueryResult r) {
        if (!r.isQuery()) return r.message();
        List<String> cols = r.columns();
        int n = cols.size();
        List<String[]> cells = new ArrayList<>();
        int[] width = new int[n];
        boolean[] numeric = new boolean[n];
        java.util.Arrays.fill(numeric, true);
        boolean planOnly = n == 1 && cols.get(0).equals("QUERY PLAN");
        for (int i = 0; i < n; i++) width[i] = cols.get(i).length();
        for (Object[] row : r.rows()) {
            String[] s = new String[n];
            for (int i = 0; i < n; i++) {
                Object v = row[i];
                String t = Values.format(v);
                if (!planOnly && t.length() > MAX_CELL) t = t.substring(0, MAX_CELL - 1) + "…";
                s[i] = t;
                width[i] = Math.max(width[i], t.length());
                if (v != null && !(v instanceof Number)) numeric[i] = false;
            }
            cells.add(s);
        }
        StringBuilder sb = new StringBuilder();
        if (planOnly) {
            sb.append("QUERY PLAN\n");
            for (String[] c : cells) sb.append(c[0]).append('\n');
            return sb.toString().stripTrailing();
        }
        StringBuilder sep = new StringBuilder("+");
        for (int w : width) sep.append("-".repeat(w + 2)).append('+');
        sb.append(sep).append('\n').append('|');
        for (int i = 0; i < n; i++) sb.append(' ').append(pad(cols.get(i), width[i], false)).append(" |");
        sb.append('\n').append(sep).append('\n');
        for (String[] row : cells) {
            sb.append('|');
            for (int i = 0; i < n; i++) sb.append(' ').append(pad(row[i], width[i], numeric[i])).append(" |");
            sb.append('\n');
        }
        sb.append(sep).append('\n').append('(').append(cells.size()).append(cells.size() == 1 ? " row)" : " rows)");
        return sb.toString();
    }

    private static String pad(String s, int w, boolean right) {
        String fill = " ".repeat(Math.max(0, w - s.length()));
        return right ? fill + s : s + fill;
    }
}

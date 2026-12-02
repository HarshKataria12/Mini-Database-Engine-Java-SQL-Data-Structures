package com.harshkataria.minidb.sql;

import com.harshkataria.minidb.SqlException;

import java.util.ArrayList;
import java.util.List;

/** Converts SQL text into tokens. Supports -- and block comments, 'strings' with '' escapes, "quoted idents". */
public final class Lexer {

    public enum Type { IDENT, QIDENT, NUMBER, STRING, SYMBOL, EOF }

    public record Token(Type type, String text, int pos) {
        public boolean isKeyword(String kw) {
            return type == Type.IDENT && text.equalsIgnoreCase(kw);
        }

        public boolean isSymbol(String s) {
            return type == Type.SYMBOL && text.equals(s);
        }

        @Override
        public String toString() {
            return type == Type.EOF ? "end of input" : "'" + text + "'";
        }
    }

    private Lexer() {}

    public static List<Token> tokenize(String sql) {
        List<Token> out = new ArrayList<>();
        int i = 0, n = sql.length();
        while (i < n) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
            } else if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                while (i < n && sql.charAt(i) != '\n') i++;
            } else if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                int end = sql.indexOf("*/", i + 2);
                if (end < 0) throw new SqlException("Unterminated comment at position " + i);
                i = end + 2;
            } else if (Character.isLetter(c) || c == '_') {
                int s = i;
                while (i < n && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_')) i++;
                out.add(new Token(Type.IDENT, sql.substring(s, i), s));
            } else if (Character.isDigit(c) || (c == '.' && i + 1 < n && Character.isDigit(sql.charAt(i + 1)))) {
                int s = i;
                boolean seenDot = false, seenExp = false;
                while (i < n) {
                    char d = sql.charAt(i);
                    if (Character.isDigit(d)) {
                        i++;
                    } else if (d == '.' && !seenDot && !seenExp) {
                        seenDot = true;
                        i++;
                    } else if ((d == 'e' || d == 'E') && !seenExp && i + 1 < n
                            && (Character.isDigit(sql.charAt(i + 1))
                            || ((sql.charAt(i + 1) == '+' || sql.charAt(i + 1) == '-') && i + 2 < n && Character.isDigit(sql.charAt(i + 2))))) {
                        seenExp = true;
                        i += 2;
                    } else {
                        break;
                    }
                }
                out.add(new Token(Type.NUMBER, sql.substring(s, i), s));
            } else if (c == '\'') {
                int s = i++;
                StringBuilder sb = new StringBuilder();
                while (true) {
                    if (i >= n) throw new SqlException("Unterminated string literal at position " + s);
                    char d = sql.charAt(i++);
                    if (d == '\'') {
                        if (i < n && sql.charAt(i) == '\'') {
                            sb.append('\'');
                            i++;
                        } else {
                            break;
                        }
                    } else {
                        sb.append(d);
                    }
                }
                out.add(new Token(Type.STRING, sb.toString(), s));
            } else if (c == '"') {
                int s = i++;
                int e = sql.indexOf('"', i);
                if (e < 0) throw new SqlException("Unterminated quoted identifier at position " + s);
                out.add(new Token(Type.QIDENT, sql.substring(i, e), s));
                i = e + 1;
            } else {
                String two = i + 1 < n ? sql.substring(i, i + 2) : "";
                if (two.equals("<=") || two.equals(">=") || two.equals("<>") || two.equals("!=") || two.equals("||")) {
                    out.add(new Token(Type.SYMBOL, two, i));
                    i += 2;
                } else if ("(),.;*+-/%=<>".indexOf(c) >= 0) {
                    out.add(new Token(Type.SYMBOL, String.valueOf(c), i));
                    i++;
                } else {
                    throw new SqlException("Unexpected character '" + c + "' at position " + i);
                }
            }
        }
        out.add(new Token(Type.EOF, "", n));
        return out;
    }
}

package com.useanalyse.core.json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tiny JSON reader/writer so the plugin ships without Jackson. The plugin
 * only writes its own flat event objects and reads a handful of fields off
 * small API responses, so a full data-binding library is dead weight (and
 * ~2 MB of jar plus its class-loading cost at enable).
 *
 * <p>Parsed values are {@code Map<String,Object>} (insertion ordered),
 * {@code List<Object>}, {@code String}, {@code Double}, {@code Boolean} or
 * {@code null}.</p>
 */
public final class Json {
    private Json() {}

    // ── Writing ─────────────────────────────────────────────────────────

    /** Appends {@code value} as a JSON string literal (with quotes), or {@code null}. */
    public static void string(StringBuilder sb, String value) {
        if (value == null) {
            sb.append("null");
            return;
        }
        sb.append('"');
        for (int i = 0, n = value.length(); i < n; i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    // Control chars must be escaped. U+2028/2029 are valid JSON but
                    // break some JS tooling; escaping them costs nothing.
                    if (c < 0x20 || c == '\u2028' || c == '\u2029') {
                        sb.append("\\u");
                        String hex = Integer.toHexString(c);
                        for (int p = hex.length(); p < 4; p++) sb.append('0');
                        sb.append(hex);
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    /** Appends a finite number; NaN and infinities (not valid JSON) become {@code null}. */
    public static void number(StringBuilder sb, double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            sb.append("null");
        } else if (value == Math.rint(value) && Math.abs(value) < 1e15) {
            sb.append((long) value);
        } else {
            sb.append(value);
        }
    }

    /** Appends any supported value: String, Number, Boolean, Map, Iterable or null. */
    public static void value(StringBuilder sb, Object value) {
        if (value == null) sb.append("null");
        else if (value instanceof String s) string(sb, s);
        else if (value instanceof Boolean b) sb.append(b.booleanValue());
        else if (value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte) sb.append(((Number) value).longValue());
        else if (value instanceof Number n) number(sb, n.doubleValue());
        else if (value instanceof Map<?, ?> m) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                string(sb, String.valueOf(e.getKey()));
                sb.append(':');
                value(sb, e.getValue());
            }
            sb.append('}');
        } else if (value instanceof Iterable<?> it) {
            sb.append('[');
            boolean first = true;
            for (Object o : it) {
                if (!first) sb.append(',');
                first = false;
                value(sb, o);
            }
            sb.append(']');
        } else string(sb, value.toString());
    }

    /**
     * Helper for writing one object's fields, skipping nulls (the server
     * treats absent and null the same, and absent is smaller on the wire).
     */
    public static final class Obj {
        private final StringBuilder sb;
        private boolean first = true;

        public Obj(StringBuilder sb) {
            this.sb = sb;
            sb.append('{');
        }

        private void key(String k) {
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(k).append("\":");
        }

        public Obj str(String k, String v) {
            if (v != null) { key(k); string(sb, v); }
            return this;
        }

        public Obj num(String k, Double v) {
            if (v != null) { key(k); number(sb, v); }
            return this;
        }

        public Obj num(String k, Long v) {
            if (v != null) { key(k); sb.append(v.longValue()); }
            return this;
        }

        public Obj bool(String k, Boolean v) {
            if (v != null) { key(k); sb.append(v.booleanValue()); }
            return this;
        }

        public Obj any(String k, Object v) {
            if (v != null) { key(k); value(sb, v); }
            return this;
        }

        /** Starts a nested value under {@code k}; the caller writes it directly to the builder. */
        public StringBuilder raw(String k) {
            key(k);
            return sb;
        }

        public void end() {
            sb.append('}');
        }
    }

    // ── Reading ─────────────────────────────────────────────────────────

    /** Parses a JSON document. Throws {@link IllegalArgumentException} on malformed input. */
    public static Object parse(String text) {
        Parser p = new Parser(text);
        p.ws();
        Object v = p.value(0);
        p.ws();
        if (p.i != p.s.length()) throw p.error("trailing data");
        return v;
    }

    /** {@code root.a.b} style lookup through nested objects; null when any step is missing. */
    public static Object path(Object root, String... keys) {
        Object cur = root;
        for (String k : keys) {
            if (!(cur instanceof Map<?, ?> m)) return null;
            cur = m.get(k);
        }
        return cur;
    }

    public static String str(Object node, String key) {
        Object v = path(node, key);
        if (v == null) return null;
        if (v instanceof String s) return s;
        if (v instanceof Double d) {
            StringBuilder sb = new StringBuilder();
            number(sb, d);
            return sb.toString();
        }
        return String.valueOf(v);
    }

    public static double num(Object node, String key, double fallback) {
        Object v = path(node, key);
        if (v instanceof Double d) return d;
        if (v instanceof String s) {
            try { return Double.parseDouble(s); } catch (NumberFormatException ignored) { return fallback; }
        }
        return fallback;
    }

    @SuppressWarnings("unchecked")
    public static List<Object> list(Object node, String key) {
        Object v = path(node, key);
        return v instanceof List<?> l ? (List<Object>) l : List.of();
    }

    private static final class Parser {
        private static final int MAX_DEPTH = 64;
        final String s;
        int i;

        Parser(String s) {
            this.s = s;
        }

        IllegalArgumentException error(String what) {
            return new IllegalArgumentException("Invalid JSON at " + i + ": " + what);
        }

        void ws() {
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == ' ' || c == '\n' || c == '\r' || c == '\t') i++;
                else break;
            }
        }

        Object value(int depth) {
            if (depth > MAX_DEPTH) throw error("too deep");
            if (i >= s.length()) throw error("unexpected end");
            char c = s.charAt(i);
            return switch (c) {
                case '{' -> object(depth);
                case '[' -> array(depth);
                case '"' -> string();
                case 't' -> literal("true", Boolean.TRUE);
                case 'f' -> literal("false", Boolean.FALSE);
                case 'n' -> literal("null", null);
                default -> {
                    if (c == '-' || (c >= '0' && c <= '9')) yield number();
                    throw error("unexpected '" + c + "'");
                }
            };
        }

        Object literal(String word, Object v) {
            if (!s.startsWith(word, i)) throw error("expected " + word);
            i += word.length();
            return v;
        }

        Map<String, Object> object(int depth) {
            Map<String, Object> out = new LinkedHashMap<>();
            i++; // {
            ws();
            if (i < s.length() && s.charAt(i) == '}') { i++; return out; }
            while (true) {
                ws();
                if (i >= s.length() || s.charAt(i) != '"') throw error("expected key");
                String k = string();
                ws();
                if (i >= s.length() || s.charAt(i) != ':') throw error("expected ':'");
                i++;
                ws();
                out.put(k, value(depth + 1));
                ws();
                if (i >= s.length()) throw error("unterminated object");
                char c = s.charAt(i++);
                if (c == '}') return out;
                if (c != ',') throw error("expected ',' or '}'");
            }
        }

        List<Object> array(int depth) {
            List<Object> out = new ArrayList<>();
            i++; // [
            ws();
            if (i < s.length() && s.charAt(i) == ']') { i++; return out; }
            while (true) {
                ws();
                out.add(value(depth + 1));
                ws();
                if (i >= s.length()) throw error("unterminated array");
                char c = s.charAt(i++);
                if (c == ']') return out;
                if (c != ',') throw error("expected ',' or ']'");
            }
        }

        String string() {
            i++; // opening quote
            StringBuilder sb = null;
            int start = i;
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == '"') {
                    String out = sb == null ? s.substring(start, i) : sb.append(s, start, i).toString();
                    i++;
                    return out;
                }
                if (c == '\\') {
                    if (sb == null) sb = new StringBuilder();
                    sb.append(s, start, i);
                    i++;
                    if (i >= s.length()) break;
                    char e = s.charAt(i++);
                    switch (e) {
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case '/' -> sb.append('/');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (i + 4 > s.length()) throw error("bad unicode escape");
                            try {
                                sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                            } catch (NumberFormatException ex) {
                                throw error("bad unicode escape");
                            }
                            i += 4;
                        }
                        default -> throw error("bad escape");
                    }
                    start = i;
                    continue;
                }
                i++;
            }
            throw error("unterminated string");
        }

        Double number() {
            int start = i;
            if (s.charAt(i) == '-') i++;
            while (i < s.length()) {
                char c = s.charAt(i);
                if ((c >= '0' && c <= '9') || c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') i++;
                else break;
            }
            try {
                return Double.parseDouble(s.substring(start, i));
            } catch (NumberFormatException e) {
                throw error("bad number");
            }
        }
    }
}

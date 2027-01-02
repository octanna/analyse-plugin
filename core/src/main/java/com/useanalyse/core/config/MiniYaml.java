package com.useanalyse.core.config;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Reader for the small YAML subset Analyse's config.yml uses: block
 * mappings nested by indentation, plain/single-quoted/double-quoted scalars
 * and {@code #} comments. Sequences, anchors and flow collections are not
 * needed by any key the plugin reads, so those lines are skipped rather
 * than failing the whole file. Replaces a bundled SnakeYAML (~330 KB).
 *
 * <p>Values come back as {@code String} or nested {@code Map}; callers
 * convert types (the loader already did, since SnakeYAML's typing was
 * inconsistent across quoted/unquoted values).</p>
 */
public final class MiniYaml {
    private MiniYaml() {}

    public static Map<String, Object> parse(String text) {
        Map<String, Object> root = new LinkedHashMap<>();
        // Stack of (indent, map) for the current nesting path.
        Deque<Object[]> stack = new ArrayDeque<>();
        stack.push(new Object[]{-1, root});
        String pendingKey = null;
        int pendingIndent = -1;
        Map<String, Object> pendingParent = null;

        // Some Windows editors start a UTF-8 file with a byte-order mark.
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        String[] lines = text.split("\r?\n", -1);
        for (String rawLine : lines) {
            String line = stripComment(rawLine);
            if (line.isBlank()) continue;
            if (line.startsWith("---") || line.startsWith("...")) continue;
            int indent = 0;
            while (indent < line.length() && line.charAt(indent) == ' ') indent++;
            String body = line.substring(indent).stripTrailing();
            if (body.startsWith("- ") || body.equals("-")) continue; // sequences: unused

            // A key with no inline value opened a nested map: attach it once
            // we see a deeper line.
            if (pendingKey != null) {
                if (indent > pendingIndent) {
                    Map<String, Object> child = new LinkedHashMap<>();
                    pendingParent.put(pendingKey, child);
                    stack.push(new Object[]{pendingIndent, child});
                } else {
                    pendingParent.put(pendingKey, "");
                }
                pendingKey = null;
            }
            while (stack.size() > 1 && (int) stack.peek()[0] >= indent) stack.pop();
            @SuppressWarnings("unchecked")
            Map<String, Object> parent = (Map<String, Object>) stack.peek()[1];

            int colon = keyColon(body);
            if (colon < 0) continue;
            String key = unquote(body.substring(0, colon).trim());
            String rest = body.substring(colon + 1).trim();
            if (rest.isEmpty()) {
                pendingKey = key;
                pendingIndent = indent;
                pendingParent = parent;
            } else {
                parent.put(key, scalar(rest));
            }
        }
        if (pendingKey != null) pendingParent.put(pendingKey, "");
        return root;
    }

    /** Index of the ':' that ends a mapping key (followed by space or end), skipping quoted keys. */
    private static int keyColon(String body) {
        int i = 0;
        if (!body.isEmpty() && (body.charAt(0) == '"' || body.charAt(0) == '\'')) {
            char q = body.charAt(0);
            i = 1;
            while (i < body.length() && body.charAt(i) != q) i++;
        }
        for (; i < body.length(); i++) {
            if (body.charAt(i) == ':' && (i + 1 == body.length() || body.charAt(i + 1) == ' ' || body.charAt(i + 1) == '\t')) {
                return i;
            }
        }
        return -1;
    }

    /** Drops a trailing {@code # comment} that is outside quotes. */
    static String stripComment(String line) {
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quote != 0) {
                if (c == '\\' && quote == '"') { i++; continue; }
                if (c == quote) quote = 0;
            } else if (c == '"' || c == '\'') {
                // Quotes only open a scalar at its start (after ": " or at line start).
                if (i == 0 || line.charAt(i - 1) == ' ') quote = c;
            } else if (c == '#' && (i == 0 || line.charAt(i - 1) == ' ' || line.charAt(i - 1) == '\t')) {
                return line.substring(0, i);
            }
        }
        return line;
    }

    static Object scalar(String raw) {
        String v = raw.trim();
        if (v.equals("~") || v.equalsIgnoreCase("null")) return "";
        return unquote(v);
    }

    static String unquote(String v) {
        if (v.length() >= 2 && v.charAt(0) == '\'' && v.charAt(v.length() - 1) == '\'') {
            return v.substring(1, v.length() - 1).replace("''", "'");
        }
        if (v.length() >= 2 && v.charAt(0) == '"' && v.charAt(v.length() - 1) == '"') {
            String s = v.substring(1, v.length() - 1);
            if (s.indexOf('\\') < 0) return s;
            StringBuilder sb = new StringBuilder(s.length());
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c != '\\' || i + 1 == s.length()) { sb.append(c); continue; }
                char e = s.charAt(++i);
                switch (e) {
                    case 'n' -> sb.append('\n');
                    case 't' -> sb.append('\t');
                    case 'r' -> sb.append('\r');
                    case '0' -> sb.append('\0');
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '/' -> sb.append('/');
                    case 'u' -> {
                        if (i + 4 < s.length()) {
                            try {
                                sb.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                                i += 4;
                            } catch (NumberFormatException ex) {
                                sb.append("\\u");
                            }
                        } else {
                            sb.append("\\u");
                        }
                    }
                    default -> sb.append('\\').append(e);
                }
            }
            return sb.toString();
        }
        return v;
    }
}

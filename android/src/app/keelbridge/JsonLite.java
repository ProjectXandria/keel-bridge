package app.keelbridge;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal JSON reader/writer for the Lane A security modules.
 *
 * Pure Java (no Android, no org.json) so the logic classes compile
 * and run on a plain JVM harness. org.json exists on-device but not
 * on the desktop JDK, and these modules must stay testable off-device
 * (same pattern as OwnerMessages). The coordinator may swap this for
 * org.json at integration time; nothing outside this package depends
 * on the shapes here.
 *
 * Parsed values: Map&lt;String,Object&gt; (LinkedHashMap, order kept),
 * List&lt;Object&gt;, String, Double, Boolean, null. The parser is
 * strict enough to reject corrupt files (callers fail closed) and
 * caps input size and nesting depth so a hostile or truncated file
 * cannot blow the stack.
 */
final class JsonLite {
    private JsonLite() {}

    static final int MAX_INPUT_CHARS = 1_000_000;
    static final int MAX_DEPTH = 32;

    // ---------------- writing ----------------

    static String esc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.toString();
    }

    static String quote(String s) { return "\"" + esc(s) + "\""; }

    /** Serialize a parsed-value tree (Map/List/String/Number/Boolean/null). */
    static String write(Object v) {
        StringBuilder sb = new StringBuilder();
        writeInto(sb, v);
        return sb.toString();
    }

    private static void writeInto(StringBuilder sb, Object v) {
        if (v == null) { sb.append("null"); return; }
        if (v instanceof String) { sb.append(quote((String) v)); return; }
        if (v instanceof Boolean) { sb.append(v); return; }
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            if (d == Math.rint(d) && Math.abs(d) < 9.0e15) {
                sb.append(Long.toString((long) d));
            } else {
                sb.append(Double.toString(d));
            }
            return;
        }
        if (v instanceof Map) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
                if (!first) sb.append(',');
                first = false;
                sb.append(quote(String.valueOf(e.getKey()))).append(':');
                writeInto(sb, e.getValue());
            }
            sb.append('}');
            return;
        }
        if (v instanceof List) {
            sb.append('[');
            boolean first = true;
            for (Object o : (List<?>) v) {
                if (!first) sb.append(',');
                first = false;
                writeInto(sb, o);
            }
            sb.append(']');
            return;
        }
        sb.append(quote(String.valueOf(v)));
    }

    // ---------------- reading ----------------

    /** Parse or throw IllegalArgumentException on any malformation. */
    static Object parse(String text) {
        if (text == null) throw new IllegalArgumentException("null json");
        if (text.length() > MAX_INPUT_CHARS) {
            throw new IllegalArgumentException("json too large");
        }
        Parser p = new Parser(text);
        p.ws();
        Object v = p.value(0);
        p.ws();
        if (!p.atEnd()) throw new IllegalArgumentException("trailing data");
        return v;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> parseObject(String text) {
        Object v = parse(text);
        if (!(v instanceof Map)) throw new IllegalArgumentException("not an object");
        return (Map<String, Object>) v;
    }

    private static final class Parser {
        private final String s;
        private int i;
        Parser(String s) { this.s = s; }
        boolean atEnd() { return i >= s.length(); }
        void ws() {
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') i++;
                else break;
            }
        }
        private char peek() {
            if (atEnd()) throw new IllegalArgumentException("unexpected end");
            return s.charAt(i);
        }
        private void expect(char c) {
            if (atEnd() || s.charAt(i) != c) {
                throw new IllegalArgumentException("expected " + c + " at " + i);
            }
            i++;
        }
        Object value(int depth) {
            if (depth > MAX_DEPTH) throw new IllegalArgumentException("too deep");
            ws();
            char c = peek();
            switch (c) {
                case '{': return object(depth);
                case '[': return array(depth);
                case '"': return string();
                case 't': literal("true"); return Boolean.TRUE;
                case 'f': literal("false"); return Boolean.FALSE;
                case 'n': literal("null"); return null;
                default: return number();
            }
        }
        private void literal(String lit) {
            if (!s.startsWith(lit, i)) {
                throw new IllegalArgumentException("bad literal at " + i);
            }
            i += lit.length();
        }
        private Map<String, Object> object(int depth) {
            expect('{');
            Map<String, Object> out = new LinkedHashMap<>();
            ws();
            if (!atEnd() && s.charAt(i) == '}') { i++; return out; }
            while (true) {
                ws();
                String key = string();
                ws();
                expect(':');
                out.put(key, value(depth + 1));
                ws();
                char c = peek();
                if (c == ',') { i++; continue; }
                if (c == '}') { i++; return out; }
                throw new IllegalArgumentException("expected , or } at " + i);
            }
        }
        private List<Object> array(int depth) {
            expect('[');
            List<Object> out = new ArrayList<>();
            ws();
            if (!atEnd() && s.charAt(i) == ']') { i++; return out; }
            while (true) {
                out.add(value(depth + 1));
                ws();
                char c = peek();
                if (c == ',') { i++; continue; }
                if (c == ']') { i++; return out; }
                throw new IllegalArgumentException("expected , or ] at " + i);
            }
        }
        private String string() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (true) {
                if (atEnd()) throw new IllegalArgumentException("unterminated string");
                char c = s.charAt(i++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (atEnd()) throw new IllegalArgumentException("bad escape");
                    char e = s.charAt(i++);
                    switch (e) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            if (i + 4 > s.length()) {
                                throw new IllegalArgumentException("bad \\u escape");
                            }
                            try {
                                sb.append((char) Integer.parseInt(
                                        s.substring(i, i + 4), 16));
                            } catch (NumberFormatException nfe) {
                                throw new IllegalArgumentException("bad \\u escape");
                            }
                            i += 4;
                            break;
                        default:
                            throw new IllegalArgumentException("bad escape \\" + e);
                    }
                } else {
                    if (c < 0x20) {
                        throw new IllegalArgumentException("control char in string");
                    }
                    sb.append(c);
                }
            }
        }
        private Double number() {
            int start = i;
            if (!atEnd() && s.charAt(i) == '-') i++;
            while (!atEnd() && "0123456789.eE+-".indexOf(s.charAt(i)) >= 0) i++;
            if (start == i) {
                throw new IllegalArgumentException("bad value at " + i);
            }
            try {
                return Double.parseDouble(s.substring(start, i));
            } catch (NumberFormatException nfe) {
                throw new IllegalArgumentException("bad number at " + start);
            }
        }
    }

    // ---------------- typed accessors (null-safe) ----------------

    static String str(Map<String, Object> m, String key) {
        Object v = m == null ? null : m.get(key);
        return v instanceof String ? (String) v : null;
    }

    static boolean bool(Map<String, Object> m, String key, boolean dflt) {
        Object v = m == null ? null : m.get(key);
        return v instanceof Boolean ? (Boolean) v : dflt;
    }

    static long lng(Map<String, Object> m, String key, long dflt) {
        Object v = m == null ? null : m.get(key);
        return v instanceof Number ? ((Number) v).longValue() : dflt;
    }

    @SuppressWarnings("unchecked")
    static List<Object> list(Map<String, Object> m, String key) {
        Object v = m == null ? null : m.get(key);
        return v instanceof List ? (List<Object>) v : null;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> obj(Map<String, Object> m, String key) {
        Object v = m == null ? null : m.get(key);
        return v instanceof Map ? (Map<String, Object>) v : null;
    }

    // ---------------- file helpers (OwnerMessages pattern) ----------------

    /** Read whole file as UTF-8, or null if missing/unreadable. */
    static String readFile(File f) {
        if (f == null || !f.isFile()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(f.length(), MAX_INPUT_CHARS + 1)];
            int off = 0;
            int n;
            while (off < buf.length
                    && (n = in.read(buf, off, buf.length - off)) >= 0) {
                off += n;
            }
            return new String(buf, 0, off, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    /** Atomic-ish write: temp file + rename, direct rewrite fallback. */
    static boolean writeFileAtomic(File f, String content) {
        if (f == null) return false;
        try {
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            File tmp = new File(parent, f.getName() + ".tmp");
            try (OutputStream os = new FileOutputStream(tmp)) {
                os.write(bytes);
            }
            if (!tmp.renameTo(f)) {
                try (OutputStream os = new FileOutputStream(f)) {
                    os.write(bytes);
                }
                tmp.delete();
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}

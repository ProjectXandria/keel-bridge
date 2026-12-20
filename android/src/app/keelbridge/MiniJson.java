package app.keelbridge;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal JSON writer/parser for Lane B logic classes.
 *
 * Why not org.json: it ships with Android but not the plain JVM, and the
 * lane contract requires logic classes to be JVM-testable with no
 * android.jar stubs. This covers exactly what BlackBox / TaskCheckpoint /
 * RecoveryMode emit and read back: objects, arrays, strings, integers,
 * booleans, null. Numbers without '.'/'e' parse as Long, others Double.
 * Package-private on purpose: not a general JSON library for the bridge.
 */
final class MiniJson {
    private MiniJson() {}

    // ---------- writing ----------

    static String esc(String s) {
        if (s == null) return "null";
        StringBuilder b = new StringBuilder(s.length() + 2);
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                case '\b': b.append("\\b"); break;
                case '\f': b.append("\\f"); break;
                default:
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        return b.append('"').toString();
    }

    /** Ordered object builder: keys emitted in insertion order (canonical). */
    static final class Obj {
        private final StringBuilder b = new StringBuilder("{");
        private boolean first = true;
        private Obj raw(String k, String v) {
            if (!first) b.append(',');
            first = false;
            b.append(esc(k)).append(':').append(v);
            return this;
        }
        Obj str(String k, String v) { return raw(k, v == null ? "null" : esc(v)); }
        Obj num(String k, long v) { return raw(k, Long.toString(v)); }
        Obj bool(String k, boolean v) { return raw(k, v ? "true" : "false"); }
        Obj nul(String k) { return raw(k, "null"); }
        /** v must already be valid JSON (object/array/number literal). */
        Obj json(String k, String v) { return raw(k, v == null ? "null" : v); }
        @Override public String toString() { return b + "}"; }
    }

    // ---------- parsing ----------

    static Object parse(String s) {
        Parser p = new Parser(s);
        Object v = p.value();
        p.ws();
        if (p.i != p.n) throw new IllegalArgumentException("trailing data at " + p.i);
        return v;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> parseObj(String s) {
        Object v = parse(s);
        if (!(v instanceof Map)) throw new IllegalArgumentException("not a JSON object");
        return (Map<String, Object>) v;
    }

    static String str(Map<String, Object> m, String k, String dflt) {
        Object v = m.get(k);
        return v instanceof String ? (String) v : dflt;
    }

    static long lng(Map<String, Object> m, String k, long dflt) {
        Object v = m.get(k);
        return v instanceof Number ? ((Number) v).longValue() : dflt;
    }

    private static final class Parser {
        final String s; final int n; int i;
        Parser(String s) { this.s = s == null ? "" : s; this.n = this.s.length(); }
        void ws() { while (i < n && s.charAt(i) <= ' ') i++; }
        char peek() {
            ws();
            if (i >= n) throw new IllegalArgumentException("unexpected end of JSON");
            return s.charAt(i);
        }
        Object value() {
            char c = peek();
            switch (c) {
                case '{': return object();
                case '[': return array();
                case '"': return string();
                case 't': expect("true"); return Boolean.TRUE;
                case 'f': expect("false"); return Boolean.FALSE;
                case 'n': expect("null"); return null;
                default: return number();
            }
        }
        void expect(String lit) {
            if (!s.startsWith(lit, i)) throw new IllegalArgumentException("bad literal at " + i);
            i += lit.length();
        }
        Map<String, Object> object() {
            Map<String, Object> m = new LinkedHashMap<>();
            i++; // {
            if (peek() == '}') { i++; return m; }
            while (true) {
                String k = string();
                if (peek() != ':') throw new IllegalArgumentException("expected ':' at " + i);
                i++;
                m.put(k, value());
                char c = peek();
                if (c == '}') { i++; return m; }
                if (c != ',') throw new IllegalArgumentException("expected ',' at " + i);
                i++;
            }
        }
        List<Object> array() {
            List<Object> a = new ArrayList<>();
            i++; // [
            if (peek() == ']') { i++; return a; }
            while (true) {
                a.add(value());
                char c = peek();
                if (c == ']') { i++; return a; }
                if (c != ',') throw new IllegalArgumentException("expected ',' at " + i);
                i++;
            }
        }
        String string() {
            if (peek() != '"') throw new IllegalArgumentException("expected string at " + i);
            i++;
            StringBuilder b = new StringBuilder();
            while (i < n) {
                char c = s.charAt(i++);
                if (c == '"') return b.toString();
                if (c == '\\') {
                    if (i >= n) break;
                    char e = s.charAt(i++);
                    switch (e) {
                        case '"': b.append('"'); break;
                        case '\\': b.append('\\'); break;
                        case '/': b.append('/'); break;
                        case 'b': b.append('\b'); break;
                        case 'f': b.append('\f'); break;
                        case 'n': b.append('\n'); break;
                        case 'r': b.append('\r'); break;
                        case 't': b.append('\t'); break;
                        case 'u':
                            if (i + 4 > n) throw new IllegalArgumentException("bad \\u escape");
                            b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                            i += 4;
                            break;
                        default: throw new IllegalArgumentException("bad escape \\" + e);
                    }
                } else b.append(c);
            }
            throw new IllegalArgumentException("unterminated string");
        }
        Number number() {
            int start = i;
            while (i < n && "-+0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
            if (start == i) throw new IllegalArgumentException("bad value at " + i);
            String t = s.substring(start, i);
            try {
                if (t.indexOf('.') < 0 && t.indexOf('e') < 0 && t.indexOf('E') < 0)
                    return Long.parseLong(t);
                return Double.parseDouble(t);
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("bad number: " + t);
            }
        }
    }
}

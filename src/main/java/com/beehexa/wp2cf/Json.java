package com.beehexa.wp2cf;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal JSON reader/writer (the JDK has none). Objects are LinkedHashMap (insertion order, like PHP arrays),
 * arrays are ArrayList, numbers Long or Double. The writer reproduces PHP's json_encode output byte for byte for the
 * flags the PHP edition uses, so files written by both editions are identical:
 * pretty = JSON_PRETTY_PRINT (4 spaces), always JSON_UNESCAPED_SLASHES; unicode = JSON_UNESCAPED_UNICODE.
 * As in PHP, an empty map is written as [] and a map whose keys are "0".."n-1" as a list.
 */
public final class Json {
    private Json() {}

    // ---------- writer ----------
    public static String encode(Object v) { return encode(v, false, true); }
    public static String pretty(Object v) { return encode(v, true, true); }

    public static String encode(Object v, boolean pretty, boolean unicode) {
        StringBuilder sb = new StringBuilder();
        write(sb, v, pretty, unicode, 0);
        return sb.toString();
    }
    /** Without JSON_UNESCAPED_SLASHES: "/" written as "\/" (only used for console output). */
    public static String encodeEscSlashes(Object v, boolean pretty, boolean unicode) {
        String s = encode(v, pretty, unicode);
        StringBuilder o = new StringBuilder();
        boolean inStr = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inStr && c == '\\') { o.append(c).append(s.charAt(++i)); continue; }
            if (c == '"') inStr = !inStr;
            if (inStr && c == '/') o.append('\\');
            o.append(c);
        }
        return o.toString();
    }

    private static void indent(StringBuilder sb, int n) { for (int i = 0; i < n; i++) sb.append("    "); }

    @SuppressWarnings("unchecked")
    private static void write(StringBuilder sb, Object v, boolean pretty, boolean unicode, int depth) {
        if (v == null) sb.append("null");
        else if (v instanceof String s) str(sb, s, unicode);
        else if (v instanceof Boolean b) sb.append(b ? "true" : "false");
        else if (v instanceof Double || v instanceof Float) sb.append(num(((Number) v).doubleValue()));
        else if (v instanceof Number n) sb.append(n.longValue());
        else if (v instanceof Map<?, ?> m) {
            if (m.isEmpty()) { sb.append("[]"); return; }
            if (isList(m)) { write(sb, new ArrayList<>(m.values()), pretty, unicode, depth); return; }
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                if (pretty) { sb.append('\n'); indent(sb, depth + 1); }
                str(sb, String.valueOf(e.getKey()), unicode);
                sb.append(pretty ? ": " : ":");
                write(sb, e.getValue(), pretty, unicode, depth + 1);
            }
            if (pretty) { sb.append('\n'); indent(sb, depth); }
            sb.append('}');
        } else if (v instanceof Iterable<?> it) {
            List<Object> l = new ArrayList<>();
            it.forEach(l::add);
            if (l.isEmpty()) { sb.append("[]"); return; }
            sb.append('[');
            for (int i = 0; i < l.size(); i++) {
                if (i > 0) sb.append(',');
                if (pretty) { sb.append('\n'); indent(sb, depth + 1); }
                write(sb, l.get(i), pretty, unicode, depth + 1);
            }
            if (pretty) { sb.append('\n'); indent(sb, depth); }
            sb.append(']');
        } else if (v instanceof Object[] arr) write(sb, List.of(arr), pretty, unicode, depth);
        else str(sb, v.toString(), unicode);
    }

    private static boolean isList(Map<?, ?> m) {
        int i = 0;
        for (Object k : m.keySet()) if (!String.valueOf(k).equals(String.valueOf(i++))) return false;
        return true;
    }

    /** PHP json_encode of a float (serialize_precision = -1, no JSON_PRESERVE_ZERO_FRACTION): shortest round-trip
     *  digits, integral values without ".0", exponent form (1.0e+20, 1.5e-7) when the decimal point is more than 17
     *  places right or 4 places left of the first digit (php_gcvt). */
    static String num(double d) {
        if (Double.isNaN(d) || Double.isInfinite(d)) return "0";
        if (d == 0) return (1 / d < 0) ? "-0" : "0";
        BigDecimal b = new BigDecimal(Double.toString(Math.abs(d))).stripTrailingZeros();
        String digits = b.unscaledValue().toString();
        int decpt = digits.length() - b.scale(); // value = 0.DIGITS x 10^decpt
        String sign = d < 0 ? "-" : "";
        if (decpt < -3 || decpt > 17) {
            String mant = digits.charAt(0) + "." + (digits.length() > 1 ? digits.substring(1) : "0");
            int e = decpt - 1;
            return sign + mant + "e" + (e < 0 ? "-" : "+") + Math.abs(e);
        }
        if (decpt <= 0) return sign + "0." + "0".repeat(-decpt) + digits;
        if (decpt >= digits.length()) return sign + digits + "0".repeat(decpt - digits.length());
        return sign + digits.substring(0, decpt) + "." + digits.substring(decpt);
    }

    private static void str(StringBuilder sb, String s, boolean unicode) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20 || (c >= 0x80 && !unicode) || c == ' ' || c == ' ')
                        sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        sb.append('"');
    }

    // ---------- reader ----------
    public static Object parse(String s) {
        Reader r = new Reader(s);
        r.ws();
        Object v = r.value();
        r.ws();
        if (r.i != s.length()) throw new IllegalArgumentException("trailing data at " + r.i);
        return v;
    }

    /** Like PHP json_decode: null when the text is not valid JSON. */
    public static Object tryParse(String s) {
        try { return parse(s); } catch (RuntimeException e) { return null; }
    }

    private static final class Reader {
        final String s;
        int i;
        Reader(String s) { this.s = s; }
        void ws() { while (i < s.length() && " \t\n\r".indexOf(s.charAt(i)) >= 0) i++; }
        Object value() {
            if (i >= s.length()) throw new IllegalArgumentException("eof");
            char c = s.charAt(i);
            if (c == '{') {
                i++;
                Map<String, Object> m = new LinkedHashMap<>();
                ws();
                if (s.charAt(i) == '}') { i++; return m; }
                while (true) {
                    ws();
                    String k = string();
                    ws();
                    expect(':');
                    ws();
                    m.put(k, value());
                    ws();
                    if (s.charAt(i) == ',') { i++; continue; }
                    expect('}');
                    return m;
                }
            }
            if (c == '[') {
                i++;
                List<Object> l = new ArrayList<>();
                ws();
                if (s.charAt(i) == ']') { i++; return l; }
                while (true) {
                    ws();
                    l.add(value());
                    ws();
                    if (s.charAt(i) == ',') { i++; continue; }
                    expect(']');
                    return l;
                }
            }
            if (c == '"') return string();
            if (s.startsWith("true", i)) { i += 4; return Boolean.TRUE; }
            if (s.startsWith("false", i)) { i += 5; return Boolean.FALSE; }
            if (s.startsWith("null", i)) { i += 4; return null; }
            int st = i;
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
            String n = s.substring(st, i);
            if (n.isEmpty()) throw new IllegalArgumentException("bad value at " + st);
            if (n.contains(".") || n.contains("e") || n.contains("E")) return Double.parseDouble(n);
            try { return Long.parseLong(n); } catch (NumberFormatException e) { return Double.parseDouble(n); }
        }
        void expect(char c) {
            if (i >= s.length() || s.charAt(i) != c) throw new IllegalArgumentException("expected " + c + " at " + i);
            i++;
        }
        String string() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (true) {
                char c = s.charAt(i++);
                if (c == '"') return sb.toString();
                if (c != '\\') { sb.append(c); continue; }
                char e = s.charAt(i++);
                switch (e) {
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'u' -> { sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16)); i += 4; }
                    default -> sb.append(e);
                }
            }
        }
    }
}

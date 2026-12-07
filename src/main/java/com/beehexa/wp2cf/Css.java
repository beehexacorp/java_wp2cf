package com.beehexa.wp2cf;

import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The small CSS selector subset wp2cf uses (type, *, #id, .class, [attr], [attr=|~=|^=|$=|*=||= value], descendant and
 * child combinators, selector lists), matched the way PHP's Dom (Lexbor) does in an HTML document — not the way jsoup
 * does: attribute values are case-sensitive except for the HTML 4 list of enumerated attributes (rel, type, ...), and
 * class and id selectors are case-insensitive only in quirks mode (no doctype). Unsupported syntax throws, so the
 * callers return "no match" like PHP's qsa() wrapper that catches the exception.
 */
final class Css {
    private Css() {}

    /** Selectors Level 4 / HTML: attributes whose values match ASCII case-insensitively in HTML documents. */
    private static final Set<String> CI_ATTRS = Set.of("accept", "accept-charset", "align", "alink", "axis", "bgcolor", "charset", "checked",
            "clear", "codetype", "color", "compact", "declare", "defer", "dir", "direction", "disabled", "enctype", "face", "frame", "hreflang",
            "http-equiv", "lang", "language", "link", "media", "method", "multiple", "nohref", "noresize", "noshade", "nowrap", "readonly",
            "rel", "rev", "rules", "scope", "scrolling", "selected", "shape", "target", "text", "type", "valign", "valuetype", "vlink");

    record Attr(String name, String op, String value, Boolean ci) {}
    record Compound(String tag, List<String> ids, List<String> classes, List<Attr> attrs) {}
    /** compounds[i] joined to compounds[i+1] by combinators[i] (' ' or '>'). */
    record Complex(List<Compound> compounds, List<Character> combinators) {}

    private static final Map<String, List<Complex>> CACHE = new ConcurrentHashMap<>();

    static List<Complex> parse(String sel) {
        return CACHE.computeIfAbsent(sel, s -> new P(s).list());
    }

    private static final class P {
        final String s; int i;
        P(String s) { this.s = s; }
        RuntimeException err() { return new IllegalArgumentException("unsupported selector: " + s); }
        void ws() { while (i < s.length() && " \t\n\r\f".indexOf(s.charAt(i)) >= 0) i++; }
        boolean nameChar(char c) { return Character.isLetterOrDigit(c) || c == '-' || c == '_' || c > 0x7f; }
        String ident() {
            int st = i;
            while (i < s.length() && (nameChar(s.charAt(i)) || s.charAt(i) == '\\')) { if (s.charAt(i) == '\\') i++; i++; }
            if (st == i) throw err();
            return s.substring(st, i).replace("\\", "");
        }
        List<Complex> list() {
            List<Complex> out = new ArrayList<>();
            while (true) {
                ws();
                out.add(complex());
                ws();
                if (i >= s.length()) return out;
                if (s.charAt(i) != ',') throw err();
                i++;
            }
        }
        Complex complex() {
            List<Compound> cs = new ArrayList<>();
            List<Character> comb = new ArrayList<>();
            cs.add(compound());
            while (true) {
                int st = i;
                ws();
                if (i >= s.length() || s.charAt(i) == ',') { i = i >= s.length() ? i : i; return new Complex(cs, comb); }
                char c = s.charAt(i);
                if (c == '>') { i++; ws(); comb.add('>'); }
                else if (c == '+' || c == '~') throw err();
                else if (i > st) comb.add(' ');
                else throw err();
                cs.add(compound());
            }
        }
        Compound compound() {
            String tag = null;
            List<String> ids = new ArrayList<>(), cls = new ArrayList<>();
            List<Attr> attrs = new ArrayList<>();
            if (i < s.length() && s.charAt(i) == '*') { i++; tag = "*"; }
            else if (i < s.length() && nameChar(s.charAt(i))) tag = ident().toLowerCase(Locale.ROOT);
            boolean any = tag != null;
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == '#') { i++; ids.add(ident()); }
                else if (c == '.') { i++; cls.add(ident()); }
                else if (c == '[') { i++; attrs.add(attr()); }
                else if (c == ':') throw err();
                else break;
                any = true;
            }
            if (!any) throw err();
            return new Compound(tag, ids, cls, attrs);
        }
        Attr attr() {
            ws();
            String name = ident().toLowerCase(Locale.ROOT);
            ws();
            if (i < s.length() && s.charAt(i) == ']') { i++; return new Attr(name, null, null, null); }
            String op;
            if (s.startsWith("=", i)) { op = "="; i++; }
            else if (i + 1 < s.length() && s.charAt(i + 1) == '=' && "~|^$*".indexOf(s.charAt(i)) >= 0) { op = s.substring(i, i + 2); i += 2; }
            else throw err();
            ws();
            String v;
            if (i < s.length() && (s.charAt(i) == '"' || s.charAt(i) == '\'')) {
                char q = s.charAt(i++);
                StringBuilder sb = new StringBuilder();
                while (i < s.length() && s.charAt(i) != q) { if (s.charAt(i) == '\\' && i + 1 < s.length()) i++; sb.append(s.charAt(i++)); }
                if (i >= s.length()) throw err();
                i++;
                v = sb.toString();
            } else v = ident();
            ws();
            Boolean ci = null;
            if (i < s.length() && (s.charAt(i) == 'i' || s.charAt(i) == 'I')) { ci = true; i++; ws(); }
            else if (i < s.length() && (s.charAt(i) == 's' || s.charAt(i) == 'S')) { ci = false; i++; ws(); }
            if (i >= s.length() || s.charAt(i) != ']') throw err();
            i++;
            return new Attr(name, op, v, ci);
        }
    }

    static boolean quirks(Element e) {
        Document d = e.ownerDocument();
        return d != null && d.quirksMode() == Document.QuirksMode.quirks;
    }

    static boolean matches(Element e, String sel) {
        boolean q = quirks(e);
        for (Complex c : parse(sel)) if (matchComplex(e, c, c.compounds().size() - 1, q)) return true;
        return false;
    }

    private static boolean matchComplex(Element e, Complex c, int k, boolean q) {
        if (!matchCompound(e, c.compounds().get(k), q)) return false;
        if (k == 0) return true;
        char comb = c.combinators().get(k - 1);
        if (comb == '>') { Element p = e.parent(); return p != null && !(p instanceof Document) && matchComplex(p, c, k - 1, q); }
        for (Element p = e.parent(); p != null && !(p instanceof Document); p = p.parent()) if (matchComplex(p, c, k - 1, q)) return true;
        return false;
    }

    private static boolean eqAscii(String a, String b, boolean ci) { return ci ? a.equalsIgnoreCase(b) && asciiLower(a).equals(asciiLower(b)) : a.equals(b); }
    private static String asciiLower(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) { char c = s.charAt(i); sb.append(c >= 'A' && c <= 'Z' ? (char) (c + 32) : c); }
        return sb.toString();
    }

    private static boolean matchCompound(Element e, Compound c, boolean q) {
        if (c.tag() != null && !c.tag().equals("*") && !asciiLower(e.tagName()).equals(c.tag())) return false;
        for (String id : c.ids()) { String v = e.hasAttr("id") ? e.attr("id") : null; if (v == null || !eqAscii(v, id, q)) return false; }
        if (!c.classes().isEmpty()) {
            if (!e.hasAttr("class")) return false;
            String[] have = e.attr("class").split("[ \t\n\f\r]+");
            for (String want : c.classes()) {
                boolean found = false;
                for (String h : have) if (!h.isEmpty() && eqAscii(h, want, q)) { found = true; break; }
                if (!found) return false;
            }
        }
        for (Attr a : c.attrs()) {
            if (!e.hasAttr(a.name())) return false;
            if (a.op() == null) continue;
            String v = e.attr(a.name()), w = a.value();
            boolean ci = a.ci() != null ? a.ci() : CI_ATTRS.contains(a.name());
            if (ci) { v = asciiLower(v); w = asciiLower(w); }
            boolean ok = switch (a.op()) {
                case "=" -> v.equals(w);
                case "^=" -> !w.isEmpty() && v.startsWith(w);
                case "$=" -> !w.isEmpty() && v.endsWith(w);
                case "*=" -> !w.isEmpty() && v.contains(w);
                case "|=" -> v.equals(w) || v.startsWith(w + "-");
                case "~=" -> !w.isEmpty() && !w.matches(".*[ \t\n\f\r].*") && Arrays.asList(v.split("[ \t\n\f\r]+")).contains(w);
                default -> false;
            };
            if (!ok) return false;
        }
        return true;
    }

    /** querySelectorAll: descendants of root in document order (template contents excluded), matched against the whole tree. */
    static List<Element> select(Element root, String sel) {
        parse(sel); // throws on unsupported syntax
        List<Element> out = new ArrayList<>();
        Deque<Element> stack = new ArrayDeque<>();
        List<Element> kids = root.children();
        if (root.tagName().equals("template")) return out;
        for (int i = kids.size() - 1; i >= 0; i--) stack.push(kids.get(i));
        while (!stack.isEmpty()) {
            Element e = stack.pop();
            if (matches(e, sel)) out.add(e);
            if (e.tagName().equals("template")) continue;
            List<Element> ch = e.children();
            for (int i = ch.size() - 1; i >= 0; i--) stack.push(ch.get(i));
        }
        return out;
    }
}

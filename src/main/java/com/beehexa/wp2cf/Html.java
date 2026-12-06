package com.beehexa.wp2cf;

import org.jsoup.Jsoup;
import org.jsoup.nodes.*;
import org.jsoup.parser.ParseSettings;
import org.jsoup.parser.Parser;
import org.jsoup.select.Selector;

import java.util.*;
import java.util.regex.Matcher;

/**
 * HTML parsing and serialization. Parsing uses jsoup; serialization is our own implementation of the WHATWG
 * "serializing HTML fragments" algorithm, so outerHTML/innerHTML match what PHP 8.4's Dom\HTMLDocument writes
 * (jsoup's own writer differs: boolean attributes, SVG self-closing tags, attribute escaping).
 * Template contents are treated like the DOM does: not searchable, not part of textContent or children.
 */
public final class Html {
    private Html() {}

    private static final Set<String> VOID = Set.of("area", "base", "basefont", "bgsound", "br", "col", "embed", "frame", "hr", "img",
            "input", "keygen", "link", "meta", "param", "source", "track", "wbr");
    private static final Set<String> RAW = Set.of("style", "script", "xmp", "iframe", "noembed", "noframes", "plaintext");
    private static final Map<String, String> SVG_ATTR = new HashMap<>();
    static {
        for (String a : ("attributeName attributeType baseFrequency baseProfile calcMode clipPathUnits diffuseConstant edgeMode filterUnits "
                + "glyphRef gradientTransform gradientUnits kernelMatrix kernelUnitLength keyPoints keySplines keyTimes lengthAdjust "
                + "limitingConeAngle markerHeight markerUnits markerWidth maskContentUnits maskUnits numOctaves pathLength "
                + "patternContentUnits patternTransform patternUnits pointsAtX pointsAtY pointsAtZ preserveAlpha preserveAspectRatio "
                + "primitiveUnits refX refY repeatCount repeatDur requiredExtensions requiredFeatures specularConstant specularExponent "
                + "spreadMethod startOffset stdDeviation stitchTiles surfaceScale systemLanguage tableValues targetX targetY textLength "
                + "viewBox viewTarget xChannelSelector yChannelSelector zoomAndPan").split(" "))
            SVG_ATTR.put(a.toLowerCase(Locale.ROOT), a);
    }
    private static final String NS_HTML = "http://www.w3.org/1999/xhtml";

    /** Parse a whole document (like Dom\HTMLDocument::createFromString). */
    public static Document parse(String html) {
        Document d = Jsoup.parse(html, "", Parser.htmlParser().settings(new ParseSettings(false, true)));
        d.outputSettings().prettyPrint(false);
        for (Element e : d.getAllElements()) normalizeAttrs(e);
        // the HTML5 tree builder appends whitespace after </html> to <body>; jsoup drops it
        Matcher m = Util.rx("(?i)</html\\s*>(\\s+)$").matcher(html);
        if (m.find() && d.body() != null) {
            Node last = d.body().childNodeSize() > 0 ? d.body().childNode(d.body().childNodeSize() - 1) : null;
            if (last instanceof TextNode t) t.text(t.getWholeText() + m.group(1));
            else d.body().appendChild(new TextNode(m.group(1)));
        }
        return d;
    }

    /** HTML attribute names are lowercased by the tokenizer; in SVG/MathML a fixed list gets its camelCase back. */
    private static void normalizeAttrs(Element e) {
        Attributes at = e.attributes();
        if (at.size() == 0) return;
        boolean foreign = !NS_HTML.equals(e.tag().namespace());
        boolean svg = "http://www.w3.org/2000/svg".equals(e.tag().namespace());
        boolean math = "http://www.w3.org/1998/Math/MathML".equals(e.tag().namespace());
        List<String[]> kv = new ArrayList<>();
        boolean changed = false;
        for (Attribute a : at) {
            String k = a.getKey(), n = k.toLowerCase(Locale.ROOT);
            if (foreign && svg && SVG_ATTR.containsKey(n)) n = SVG_ATTR.get(n);
            if (foreign && math && n.equals("definitionurl")) n = "definitionURL";
            if (!n.equals(k)) changed = true;
            kv.add(new String[]{n, a.getValue()});
        }
        if (!changed) return;
        for (String[] x : kv) at.remove(x[0]);
        for (Attribute a : new ArrayList<>(at.asList())) at.remove(a.getKey());
        Set<String> seen = new HashSet<>();
        for (String[] x : kv) if (seen.add(x[0])) at.put(x[0], x[1]);
    }

    /** dom('<body>' . html) */
    public static Document fragmentDoc(String html) { return parse("<body>" + html); }

    // ---------- serialization ----------
    public static String outer(Node n) {
        StringBuilder sb = new StringBuilder();
        write(sb, n);
        return sb.toString();
    }
    public static String inner(Element e) {
        StringBuilder sb = new StringBuilder();
        for (Node c : e.childNodes()) write(sb, c);
        return sb.toString();
    }

    private static void write(StringBuilder sb, Node n) {
        if (n instanceof Element e) {
            String tag = e.tagName();
            sb.append('<').append(tag);
            for (Attribute a : e.attributes()) {
                sb.append(' ').append(a.getKey()).append("=\"");
                escAttr(sb, a.getValue());
                sb.append('"');
            }
            sb.append('>');
            if (VOID.contains(tag) && NS_HTML.equals(e.tag().namespace())) return;
            for (Node c : e.childNodes()) write(sb, c);
            sb.append("</").append(tag).append('>');
        } else if (n instanceof DataNode d) {
            sb.append(d.getWholeData());
        } else if (n instanceof TextNode t) {
            Node p = t.parent();
            if (p instanceof Element pe && RAW.contains(pe.tagName()) && NS_HTML.equals(pe.tag().namespace())) sb.append(t.getWholeText());
            else escText(sb, t.getWholeText());
        } else if (n instanceof Comment c) {
            sb.append("<!--").append(c.getData()).append("-->");
        } else if (n instanceof DocumentType dt) {
            sb.append("<!DOCTYPE ").append(dt.name()).append('>');
        } else if (n instanceof XmlDeclaration x) {
            sb.append("<?").append(x.name()).append(' ').append(x.getWholeDeclaration()).append('>');
        } else if (n instanceof Document doc) {
            for (Node c : doc.childNodes()) write(sb, c);
        }
    }

    private static void escAttr(StringBuilder sb, String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '"' -> sb.append("&quot;");
                case ' ' -> sb.append("&nbsp;");
                default -> sb.append(c);
            }
        }
    }
    private static void escText(StringBuilder sb, String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case ' ' -> sb.append("&nbsp;");
                default -> sb.append(c);
            }
        }
    }

    // ---------- DOM helpers ----------
    static boolean inTemplate(Element e) {
        for (Element p = e.parent(); p != null; p = p.parent()) if (p.tagName().equals("template") && NS_HTML.equals(p.tag().namespace())) return true;
        return false;
    }
    /** Element children (empty for <template>, whose content is a separate fragment in the DOM). */
    public static List<Element> kids(Element e) {
        if (e.tagName().equals("template")) return List.of();
        return new ArrayList<>(e.children());
    }
    public static List<Element> qsa(Node root, String sel) {
        try {
            Element r = root instanceof Element e ? e : null;
            if (r == null) return List.of();
            List<Element> o = new ArrayList<>();
            for (Element e : Selector.select(sel, r)) if (e != r && !inTemplate(e)) o.add(e);
            return o;
        } catch (RuntimeException ex) { return List.of(); }
    }
    public static Element qs(Node root, String sel) { List<Element> l = qsa(root, sel); return l.isEmpty() ? null : l.get(0); }
    public static boolean matches(Element e, String sel) { try { return e.is(sel); } catch (RuntimeException ex) { return false; } }
    public static Element closest(Element e, String sel) {
        for (Element p = e; p != null; p = p.parent()) if (!(p instanceof Document) && matches(p, sel)) return p;
        return null;
    }
    /** DOM getAttribute: null when absent. */
    public static String attr(Element e, String k) { return e != null && e.hasAttr(k) ? e.attr(k) : null; }
    public static String attrOr(Element e, String k) { String v = attr(e, k); return v == null ? "" : v; }

    /** DOM textContent (script/style text included, comments and template contents not). */
    public static String textContent(Node n) {
        StringBuilder sb = new StringBuilder();
        text(sb, n);
        return sb.toString();
    }
    private static void text(StringBuilder sb, Node n) {
        if (n instanceof DataNode d) sb.append(d.getWholeData());
        else if (n instanceof TextNode t) sb.append(t.getWholeText());
        else if (n instanceof Element e) { if (e.tagName().equals("template")) return; for (Node c : e.childNodes()) text(sb, c); }
        else if (n instanceof Document d) for (Node c : d.childNodes()) text(sb, c);
    }
    /** Concatenated direct text children. */
    public static String ownText(Element e) {
        StringBuilder sb = new StringBuilder();
        if (e.tagName().equals("template")) return "";
        for (Node c : e.childNodes()) {
            if (c instanceof DataNode d) sb.append(d.getWholeData());
            else if (c instanceof TextNode t) sb.append(t.getWholeText());
        }
        return sb.toString();
    }

    public static String escHtml(String s) { return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"); }

    /** PHP html_entity_decode() (ENT_QUOTES | ENT_HTML401): named + numeric references ending in ';'. */
    public static String decodeEntities(String s) {
        if (s.indexOf('&') < 0) return s;
        return Util.replace(Util.rx("&(#[0-9]+|#[xX][0-9a-fA-F]+|[A-Za-z][A-Za-z0-9]*);"), s, m -> {
            String n = m.group(1);
            if (n.startsWith("#")) {
                try {
                    int cp = n.length() > 1 && (n.charAt(1) == 'x' || n.charAt(1) == 'X') ? Integer.parseInt(n.substring(2), 16) : Integer.parseInt(n.substring(1));
                    if (cp <= 0 || cp > 0x10FFFF || (cp >= 0xD800 && cp <= 0xDFFF)) return m.group();
                    return new String(Character.toChars(cp));
                } catch (NumberFormatException e) { return m.group(); }
            }
            if (n.equals("apos")) return m.group();
            String v = Entities.getByName(n);
            return v == null || v.isEmpty() ? m.group() : v;
        });
    }
}

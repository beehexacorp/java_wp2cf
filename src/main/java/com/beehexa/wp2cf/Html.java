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
        // HTML5 input stream preprocessing: CRLF and lone CR become LF (jsoup keeps them inside raw text)
        if (html.indexOf('\r') >= 0) html = html.replace("\r\n", "\n").replace('\r', '\n');
        Document d = Jsoup.parse(html, "", Parser.htmlParser().settings(new ParseSettings(false, true)));
        d.outputSettings().prettyPrint(false);
        for (Element e : d.getAllElements()) normalizeAttrs(e);
        headNoscriptScriptingOff(d);
        fixHtmlWhitespace(d);
        if (hasLoneSurrogate(html)) fixSurrogates(d);
        // the HTML5 tree builder appends whitespace after </html> to <body>; jsoup drops it
        Matcher m = Util.rx("(?i)</html\\s*>(\\s+)$").matcher(html);
        if (m.find() && d.body() != null) {
            Node last = d.body().childNodeSize() > 0 ? d.body().childNode(d.body().childNodeSize() - 1) : null;
            if (last instanceof TextNode t) t.text(t.getWholeText() + m.group(1));
            else d.body().appendChild(new TextNode(m.group(1)));
        }
        return d;
    }

    /** Whitespace before <head> is dropped by the HTML5 tree builder; text after </body> goes into <body>. */
    private static void fixHtmlWhitespace(Document d) {
        Element html = d.children().isEmpty() ? null : d.child(0), head = d.head(), body = d.body();
        if (html == null || head == null || body == null || head.parent() != html || body.parent() != html) return;
        for (Node n : new ArrayList<>(html.childNodes())) {
            if (n == head) break;
            if (n instanceof TextNode t && t.isBlank()) t.remove();
        }
        boolean after = false;
        for (Node n : new ArrayList<>(html.childNodes())) {
            if (n == body) { after = true; continue; }
            if (after && n instanceof TextNode t) { t.remove(); body.appendChild(t); }
        }
    }

    private static final Set<String> NOSCRIPT_HEAD_OK = Set.of("basefont", "bgsound", "link", "meta", "noframes", "style");
    private static final Set<String> HEAD_OK = Set.of("base", "basefont", "bgsound", "link", "meta", "title", "noscript", "noframes", "style", "script", "template");

    /**
     * PHP's parser runs with scripting OFF: inside a {@code <noscript>} in {@code <head>} only link/meta/style (and
     * whitespace, comments) are allowed; anything else closes the noscript and is reprocessed "in head" — an element
     * that does not belong in head ends the head, and it and everything after it land in {@code <body>}. jsoup keeps
     * such content inside the noscript, so the tree is rearranged the way the HTML5 algorithm builds it.
     */
    private static void headNoscriptScriptingOff(Document d) {
        Element head = d.head(), body = d.body();
        if (head == null || body == null) return;
        Element ns = null;
        for (Element c : head.children()) if (c.tagName().equals("noscript")) { ns = c; break; }
        if (ns == null) return;
        List<Node> rest = new ArrayList<>(); // nodes processed "in head" after the noscript was closed
        boolean broke = false;
        for (Node n : new ArrayList<>(ns.childNodes())) {
            if (!broke) {
                if (n instanceof Comment) continue;
                if (n instanceof Element e && NOSCRIPT_HEAD_OK.contains(e.tagName())) continue;
                if (n instanceof TextNode t) {
                    String txt = t.getWholeText();
                    int k = 0;
                    while (k < txt.length() && " \t\n\f\r".indexOf(txt.charAt(k)) >= 0) k++;
                    if (k == txt.length()) continue;
                    if (k > 0) { t.text(txt.substring(0, k)); TextNode r = new TextNode(txt.substring(k)); t.after(r); n = r; }
                }
                broke = true;
            }
            rest.add(n);
        }
        if (!broke) return;
        for (Node n = ns.nextSibling(); n != null; n = n.nextSibling()) rest.add(n);
        // whitespace jsoup kept between </head> and <body> belongs to the body once the head was closed early
        for (Node n = head.nextSibling(); n != null && n != body; n = n.nextSibling()) rest.add(n);
        Node anchor = ns; // head-valid nodes stay in head after the noscript until the first one that ends the head
        List<Node> toBody = new ArrayList<>();
        boolean inBody = false;
        for (Node n : rest) {
            if (!inBody) {
                boolean ok = n instanceof Comment || (n instanceof Element e && HEAD_OK.contains(e.tagName()))
                        || (n instanceof TextNode t && t.isBlank() && !t.getWholeText().contains("\u00a0"));
                if (ok) { n.remove(); anchor.after(n); anchor = n; continue; }
                inBody = true;
            }
            toBody.add(n);
        }
        for (Node n : toBody) n.remove();
        if (!toBody.isEmpty()) body.prependChildren(toBody);
    }

    private static boolean hasLoneSurrogate(String html) { return html.contains("&#") ; }
    /** A numeric reference to a surrogate (&#xD800;) is U+FFFD in HTML5; jsoup keeps a lone UTF-16 surrogate. */
    private static void fixSurrogates(Document d) {
        for (Element e : d.getAllElements()) {
            for (Attribute a : e.attributes()) { String v = a.getValue(), f = noLone(v); if (!f.equals(v)) a.setValue(f); }
            for (Node c : e.childNodes()) {
                if (c instanceof TextNode t) { String v = t.getWholeText(), f = noLone(v); if (!f.equals(v)) t.text(f); }
            }
        }
    }
    private static String noLone(String s) {
        StringBuilder sb = null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean lone = Character.isHighSurrogate(c) ? !(i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1)))
                    : Character.isLowSurrogate(c) && !(i > 0 && Character.isHighSurrogate(s.charAt(i - 1)));
            if (lone && sb == null) { sb = new StringBuilder(s.substring(0, i)); }
            if (sb != null) sb.append(lone ? '\uFFFD' : c);
        }
        return sb == null ? s : sb.toString();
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

    /** The 252 HTML 4.01 named character references (get_html_translation_table(HTML_ENTITIES, ENT_HTML401)). */
    private static final Map<String, String> HTML401 = new HashMap<>();
    static {
        String t = "quot=22 amp=26 lt=3c gt=3e nbsp=a0 iexcl=a1 cent=a2 pound=a3 curren=a4 yen=a5 brvbar=a6 sect=a7 uml=a8 copy=a9 " +
            "ordf=aa laquo=ab not=ac shy=ad reg=ae macr=af deg=b0 plusmn=b1 sup2=b2 sup3=b3 acute=b4 micro=b5 para=b6 " +
            "middot=b7 cedil=b8 sup1=b9 ordm=ba raquo=bb frac14=bc frac12=bd frac34=be iquest=bf Agrave=c0 Aacute=c1 " +
            "Acirc=c2 Atilde=c3 Auml=c4 Aring=c5 AElig=c6 Ccedil=c7 Egrave=c8 Eacute=c9 Ecirc=ca Euml=cb Igrave=cc " +
            "Iacute=cd Icirc=ce Iuml=cf ETH=d0 Ntilde=d1 Ograve=d2 Oacute=d3 Ocirc=d4 Otilde=d5 Ouml=d6 times=d7 Oslash=d8 " +
            "Ugrave=d9 Uacute=da Ucirc=db Uuml=dc Yacute=dd THORN=de szlig=df agrave=e0 aacute=e1 acirc=e2 atilde=e3 " +
            "auml=e4 aring=e5 aelig=e6 ccedil=e7 egrave=e8 eacute=e9 ecirc=ea euml=eb igrave=ec iacute=ed icirc=ee iuml=ef " +
            "eth=f0 ntilde=f1 ograve=f2 oacute=f3 ocirc=f4 otilde=f5 ouml=f6 divide=f7 oslash=f8 ugrave=f9 uacute=fa " +
            "ucirc=fb uuml=fc yacute=fd thorn=fe yuml=ff OElig=152 oelig=153 Scaron=160 scaron=161 Yuml=178 fnof=192 " +
            "circ=2c6 tilde=2dc Alpha=391 Beta=392 Gamma=393 Delta=394 Epsilon=395 Zeta=396 Eta=397 Theta=398 Iota=399 " +
            "Kappa=39a Lambda=39b Mu=39c Nu=39d Xi=39e Omicron=39f Pi=3a0 Rho=3a1 Sigma=3a3 Tau=3a4 Upsilon=3a5 Phi=3a6 " +
            "Chi=3a7 Psi=3a8 Omega=3a9 alpha=3b1 beta=3b2 gamma=3b3 delta=3b4 epsilon=3b5 zeta=3b6 eta=3b7 theta=3b8 " +
            "iota=3b9 kappa=3ba lambda=3bb mu=3bc nu=3bd xi=3be omicron=3bf pi=3c0 rho=3c1 sigmaf=3c2 sigma=3c3 tau=3c4 " +
            "upsilon=3c5 phi=3c6 chi=3c7 psi=3c8 omega=3c9 thetasym=3d1 upsih=3d2 piv=3d6 ensp=2002 emsp=2003 thinsp=2009 " +
            "zwnj=200c zwj=200d lrm=200e rlm=200f ndash=2013 mdash=2014 lsquo=2018 rsquo=2019 sbquo=201a ldquo=201c " +
            "rdquo=201d bdquo=201e dagger=2020 Dagger=2021 bull=2022 hellip=2026 permil=2030 prime=2032 Prime=2033 " +
            "lsaquo=2039 rsaquo=203a oline=203e frasl=2044 euro=20ac image=2111 weierp=2118 real=211c trade=2122 " +
            "alefsym=2135 larr=2190 uarr=2191 rarr=2192 darr=2193 harr=2194 crarr=21b5 lArr=21d0 uArr=21d1 rArr=21d2 " +
            "dArr=21d3 hArr=21d4 forall=2200 part=2202 exist=2203 empty=2205 nabla=2207 isin=2208 notin=2209 ni=220b " +
            "prod=220f sum=2211 minus=2212 lowast=2217 radic=221a prop=221d infin=221e ang=2220 and=2227 or=2228 cap=2229 " +
            "cup=222a int=222b there4=2234 sim=223c cong=2245 asymp=2248 ne=2260 equiv=2261 le=2264 ge=2265 sub=2282 " +
            "sup=2283 nsub=2284 sube=2286 supe=2287 oplus=2295 otimes=2297 perp=22a5 sdot=22c5 lceil=2308 rceil=2309 " +
            "lfloor=230a rfloor=230b lang=2329 rang=232a loz=25ca spades=2660 clubs=2663 hearts=2665 diams=2666 ";
        for (String kv : t.trim().split(" ")) { int i = kv.indexOf('='); HTML401.put(kv.substring(0, i), new String(Character.toChars(Integer.parseInt(kv.substring(i + 1), 16)))); }
    }
    private static boolean html401Allowed(int cp) {
        return cp == 0x09 || cp == 0x0A || cp == 0x0D || (cp >= 0x20 && cp <= 0x7E) || (cp >= 0xA0 && cp <= 0x10FFFF && (cp < 0xD800 || cp > 0xDFFF));
    }

    /** PHP html_entity_decode() (ENT_QUOTES | ENT_SUBSTITUTE | ENT_HTML401): HTML 4 names + numeric references ending in ';'. */
    public static String decodeEntities(String s) {
        if (s.indexOf('&') < 0) return s;
        return Util.replace(Util.rx("&(#[0-9]+|#[xX][0-9a-fA-F]+|[A-Za-z][A-Za-z0-9]*);"), s, m -> {
            String n = m.group(1);
            if (n.startsWith("#")) {
                try {
                    long cp = n.length() > 1 && (n.charAt(1) == 'x' || n.charAt(1) == 'X') ? Long.parseLong(n.substring(2), 16) : Long.parseLong(n.substring(1));
                    if (cp > 0x10FFFF || !html401Allowed((int) cp)) return m.group();
                    return new String(Character.toChars((int) cp));
                } catch (NumberFormatException e) { return m.group(); }
            }
            String v = HTML401.get(n);
            return v == null ? m.group() : v;
        });
    }
}

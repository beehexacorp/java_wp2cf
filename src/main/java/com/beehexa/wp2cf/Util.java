package com.beehexa.wp2cf;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/** Shared helpers for the wp2cf pipeline (port of lib/util.php). JDK only. */
public final class Util {
    private Util() {}

    public static final String UA = "Mozilla/5.0 (compatible; wp2cf-migrator/1.0)";

    public static void log(String... a) { System.err.println("[wp2cf] " + String.join(" ", a)); }

    public static RuntimeException fail(String m) { return fail(m, 1); }
    public static RuntimeException fail(String m, int code) { throw new Exit(code, m); }

    /** Thrown to end a command with an exit code (message goes to stderr). */
    public static final class Exit extends RuntimeException {
        public final int code;
        public Exit(int code, String msg) { super(msg); this.code = code; }
    }

    // ---------- regex helpers (PCRE-like: '.' stops only at \n) ----------
    private static final Map<String, Pattern> RX = new ConcurrentHashMap<>();
    public static Pattern rx(String re) { return rx(re, 0); }
    public static Pattern rx(String re, int flags) {
        return RX.computeIfAbsent(flags + "\u0000" + re, k -> Pattern.compile(re, flags | Pattern.UNIX_LINES));
    }
    public static boolean find(String re, String s) { return s != null && rx(re).matcher(s).find(); }
    public static String replace(String re, String s, String literal) { return rx(re).matcher(s).replaceAll(Matcher.quoteReplacement(literal)); }
    public static String replaceRef(String re, String s, String withRefs) { return rx(re).matcher(s).replaceAll(withRefs); }
    public static String replace(Pattern p, String s, Function<Matcher, String> f) {
        Matcher m = p.matcher(s);
        StringBuilder sb = new StringBuilder();
        while (m.find()) m.appendReplacement(sb, Matcher.quoteReplacement(f.apply(m)));
        m.appendTail(sb);
        return sb.toString();
    }
    /** All matches of group g. */
    public static List<String> all(Pattern p, String s, int g) {
        List<String> o = new ArrayList<>();
        Matcher m = p.matcher(s);
        while (m.find()) o.add(m.group(g) == null ? "" : m.group(g));
        return o;
    }
    public static String g(Matcher m, int i) { String s = i <= m.groupCount() ? m.group(i) : null; return s == null ? "" : s; }

    /** PHP trim(): strips " \t\n\r\0\x0B" only. */
    public static String trim(String s) { return trim(s, " \t\n\r\0\u000B"); }
    public static String trim(String s, String chars) { return rtrim(ltrim(s, chars), chars); }
    public static String ltrim(String s, String chars) { int i = 0; while (i < s.length() && chars.indexOf(s.charAt(i)) >= 0) i++; return s.substring(i); }
    public static String rtrim(String s, String chars) { int i = s.length(); while (i > 0 && chars.indexOf(s.charAt(i - 1)) >= 0) i--; return s.substring(0, i); }
    /** Collapse whitespace like preg_replace('/\s+/u', ' ') + trim. */
    public static String squashU(String s) { return trim(rx("\\s+", Pattern.UNICODE_CHARACTER_CLASS).matcher(s).replaceAll(" ")); }
    public static String squash(String s) { return trim(rx("\\s+").matcher(s).replaceAll(" ")); }

    /** PHP substr() on the UTF-8 bytes (invalid tail bytes become U+FFFD, as JSON_INVALID_UTF8_SUBSTITUTE does). */
    public static String substrBytes(String s, int len) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        if (b.length <= len) return s;
        return new String(b, 0, len, StandardCharsets.UTF_8);
    }
    /** Byte order comparison (PHP strcmp on UTF-8 = code point order). */
    public static int strcmp(String a, String b) {
        int i = 0, j = 0;
        while (i < a.length() && j < b.length()) {
            int ca = a.codePointAt(i), cb = b.codePointAt(j);
            if (ca != cb) return Integer.compare(ca, cb);
            i += Character.charCount(ca);
            j += Character.charCount(cb);
        }
        return Integer.compare(a.length() - i, b.length() - j);
    }

    /** PHP 8 comparison of two strings under SORT_REGULAR: numeric strings compare as numbers, others with strcmp. */
    public static int phpCompare(String a, String b) {
        Double x = numeric(a), y = numeric(b);
        if (x != null && y != null) return Double.compare(x, y);
        return Integer.signum(strcmp(a, b));
    }
    /** is_numeric() value of a string (leading whitespace and trailing whitespace allowed), else null. */
    static Double numeric(String s) {
        if (!find("^[ \\t\\n\\r\\x0B\\f]*[+-]?(\\d+(\\.\\d*)?|\\.\\d+)([eE][+-]?\\d+)?[ \\t\\n\\r\\x0B\\f]*$", s)) return null;
        try { return Double.parseDouble(s.trim()); } catch (NumberFormatException e) { return null; }
    }

    /** PHP 8.4 round($v, $places): half away from zero on the shortest decimal form of the double. */
    public static double phpRound(double v, int places) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return v;
        return new java.math.BigDecimal(Double.toString(v)).setScale(places, java.math.RoundingMode.HALF_UP).doubleValue();
    }
    /** PHP explode-free preg_split('/\s+/', trim($s)) (ASCII whitespace). */
    public static String[] splitWs(String s) { String t = trim(s); return t.isEmpty() ? new String[]{""} : rx("\\s+").split(t, -1); }

    // ---------- CLI ----------
    /** --key value | --key=value | --flag ; positionals under "_" */
    public static Map<String, Object> args(String[] argv) {
        Map<String, Object> o = new LinkedHashMap<>();
        List<String> pos = new ArrayList<>();
        o.put("_", pos);
        for (int i = 0; i < argv.length; i++) {
            String a = argv[i];
            if (a.startsWith("--")) {
                String[] kv = a.substring(2).split("=", 2);
                if (kv.length == 2) o.put(kv[0], kv[1]);
                else if (i + 1 < argv.length && !argv[i + 1].startsWith("--")) o.put(kv[0], argv[++i]);
                else o.put(kv[0], Boolean.TRUE);
            } else pos.add(a);
        }
        return o;
    }
    @SuppressWarnings("unchecked")
    public static List<String> positional(Map<String, Object> a) { return (List<String>) a.get("_"); }
    public static String opt(Map<String, Object> a, String k) { Object v = a.get(k); return v instanceof String s ? s : (v == null ? null : "1"); }
    public static boolean flag(Map<String, Object> a, String k) { Object v = a.get(k); return v != null && !"".equals(v) && !"0".equals(v); }

    public static String env(String k) { String v = System.getenv(k); return v == null || v.isEmpty() ? null : v; }

    // ---------- HTTP ----------
    public static final class Resp {
        public boolean ok;
        public int status;
        public String url;
        public byte[] body = new byte[0];
        public Map<String, String> headers = new LinkedHashMap<>();
        public String error = "";
        public String text() { return new String(body, StandardCharsets.UTF_8); }
    }

    private static volatile HttpClient client;
    private static HttpClient client() {
        if (client == null) synchronized (Util.class) {
            if (client == null) client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.ALWAYS)
                    .connectTimeout(Duration.ofSeconds(20)).version(HttpClient.Version.HTTP_1_1).build();
        }
        return client;
    }

    /** Encode characters java.net.URI rejects (spaces, non-ASCII, |, ...) while keeping existing %XX escapes. */
    static String safeUri(String u) {
        StringBuilder sb = new StringBuilder();
        for (byte b : u.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if (c > 0x20 && c < 0x7f && "\"<>\\^`{|}".indexOf(c) < 0) sb.append((char) c);
            else sb.append('%').append(String.format("%02X", c));
        }
        return sb.toString();
    }

    /** curl's CURLINFO_EFFECTIVE_URL form: an empty path becomes "/" (http://host → http://host/). */
    static String curlUrl(String u) {
        Matcher m = rx("^([a-zA-Z][a-zA-Z0-9+.-]*://[^/?#]*)([?#].*)?$").matcher(u);
        return m.find() ? m.group(1) + "/" + (m.group(2) == null ? "" : m.group(2)) : u;
    }

    private static Resp fetchOnce(String url, String accept) {
        Resp r = new Resp();
        r.url = curlUrl(url);
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(safeUri(url))).timeout(Duration.ofSeconds(120))
                    .header("User-Agent", UA).header("Accept-Encoding", "gzip, deflate");
            if (accept != null) b.header("Accept", accept);
            HttpResponse<byte[]> res = client().send(b.GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            r.status = res.statusCode();
            r.url = curlUrl(res.uri().toString());
            for (Map.Entry<String, List<String>> e : res.headers().map().entrySet())
                if (!e.getValue().isEmpty() && !e.getKey().startsWith(":")) r.headers.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue().get(e.getValue().size() - 1).trim());
            byte[] body = res.body() == null ? new byte[0] : res.body();
            String enc = r.headers.getOrDefault("content-encoding", "").toLowerCase(Locale.ROOT);
            if (body.length > 0 && (enc.contains("gzip") || enc.contains("deflate"))) body = decompress(body, enc.contains("gzip"));
            r.body = body;
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            r.status = 0;
            r.body = new byte[0];
            r.error = e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : "");
        }
        // a 200 with an empty body (some origins do this under concurrent load) is a failed fetch, not an empty file
        if (r.status >= 200 && r.status < 300 && r.status != 204 && r.body.length == 0 && !"0".equals(r.headers.getOrDefault("content-length", ""))) {
            r.status = 0;
            r.error = "empty body";
        }
        r.ok = r.status >= 200 && r.status < 300;
        return r;
    }

    private static byte[] decompress(byte[] b, boolean gzip) throws IOException {
        try (InputStream in = gzip ? new GZIPInputStream(new ByteArrayInputStream(b)) : new InflaterInputStream(new ByteArrayInputStream(b))) {
            return in.readAllBytes();
        }
    }

    public static Resp httpGet(String url) { return httpGet(url, 4, null); }
    public static Resp httpGet(String url, int tries, String accept) {
        Resp last = new Resp();
        last.url = url;
        for (int i = 0; i < tries; i++) {
            Resp r = fetchOnce(url, accept);
            if (r.status == 429 || r.status >= 500 || r.status == 0) {
                last = r;
                sleepMs((long) (1500.0 * (i + 1) * (i + 1) / (r.status == 0 ? 2 : 1)));
                continue;
            }
            return r;
        }
        return last;
    }

    /** Fetch many URLs concurrently. Keeps the keys (and order) of the input map. */
    public static <K> LinkedHashMap<K, Resp> httpMulti(Map<K, String> urls, int limit, String accept) {
        LinkedHashMap<K, Resp> out = new LinkedHashMap<>();
        if (urls.isEmpty()) return out;
        ExecutorService ex = Executors.newFixedThreadPool(Math.max(1, Math.min(limit, urls.size())));
        try {
            Map<K, Future<Resp>> fs = new LinkedHashMap<>();
            for (Map.Entry<K, String> e : urls.entrySet()) fs.put(e.getKey(), ex.submit(() -> fetchOnce(e.getValue(), accept)));
            for (Map.Entry<K, Future<Resp>> e : fs.entrySet()) {
                try { out.put(e.getKey(), e.getValue().get()); }
                catch (Exception err) { Resp r = new Resp(); r.url = urls.get(e.getKey()); r.error = String.valueOf(err); out.put(e.getKey(), r); }
            }
        } finally { ex.shutdown(); }
        return out;
    }

    /** Retrying concurrent fetch: failed (429/5xx/network) URLs are retried up to tries times. */
    public static <K> LinkedHashMap<K, Resp> httpMany(Map<K, String> urls, int limit, int tries) {
        LinkedHashMap<K, Resp> res = httpMulti(urls, limit, null);
        for (int t = 1; t < tries; t++) {
            Map<K, String> retry = new LinkedHashMap<>();
            for (Map.Entry<K, Resp> e : res.entrySet()) { int s = e.getValue().status; if (s == 0 || s == 429 || s >= 500 || (e.getValue().ok && e.getValue().body.length == 0)) retry.put(e.getKey(), urls.get(e.getKey())); }
            if (retry.isEmpty()) break;
            sleepMs(t * 2000L);
            res.putAll(httpMulti(retry, Math.max(1, limit / 2), null));
        }
        return res;
    }

    public static final class HttpError extends RuntimeException {
        public final int status;
        HttpError(int status, String m) { super(m); this.status = status; }
    }
    /** GET JSON; some hosts prepend garbage (BOM, PHP notices). Returns [data, headers]. */
    public static Object[] httpJson(String url) {
        Resp r = httpGet(url, 4, "application/json");
        if (!r.ok) throw new HttpError(r.status, "HTTP " + r.status + " " + url);
        String t = r.text();
        Matcher m = rx("[\\[{]").matcher(t);
        if (m.find() && m.start() > 0) t = t.substring(m.start());
        Object d;
        try { d = Json.parse(t); } catch (RuntimeException e) { throw new HttpError(0, "bad JSON " + url); }
        return new Object[]{d, r.headers};
    }

    public static void sleepMs(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }

    // ---------- files ----------
    public static String readString(Path p) {
        try {
            byte[] b = Files.readAllBytes(p);
            try { return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(b)).toString(); }
            catch (CharacterCodingException e) { return new String(b, StandardCharsets.UTF_8); }
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }
    public static Object readJson(Path p, Object fallback) {
        if (!Files.isRegularFile(p)) return fallback;
        Object d = Json.tryParse(readString(p));
        return d == null ? fallback : d;
    }
    public static void writeFile(Path p, String v) { writeBytes(p, v.getBytes(StandardCharsets.UTF_8)); }
    public static void writeBytes(Path p, byte[] v) {
        try {
            if (p.getParent() != null) Files.createDirectories(p.getParent());
            Files.write(p, v);
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }
    public static void appendFile(Path p, String v) {
        try { Files.writeString(p, v, StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }
    public static void writeJson(Path p, Object v) { writeFile(p, Json.pretty(v) + "\n"); }
    public static void rrmdir(Path d) {
        if (!Files.isDirectory(d)) return;
        try (Stream<Path> s = Files.walk(d)) {
            for (Path f : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(f);
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }
    /** All files below dir: relative path ("/a/b") -> size, sorted by path. */
    public static TreeMap<String, Long> listFiles(Path dir) {
        TreeMap<String, Long> o = new TreeMap<>(Util::strcmp);
        if (!Files.isDirectory(dir)) return o;
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path f : s.filter(Files::isRegularFile).toList())
                o.put("/" + dir.relativize(f).toString().replace('\\', '/'), Files.size(f));
        } catch (IOException e) { throw new UncheckedIOException(e); }
        return o;
    }
    public static void copyTree(Path src, Path dst) {
        try {
            for (String rel : listFiles(src).keySet()) {
                Path to = Path.of(dst + rel);
                Files.createDirectories(to.getParent());
                Files.copy(Path.of(src + rel), to, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    /** Frontmatter: `key: <json>` lines (JSON ⊂ YAML) — trivially parseable, still human-editable. */
    public static String frontmatter(Map<String, Object> obj, String body) {
        List<String> lines = new ArrayList<>();
        for (Map.Entry<String, Object> e : obj.entrySet()) if (e.getValue() != null) lines.add(e.getKey() + ": " + Json.encode(e.getValue()));
        return "---\n" + String.join("\n", lines) + "\n---\n" + body + "\n";
    }
    /** Returns [Map frontmatter, String body]. */
    public static Object[] parseFrontmatter(String raw) {
        Matcher m = rx("\\A---\\r?\\n(.*?)\\r?\\n---\\r?\\n?", Pattern.DOTALL).matcher(raw);
        if (!m.find()) return new Object[]{new LinkedHashMap<String, Object>(), raw};
        Map<String, Object> fm = new LinkedHashMap<>();
        for (String line : m.group(1).split("\\r?\\n", -1)) {
            Matcher mm = rx("^([A-Za-z0-9_]+):\\s*(.*)$").matcher(line);
            if (!mm.find()) continue;
            fm.put(mm.group(1), Json.tryParse(mm.group(2)));
        }
        return new Object[]{fm, raw.substring(m.end())};
    }

    // ---------- URLs ----------
    /** Parsed URL parts (like PHP parse_url). */
    public static final class Url {
        public String scheme, host, path, query, fragment;
        public Integer port;
    }

    /** Small parse_url: scheme://[user@]host[:port]/path?query#fragment. Returns null if unparseable. */
    public static Url parseUrl(String u) {
        Url p = new Url();
        String rest = u;
        int hash = rest.indexOf('#');
        if (hash >= 0) { p.fragment = rest.substring(hash + 1); rest = rest.substring(0, hash); }
        int q = rest.indexOf('?');
        if (q >= 0) { p.query = rest.substring(q + 1); rest = rest.substring(0, q); }
        Matcher m = rx("^([a-zA-Z][a-zA-Z0-9+.-]*):").matcher(rest);
        if (m.find()) { p.scheme = m.group(1); rest = rest.substring(m.end()); }
        if (rest.startsWith("//")) {
            rest = rest.substring(2);
            int sl = rest.indexOf('/');
            String auth = sl >= 0 ? rest.substring(0, sl) : rest;
            rest = sl >= 0 ? rest.substring(sl) : "";
            int at = auth.lastIndexOf('@');
            if (at >= 0) auth = auth.substring(at + 1);
            Matcher pm = rx(":(\\d*)$").matcher(auth);
            if (pm.find()) { if (!pm.group(1).isEmpty()) p.port = Integer.parseInt(pm.group(1)); auth = auth.substring(0, pm.start()); }
            if (auth.isEmpty()) return null;
            p.host = auth;
        }
        if (!rest.isEmpty()) p.path = rest;
        return p;
    }

    public static List<String> siteHosts(String origin) {
        String h = parseUrl(origin).host.replaceFirst("^www\\.", "");
        return List.of(h, "www." + h);
    }

    /** Resolve u against base like new URL(u, base). */
    public static Url resolveUrl(String u, String base) {
        u = trim(Html.decodeEntities(u));
        if (u.isEmpty() || find("(?i)^(mailto|tel|javascript|data|sms):", u)) return null;
        Url b = parseUrl(base);
        if (u.startsWith("//")) u = (b != null && b.scheme != null ? b.scheme : "https") + ":" + u;
        if (b == null || b.host == null) return null;
        if (!find("(?i)^[a-z][a-z0-9+.-]*://", u)) {
            String origin = (b.scheme != null ? b.scheme : "https") + "://" + b.host + (b.port != null ? ":" + b.port : "");
            String bp = b.path != null ? b.path : "/";
            if (u.startsWith("/")) u = origin + u;
            else if (u.startsWith("?")) u = origin + bp + u;
            else if (u.startsWith("#")) u = origin + bp + (b.query != null ? "?" + b.query : "") + u;
            else u = origin + bp.replaceFirst("[^/]*$", "") + u;
        }
        Url p = parseUrl(u);
        if (p == null || p.host == null || p.scheme == null) return null;
        String sc = p.scheme.toLowerCase(Locale.ROOT);
        if (!sc.equals("http") && !sc.equals("https")) return null;
        String path = p.path != null ? p.path : "/";
        Deque<String> segs = new ArrayDeque<>();
        List<String> list = new ArrayList<>();
        for (String s : path.split("/", -1)) {
            if (s.equals("..")) { if (!list.isEmpty()) list.remove(list.size() - 1); }
            else if (!s.equals(".")) list.add(s);
        }
        segs.addAll(list);
        path = String.join("/", list);
        if (path.isEmpty() || path.charAt(0) != '/') path = "/" + ltrim(path, "/");
        p.path = path;
        p.host = p.host.toLowerCase(Locale.ROOT);
        return p;
    }

    /** PHP rawurldecode (does not turn '+' into space). */
    public static String rawurldecode(String s) {
        if (s.indexOf('%') < 0) return s;
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < b.length; i++) {
            if (b[i] == '%' && i + 2 < b.length && hex(b[i + 1]) >= 0 && hex(b[i + 2]) >= 0) { o.write(hex(b[i + 1]) * 16 + hex(b[i + 2])); i += 2; }
            else o.write(b[i]);
        }
        return o.toString(StandardCharsets.UTF_8);
    }
    private static int hex(byte c) { return c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : c >= 'A' && c <= 'F' ? c - 'A' + 10 : -1; }
    public static String urldecode(String s) { return rawurldecode(s.replace('+', ' ')); }
    /** PHP rawurlencode (RFC 3986 unreserved kept). */
    public static String rawurlencode(String s) {
        StringBuilder sb = new StringBuilder();
        for (byte x : s.getBytes(StandardCharsets.UTF_8)) {
            int c = x & 0xff;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.' || c == '~') sb.append((char) c);
            else sb.append('%').append(String.format("%02X", c));
        }
        return sb.toString();
    }
    /** implode('/', array_map('rawurlencode', explode('/', p))) */
    public static String encPath(String p) {
        String[] parts = p.split("/", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) { if (i > 0) sb.append('/'); sb.append(rawurlencode(parts[i])); }
        return sb.toString();
    }

    /** Path of a URL if it belongs to the site, else null. Keeps trailing slash, drops query/hash. */
    public static String sitePath(String u, String base, List<String> hosts) {
        if (u == null) return null;
        Url p = resolveUrl(u, base);
        if (p == null || !hosts.contains(p.host)) return null;
        return decodedPath(p.path);
    }
    static String decodedPath(String path) {
        String decoded = rawurldecode(path);
        if (decoded.indexOf(0) >= 0) return null;
        List<String> segments = new ArrayList<>();
        for (String s : decoded.split("/", -1)) {
            if (s.equals("..")) { if (segments.size() > 1) segments.removeLast(); }
            else if (!s.equals(".")) segments.add(s);
        }
        String normal = String.join("/", segments);
        return normal.startsWith("/") ? normal : "/" + normal;
    }

    public static final String CONTENT_QUERY = "^(query-\\d+-page|paged|page|page_id|p|cat|tag|author|m|year|monthnum|day|cpage|e-page-[\\w-]+|product-page)$";

    /** Static path for a same-site URL whose query string selects content: keys from, to, base, key. */
    public static Map<String, String> queryPath(String u, String base, List<String> hosts) {
        Url p = resolveUrl(u, base);
        if (p == null || !hosts.contains(p.host) || p.query == null || p.query.isEmpty() || p.query.equals("0")) return null;
        List<String[]> kept = new ArrayList<>();
        for (String[] kv : parseStrPairs(p.query)) if (find(CONTENT_QUERY, kv[0]) && find("^[\\w-]+$", kv[1])) kept.add(kv);
        if (kept.isEmpty()) return null;
        kept.sort((a, b) -> strcmp(a[0], b[0]));
        String basePath = decodedPath(p.path);
        if (basePath == null) return null;
        List<String> keyParts = new ArrayList<>();
        StringBuilder to = new StringBuilder(basePath.endsWith("/") ? basePath : basePath + "/");
        for (String[] kv : kept) {
            keyParts.add(kv[0] + "=" + kv[1]);
            to.append(find("^(paged|page)$", kv[0]) ? "page/" + kv[1] + "/" : kv[0] + "/" + kv[1] + "/");
        }
        String key = String.join("&", keyParts);
        Map<String, String> o = new LinkedHashMap<>();
        o.put("from", basePath + "?" + key);
        o.put("to", to.toString());
        o.put("base", basePath);
        o.put("key", key);
        return o;
    }
    public static List<String[]> parseStrPairs(String q) {
        List<String[]> out = new ArrayList<>();
        for (String part : q.split("&", -1)) {
            if (part.isEmpty()) continue;
            String[] kv = part.split("=", 2);
            out.add(new String[]{urldecode(kv[0]), urldecode(kv.length > 1 ? kv[1] : "")});
        }
        return out;
    }

    /** Rewrite absolute same-site URLs to root-relative: https://site.com/a -> /a ; https:\/\/site.com\/a -> \/a */
    public static String relativize(String s, List<String> hosts) {
        for (String h : hosts) {
            String esc = Pattern.quote(h);
            s = rx("https?:\\\\/\\\\/" + esc + "(?:\\\\/|(?=[\"'\\s?#)<,]|$))").matcher(s).replaceAll(Matcher.quoteReplacement("\\/"));
            s = rx("(?<![\\w.-])(?:https?:)?//" + esc + "(?:/|(?=[\"'\\s?#)<,]|$))").matcher(s).replaceAll("/");
        }
        return s;
    }

    public static String slugify(String s) {
        s = s.toLowerCase(Locale.ROOT).replace("đ", "d");
        s = rx("\\p{Mn}").matcher(Normalizer.normalize(s, Normalizer.Form.NFD)).replaceAll("");
        s = trim(rx("[^a-z0-9]+").matcher(s).replaceAll("-"), "-");
        if (s.length() > 80) s = s.substring(0, 80);
        return s.isEmpty() ? "item" : s;
    }

    /** base_convert(substr(sha1(s), 0, 12), 16, 36) */
    public static String hash36(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 6; i++) hex.append(String.format("%02x", d[i]));
            return Long.toString(Long.parseLong(hex.toString(), 16), 36);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    /** gmdate('c') */
    public static String gmdateC() { return ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx")); }

    // ---------- workspace ----------
    public static final class Ws {
        public final Path root, survey, raw, report, content, data, pub;
        public Ws(Path dir) {
            root = dir;
            survey = dir.resolve("migration/survey.json");
            raw = dir.resolve("migration/raw");
            report = dir.resolve("migration/report.md");
            content = dir.resolve("content");
            data = dir.resolve("content/_data");
            pub = dir.resolve("public");
        }
        public Path m(String f) { return root.resolve("migration/" + f); }
    }
    public static Path realpath(String p) {
        Path x = Path.of(p).toAbsolutePath().normalize();
        try { return x.toRealPath(); } catch (IOException e) { return x; }
    }

    // ---------- loose access to decoded JSON ----------
    @SuppressWarnings("unchecked")
    public static Map<String, Object> map(Object o) { return o instanceof Map ? (Map<String, Object>) o : new LinkedHashMap<>(); }
    @SuppressWarnings("unchecked")
    public static List<Object> list(Object o) {
        if (o instanceof List) return (List<Object>) o;
        if (o instanceof Map<?, ?> m) return new ArrayList<>(m.values());
        return new ArrayList<>();
    }
    public static String str(Object o) { return o == null ? null : o instanceof Double d ? Json.num(d) : String.valueOf(o); }
    public static String str(Object o, String def) { String s = str(o); return s == null ? def : s; }
    /** PHP truthiness (empty()) */
    public static boolean truthy(Object o) {
        if (o == null) return false;
        if (o instanceof Boolean b) return b;
        if (o instanceof Number n) return n.doubleValue() != 0;
        if (o instanceof String s) return !s.isEmpty() && !s.equals("0");
        if (o instanceof Map<?, ?> m) return !m.isEmpty();
        if (o instanceof Collection<?> c) return !c.isEmpty();
        return true;
    }
    public static long lng(Object o, long def) {
        if (o instanceof Number n) return n.longValue();
        if (o instanceof String s) { try { return Long.parseLong(s.trim()); } catch (NumberFormatException e) { return def; } }
        return def;
    }
    @SafeVarargs
    public static <T> List<T> listOf(T... xs) { return new ArrayList<>(Arrays.asList(xs)); }
}

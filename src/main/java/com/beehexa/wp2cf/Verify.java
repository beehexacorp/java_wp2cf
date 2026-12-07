package com.beehexa.wp2cf;

import java.nio.file.*;
import java.util.*;
import static com.beehexa.wp2cf.Util.*;

/** Step 5 — verify the build (dist/) against the old site. Usage: wp2cf verify --out <workspace> [--strict-links]
 *  Checks: every crawled URL + every old-sitemap URL is served (file or redirect), internal links/assets resolve,
 *  Workers static-asset limits. Writes migration/verify.json; exit 1 if any old URL would 404.
 *  --strict-links: broken internal links/assets also fail (deploy uses it for production). */
final class Verify {
    static final String ASSET_EXT_RE = "(?i)\\.(jpe?g|png|gif|webp|avif|svg|ico|css|js|mjs|woff2?|ttf|otf|eot|mp4|webm|pdf)$";
    private final Path dist;
    private final TreeMap<String, Long> files;
    private final List<String[]> redirects = new ArrayList<>();
    private final Map<String, Map<String, Object>> aliasCache = new HashMap<>();

    private Verify(Path dist) {
        this.dist = dist;
        files = listFiles(dist);
        if (Files.isRegularFile(dist.resolve("_redirects"))) for (String l : readString(dist.resolve("_redirects")).split("\n", -1)) {
            String[] parts = splitWs(l);
            if (!parts[0].isEmpty() && !parts[0].startsWith("#") && parts.length > 1) redirects.add(new String[]{rawurldecode(parts[0]), parts[1]});
        }
    }
    private boolean redirected(String p) {
        String np = rtrim(p, "/");
        for (String[] r : redirects) {
            String f = r[0];
            if (f.equals(p) || f.equals(np) || (f.endsWith("*") && p.startsWith(f.substring(0, f.length() - 1)))) return true;
        }
        return false;
    }
    /** norm_path(): drop "." segments, ".." pops (empty segments stay). */
    static String normPath(String p) {
        List<String> segs = new ArrayList<>();
        for (String s : p.split("/", -1)) {
            if (s.equals("..")) { if (!segs.isEmpty()) segs.removeLast(); }
            else if (!s.equals(".")) segs.add(s);
        }
        return String.join("/", segs);
    }
    private boolean served(String p) {
        String clean = normPath(p.split("[?#]", -1)[0]);
        if (files.containsKey(clean)) return true;
        String noSlash = rtrim(clean, "/");
        if (files.containsKey(noSlash + "/index.html") || files.containsKey(noSlash + ".html") || (clean.equals("/") && files.containsKey("/index.html"))) return true;
        return redirected(clean);
    }
    private String htmlOf(String p) {
        String n = rtrim(p, "/");
        for (String f : Arrays.asList(n + "/index.html", n + ".html", p.equals("/") ? "/index.html" : null))
            if (f != null && files.containsKey(f)) return readString(Path.of(dist + f));
        return "";
    }
    private Map<String, Object> aliases(String b) {
        return aliasCache.computeIfAbsent(b, k -> {
            var m = rx("<script id=\"wp2cf-query-alias\">[\\s\\S]*?\\}\\)\\((\\{[\\s\\S]*?\\})\\)</script>").matcher(htmlOf(k));
            return m.find() ? map(Json.tryParse(m.group(1))) : new LinkedHashMap<>();
        });
    }
    private static void add(Map<String, List<String>> m, String target, String on) {
        var hits = m.computeIfAbsent(target, p -> new ArrayList<>());
        if (hits.size() < 3) hits.add(on);
    }
    private static List<Object> samples(Map<String, List<String>> m, int n) {
        List<Object> o = new ArrayList<>();
        for (var e : m.entrySet()) {
            if (o.size() >= n) break;
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("target", e.getKey()); x.put("on", e.getValue());
            o.add(x);
        }
        return o;
    }
    static int run(Ws ws, boolean strict, boolean print) {
        Path dist = ws.root.resolve("dist");
        if (!Files.isDirectory(dist)) throw fail("no dist/ — run build first", 2);
        return new Verify(dist).check(ws, strict, print);
    }
    private int check(Ws ws, boolean strict, boolean print) {
        var survey = map(readJson(ws.survey, null));
        Object crawlJson = readJson(ws.m("crawl.json"), null);
        var crawl = crawlJson instanceof Map ? map(crawlJson) : new LinkedHashMap<String, Object>(Map.of("pages", new LinkedHashMap<>()));
        var pages = map(crawl.get("pages"));
        var queries = map(crawl.get("queries"));
        boolean isSample = truthy(crawl.get("sample"));
        Object siteJson = readJson(ws.data.resolve("site.json"), null);
        String basePath = str(map(siteJson).get("basePath"), "/");
        var hosts = list(survey.get("hosts")).stream().map(Util::str).toList();
        String origin = str(survey.get("origin"), "https://example.invalid");
        // pages that were already gone on the old site (listed in its sitemap, but 404/410 when crawled)
        LinkedHashSet<String> goneOnOld = new LinkedHashSet<>();
        for (Object pair : list(crawl.get("failures"))) {
            var r = list(pair);
            Object st = r.size() > 1 ? r.get(1) : null;
            if (st instanceof Long l && (l == 404 || l == 410)) goneOnOld.add(str(r.get(0)));
        }
        LinkedHashSet<String> oldSet = new LinkedHashSet<>();
        List<String> missingOld = new ArrayList<>();
        // sample runs only promise their 3 target pages
        if (isSample) {
            for (Object t : list(map(crawl.get("sample")).get("targets"))) if (pages.containsKey(str(t))) oldSet.add(str(t));
        } else {
            for (String p : pages.keySet()) if (!queries.containsKey(p) && p.startsWith(basePath)) oldSet.add(p);
            for (Object o : list(survey.get("sitemapPaths"))) { String p = str(o); if (!goneOnOld.contains(p) && p.startsWith(basePath)) oldSet.add(p); }
        }
        for (String p : oldSet) if (!served(p)) missingOld.add(p);
        // old query URLs: covered only if the base page carries the alias script and the target exists
        if (!isSample) {
            LinkedHashSet<String> oldQueries = new LinkedHashSet<>();
            for (Object v : queries.values()) oldQueries.add(str(v));
            for (Object pair : list(crawl.get("redirects"))) { String f = str(list(pair).get(0)); if (f != null && f.contains("?")) oldQueries.add(f); }
            for (String from : oldQueries) {
                oldSet.add(from);
                String[] bk = from.split("\\?", 2);
                Object t = aliases(bk[0]).get(bk.length > 1 ? bk[1] : "");
                if (!truthy(t) || !served(str(t))) missingOld.add(from);
            }
        }

        // internal links / assets in built HTML
        var broken = new LinkedHashMap<String, List<String>>();
        var queryLinks = new LinkedHashMap<String, List<String>>();
        var linkRe = rx("(?:href|src|data-src|poster)=[\"'](/(?!/)[^\"'#?\\s]*)|srcset=[\"']([^\"']+)[\"']|url\\((?:['\"]?)(/(?!/)[^'\")?#]+)");
        for (String f : files.keySet()) {
            if (!f.endsWith(".html")) continue;
            String html = readString(Path.of(dist + f));
            String pageUrl = rtrim(origin, "/") + f.replaceFirst("index\\.html$", "");
            for (String href : all(rx("<a\\s[^>]*?href=[\"']([^\"']*\\?[^\"']*)[\"']"), html, 1)) {
                var q = queryPath(href.replace("&amp;", "&"), pageUrl, hosts);
                if (q == null) continue;
                Object al = aliases(q.get("base")).get(q.get("key"));
                if (truthy(al) && served(str(al))) continue;
                List<String> hits = queryLinks.computeIfAbsent(q.get("from"), k -> new ArrayList<>());
                if (hits.size() < 3) hits.add(f);
            }
            var m = linkRe.matcher(html);
            while (m.find()) {
                List<String> targets = new ArrayList<>();
                if (truthy(m.group(2))) {
                    for (String part : m.group(2).split(",", -1)) { String t = splitWs(part)[0]; if (t.startsWith("/") && !t.startsWith("//")) targets.add(t); }
                } else targets.add(truthy(m.group(1)) ? m.group(1) : (m.group(3) == null ? "" : m.group(3)));
                for (String t : targets) {
                    t = rawurldecode(t.replace("&amp;", "&"));
                    if (t.isEmpty() || served(t)) continue;
                    add(broken, t, f);
                }
            }
        }
        // CSS url() references
        for (String f : files.keySet()) {
            if (!f.endsWith(".css")) continue;
            String css = readString(Path.of(dist + f));
            for (String u : all(rx("url\\(\\s*['\"]?([^'\")]+)['\"]?\\s*\\)"), css, 1)) {
                u = trim(u);
                if (u.startsWith("data:") || find("^(https?:)?//", u) || u.startsWith("#")) continue;
                String t = normPath(u.startsWith("/") ? u : phpDirname(f) + "/" + u).split("[?#]", -1)[0];
                if (!served(t)) add(broken, t, f);
            }
        }
        List<String> empty = new ArrayList<>(), big = new ArrayList<>();
        for (var e : files.entrySet()) {
            if (e.getValue() == 0 && find(ASSET_EXT_RE, e.getKey())) empty.add(e.getKey()); // a 0-byte image/CSS/JS is a failed download
            if (e.getValue() > 25L * 1024 * 1024) big.add(e.getKey());
        }
        long formsPages = list(readJson(ws.m("index.json"), null)).stream().filter(i -> truthy(map(i).get("forms"))).count();
        missingOld = new ArrayList<>(new LinkedHashSet<>(missingOld));
        List<Object> left = new ArrayList<>();
        for (Object p : list(map(readJson(ws.m("assets.json"), null)).get("problems"))) if ("too-large".equals(map(p).get("status"))) left.add(map(p).get("path"));
        var r = new LinkedHashMap<String, Object>();
        r.put("oldUrls", (long) oldSet.size());
        r.put("oldUrlsServed", (long) (oldSet.size() - missingOld.size()));
        r.put("coverage", oldSet.isEmpty() ? (Object) 0L : (Object) phpRound(100.0 * (oldSet.size() - missingOld.size()) / oldSet.size(), 2));
        r.put("missingOld", missingOld.subList(0, Math.min(200, missingOld.size())));
        r.put("goneOnOld", new ArrayList<>(goneOnOld).subList(0, Math.min(100, goneOnOld.size())));
        r.put("crawlTruncated", crawl.get("truncated") != null ? crawl.get("truncated") : 0L);
        r.put("brokenInternal", (long) broken.size());
        r.put("queryLinks", (long) queryLinks.size());
        r.put("queryLinksSample", samples(queryLinks, 50));
        r.put("brokenSample", samples(broken, 100));
        r.put("emptyFiles", empty.subList(0, Math.min(100, empty.size())));
        r.put("distFiles", (long) files.size());
        r.put("fileLimitOk", files.size() <= 20000);
        r.put("filesOver25MB", big);
        r.put("assetsLeftOnOrigin", left);
        r.put("pagesWithForms", formsPages);
        r.put("redirects", (long) redirects.size());
        writeJson(ws.m("verify.json"), r);
        if (print) {
            var out = new LinkedHashMap<String, Object>(r);
            out.put("missingOld", missingOld.subList(0, Math.min(20, missingOld.size())));
            List<Object> bs = list(r.get("brokenSample"));
            out.put("brokenSample", bs.subList(0, Math.min(20, bs.size())));
            System.out.println(Json.encode(out, true, false));
        }
        return (!missingOld.isEmpty() || !queryLinks.isEmpty() || (strict && !broken.isEmpty()) || !empty.isEmpty()
            || truthy(crawl.get("truncated")) || !big.isEmpty() || files.size() > 20000) ? 1 : 0;
    }
    /** PHP dirname() of a "/a/b" path: "/a"; of "/b": "/". */
    static String phpDirname(String f) {
        int i = f.lastIndexOf('/');
        return i <= 0 ? "/" : f.substring(0, i);
    }
}

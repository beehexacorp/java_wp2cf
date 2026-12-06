package com.beehexa.wp2cf;

import java.nio.file.*;
import java.util.*;
import static com.beehexa.wp2cf.Util.*;
import static com.beehexa.wp2cf.Build.get;

final class Verify {
    static final String ASSET = "(?i)\\.(jpe?g|png|gif|webp|avif|svg|ico|css|js|mjs|woff2?|ttf|otf|eot|mp4|webm|pdf)$";
    private final Path dist;
    private final Map<String,Long> files;
    private final List<String> redirects = new ArrayList<>();
    private final Map<String,Map<String,Object>> aliases = new HashMap<>();

    private Verify(Path dist) {
        this.dist = dist;
        if (!Files.isDirectory(dist)) throw fail("no dist/ — run build first", 2);
        files = listFiles(dist);
        if (files.containsKey("/_redirects")) for (String line : readString(dist.resolve("_redirects")).lines().toList()) {
            String[] parts = line.strip().split("\\s+");
            if (parts.length >= 2 && !parts[0].startsWith("#")) redirects.add(rawurldecode(parts[0]));
        }
    }
    private boolean served(String path) {
        String raw = path.split("[?#]", 2)[0];
        String p;
        try { p = Path.of(raw).normalize().toString(); } catch (InvalidPathException e) { return false; }
        String n = rtrim(p, "/");
        return files.containsKey(raw) || files.containsKey(p) || files.containsKey(n + "/index.html") || files.containsKey(n + ".html")
            || redirects.stream().anyMatch(r -> r.equals(raw) || r.equals(n) || (r.endsWith("*") && p.startsWith(r.substring(0, r.length()-1))));
    }
    private Map<String,Object> aliases(String base) {
        return aliases.computeIfAbsent(base, b -> {
            String n = rtrim(b, "/");
            for (String f : List.of(n + "/index.html", n + ".html")) if (files.containsKey(f)) {
                var m = rx("<script id=\"wp2cf-query-alias\">[\\s\\S]*?\\}\\)\\((\\{[\\s\\S]*?\\})\\)</script>")
                    .matcher(readString(dist.resolve(f.substring(1))));
                if (m.find()) return map(Json.tryParse(m.group(1)));
            }
            return Map.of();
        });
    }
    private boolean queryServed(String base, String key) {
        Object target = aliases(base).get(key);
        return target != null && served(str(target));
    }
    private static void add(Map<String,List<String>> m, String target, String on) {
        var hits = m.computeIfAbsent(target, p -> new ArrayList<>());
        if (hits.size() < 3) hits.add(on);
    }
    private static List<?> samples(Map<String,List<String>> m, int n) {
        return m.entrySet().stream().limit(n).map(e -> Map.of("target", e.getKey(), "on", e.getValue())).toList();
    }
    static int run(Ws ws, boolean strict, boolean print) {
        return new Verify(ws.root.resolve("dist")).check(ws, strict, print);
    }
    private int check(Ws ws, boolean strict, boolean print) {
        var survey = map(readJson(ws.survey, null));
        var crawl = map(readJson(ws.m("crawl.json"), null));
        var pages = map(crawl.get("pages"));
        var queries = map(crawl.get("queries"));
        var sample = map(crawl.get("sample"));
        String base = get(map(readJson(ws.data.resolve("site.json"), null)), "basePath", "/");
        String origin = rtrim(get(survey, "origin", "https://example.invalid"), "/");
        var hosts = list(survey.get("hosts")).stream().map(Util::str).toList();
        Set<String> gone = new LinkedHashSet<>(), old = new LinkedHashSet<>(), missing = new LinkedHashSet<>();
        for (Object pair : list(crawl.get("failures"))) {
            var r = list(pair);
            if (r.size() >= 2 && (lng(r.get(1), 0) == 404 || lng(r.get(1), 0) == 410)) gone.add(str(r.getFirst()));
        }
        if (!sample.isEmpty()) {
            for (Object t : list(sample.get("targets"))) {
                String p = str(t);
                old.add(p);
                if (!pages.containsKey(p)) missing.add(p);
            }
        } else {
            pages.keySet().stream().filter(p -> !queries.containsKey(p) && p.startsWith(base)).forEach(old::add);
            list(survey.get("sitemapPaths")).stream().map(Util::str).filter(p -> !gone.contains(p) && p.startsWith(base)).forEach(old::add);
        }
        old.stream().filter(p -> !served(p)).forEach(missing::add);
        if (sample.isEmpty()) {
            Set<String> oldQueries = new LinkedHashSet<>();
            queries.values().stream().map(Util::str).forEach(oldQueries::add);
            for (Object pair : list(crawl.get("redirects"))) {
                var r = list(pair);
                if (!r.isEmpty() && str(r.getFirst()).contains("?")) oldQueries.add(str(r.getFirst()));
            }
            for (String p : oldQueries) {
                old.add(p);
                var q = p.split("\\?", 2);
                if (q.length < 2 || !queryServed(q[0], q[1])) missing.add(p);
            }
        }
        var broken = new LinkedHashMap<String,List<String>>();
        var queryLinks = new LinkedHashMap<String,List<String>>();
        for (String f : files.keySet()) {
            if (!f.endsWith(".html") && !f.endsWith(".css")) continue;
            String src = readString(dist.resolve(f.substring(1)));
            if (f.endsWith(".html")) {
                String pageUrl = origin + f.replaceFirst("index\\.html$", "");
                for (String href : all(rx("<a\\s[^>]*?href=[\"']([^\"']*\\?[^\"']*)[\"']"), src, 1)) {
                    var q = queryPath(href.replace("&amp;", "&"), pageUrl, hosts);
                    if (q != null && !queryServed(q.get("base"), q.get("key"))) add(queryLinks, q.get("from"), f);
                }
                var m = rx("(?:href|src|data-src|poster)=[\"'](/(?!/)[^\"'#?\\s]*)|srcset=[\"']([^\"']+)[\"']|url\\((?:['\"]?)(/(?!/)[^'\")?#]+)").matcher(src);
                while (m.find()) {
                    if (m.group(2) != null) {
                        for (String part : m.group(2).split(",")) {
                            String t = part.strip().split("\\s+")[0];
                            if (t.startsWith("/") && !t.startsWith("//")) checkLink(broken, t, f);
                        }
                    } else checkLink(broken, m.group(1) != null ? m.group(1) : m.group(3), f);
                }
            } else for (String url : all(rx("url\\(\\s*['\"]?([^'\")]+)['\"]?\\s*\\)"), src, 1)) {
                String u = url.strip();
                if (find("^(data:|#|(?:https?:)?//)", u)) continue;
                checkLink(broken, u.startsWith("/") ? u : f.substring(0, f.lastIndexOf('/')+1) + u, f);
            }
        }
        var empty = files.entrySet().stream().filter(e -> e.getValue() == 0 && find(ASSET, e.getKey())).map(Map.Entry::getKey).toList();
        var large = files.entrySet().stream().filter(e -> e.getValue() > 25L*1024*1024).map(Map.Entry::getKey).toList();
        var left = list(map(readJson(ws.m("assets.json"), null)).get("problems")).stream().map(Util::map)
            .filter(p -> "too-large".equals(p.get("status"))).map(p -> p.get("path")).toList();
        long forms = list(readJson(ws.m("index.json"), null)).stream().filter(i -> truthy(map(i).get("forms"))).count();
        var r = new LinkedHashMap<String,Object>();
        r.put("oldUrls", old.size()); r.put("oldUrlsServed", old.size()-missing.size());
        r.put("coverage", old.isEmpty() ? 0 : Math.round(10000.0*(old.size()-missing.size())/old.size())/100.0);
        r.put("missingOld", missing.stream().limit(200).toList()); r.put("goneOnOld", gone.stream().limit(100).toList());
        r.put("crawlTruncated", crawl.getOrDefault("truncated", 0)); r.put("brokenInternal", broken.size()); r.put("queryLinks", queryLinks.size());
        r.put("queryLinksSample", samples(queryLinks, 50)); r.put("brokenSample", samples(broken, 100));
        r.put("emptyFiles", empty.stream().limit(100).toList()); r.put("distFiles", files.size());
        r.put("fileLimitOk", files.size() <= 20000); r.put("filesOver25MB", large); r.put("assetsLeftOnOrigin", left);
        r.put("pagesWithForms", forms); r.put("redirects", redirects.size());
        writeJson(ws.m("verify.json"), r);
        if (print) System.out.println(Json.pretty(r));
        log("verify: " + r.get("coverage") + "% coverage, " + missing.size() + " missing, " + broken.size() + " broken internal targets");
        return (!missing.isEmpty() || !empty.isEmpty() || !large.isEmpty() || files.size() > 20000 ||
            !queryLinks.isEmpty() || lng(crawl.get("truncated"), 0) > 0 || (strict && !broken.isEmpty())) ? 1 : 0;
    }
    private void checkLink(Map<String,List<String>> broken, String t, String f) {
        t = rawurldecode(t.replace("&amp;", "&"));
        if (!t.isEmpty() && !served(t)) add(broken, t, f);
    }
}

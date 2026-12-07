package com.beehexa.wp2cf;

import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import static com.beehexa.wp2cf.Util.*;

final class Build {
    private static final String QUERY_ALIAS = """
        <script id="wp2cf-query-alias">(function(m){var q=location.search.slice(1).split('&').filter(function(x){return /^(query-\\d+-page|paged|page|page_id|p|cat|tag|author|m|year|monthnum|day|cpage|e-page-[\\w-]+|product-page)=[\\w-]+$/.test(x)}).sort().join('&');if(q&&m[q])location.replace(m[q]+location.hash)})(%s)</script>""";
    private static final DateTimeFormatter RSS = DateTimeFormatter.ofPattern("EEE, dd MMM uuuu HH:mm:ss 'GMT'", Locale.US);
    static String get(Map<String,Object> m, String k, String fallback) { return str(m.get(k), fallback); }
    static String attr(String s) { return s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;"); }
    static String esc(String s) { return Html.escHtml(s); }
    static String fragments(Object ids, Map<String,Object> fragments) {
        return String.join("\n", list(ids).stream().map(id -> str(fragments.get(id), "")).toList());
    }
    static String fill(String html, String path, String title) {
        return replace(rx("(<li[^>]*class=\")([^\"]*)(\"[^>]*>\\s*<a[^>]*href=\"" + java.util.regex.Pattern.quote(path) + "\")"),
            html, m -> m.group(1) + m.group(2) + " current-menu-item current_page_item"
                + m.group(3).replaceFirst("<a", "<a aria-current=\"page\""))
            .replace("<!--WP2CF-TITLE-->", title);
    }
    static String render(Map<String,Object> it, Map<String,Object> site, Map<String,Object> shells,
                         Map<String,Object> fallback, Map<String,Object> fragments, boolean preview) {
        String path = get(it, "permalink", "/");
        var shell = truthy(it.get("fullBody")) ? Map.<String,Object>of()
            : it.get("shell") != null && shells.containsKey(it.get("shell")) ? map(shells.get(it.get("shell"))) : fallback;
        String title = esc(get(it, "title", ""));
        String seo = truthy(it.get("seo")) ? str(it.get("seo")) : "<title>" + esc(get(it, "title", get(site, "name", ""))) + "</title>";
        return "<!doctype html>\n<html lang=\"" + attr(get(it, "lang", get(site, "lang", "en"))) + "\">\n<head>\n<meta charset=\"utf-8\" />\n"
            + (truthy(it.get("queryAliases")) ? QUERY_ALIAS.formatted(Json.encode(it.get("queryAliases"), false, false)) + "\n" : "")
            + (preview ? "<meta name=\"robots\" content=\"noindex, nofollow\" />\n" : "")
            + seo + "\n" + fragments(it.get("head"), fragments) + "\n</head>\n<body class=\"" + attr(get(it, "bodyClass", "")) + "\">\n"
            + fill(get(shell, "before", ""), path, title) + get(it, "body", "") + fill(get(shell, "after", ""), path, title)
            + "\n" + fragments(it.get("foot"), fragments) + "\n</body>\n</html>\n";
    }
    static Path page(Path dist, String path) {
        String rel = trim(path, "/");
        // Permalinks come from an external site or editable frontmatter.
        if (rel.indexOf('\\') >= 0 || rel.indexOf('\0') >= 0 ||
            Arrays.stream(rel.split("/")).anyMatch(s -> s.equals(".") || s.equals("..")))
            throw fail("unsafe permalink: " + path);
        return dist.resolve(rel).resolve("index.html");
    }
    static Map<String,Object> run(Ws ws, boolean preview) {
        Path dist = ws.root.resolve("dist");
        Object siteJson = readJson(ws.data.resolve("site.json"), null);
        if (!(siteJson instanceof Map)) throw fail("no content/_data/site.json — run export first");
        var site = map(siteJson);
        var shells = map(readJson(ws.data.resolve("shells.json"), null));
        var fragments = map(readJson(ws.data.resolve("fragments.json"), null));
        Path pages = ws.content.resolve("pages");
        List<Map<String,Object>> items = new ArrayList<>();
        for (String rel : listFiles(pages).keySet()) {
            if (!rel.endsWith(".html")) continue;
            Object[] parsed = parseFrontmatter(readString(pages.resolve(rel.substring(1))));
            var fm = map(parsed[0]);
            if (!truthy(fm.get("permalink"))) continue;
            page(dist, str(fm.get("permalink")));
            fm.putIfAbsent("body", rtrim((String) parsed[1], "\n"));
            items.add(fm);
        }
        items.sort((a,b) -> strcmp(str(a.get("permalink")), str(b.get("permalink"))));
        Map<String,Integer> counts = new LinkedHashMap<>();
        for (var item : items) if (truthy(item.get("shell"))) counts.merge(str(item.get("shell")), 1, Integer::sum);
        String popular = counts.keySet().stream().max(Comparator.comparingInt(counts::get)).orElse("");
        var fallback = map(shells.get(popular));
        if (Files.isSymbolicLink(dist) || (Files.exists(dist) && !Files.isDirectory(dist))) throw fail("dist must be a directory");
        rrmdir(dist);
        copyTree(ws.pub, dist);
        String base = get(site, "basePath", "/"), name = get(site, "name", "");
        String origin = rtrim(get(site, "origin", ""), "/");
        List<String> urls = new ArrayList<>();
        List<Map<String,Object>> posts = new ArrayList<>();
        for (var it : items) {
            String path = str(it.get("permalink"));
            writeFile(page(dist, path), render(it, site, shells, fallback, fragments, preview));
            if (!find("(?i)<meta[^>]+name=[\"']robots[\"'][^>]+noindex", get(it, "seo", "")) &&
                !truthy(it.get("queryOf")) && !find("/page/\\d+/?$", path)) {
                String modified = get(it, "modified", get(it, "date", ""));
                urls.add("<url><loc>" + esc(origin + encPath(path)) + "</loc>"
                    + (modified.isEmpty() ? "" : "<lastmod>" + modified.substring(0, Math.min(10, modified.length())) + "</lastmod>") + "</url>");
            }
            if ("post".equals(it.get("kind")) && truthy(it.get("date"))) posts.add(it);
        }
        var home = items.stream().filter(i -> base.equals(i.get("permalink"))).findFirst()
            .orElse(items.isEmpty() ? Map.of() : items.getFirst());
        var error = new LinkedHashMap<String,Object>();
        error.put("permalink", "/404/");
        error.put("title", "404 – " + name);
        for (String key : List.of("head", "foot", "lang")) error.put(key, home.get(key));
        error.put("bodyClass", "error404");
        error.put("seo", "<title>" + esc("404 – " + name) + "</title><meta name=\"robots\" content=\"noindex\">");
        error.put("body", "<section class=\"error-404 not-found\" style=\"padding:4rem 1rem;text-align:center\"><h1 class=\"page-title\">404</h1><p>Page not found.</p><p><a href=\""
            + attr(base) + "\">← " + esc(name) + "</a></p></section>");
        writeFile(dist.resolve("404.html"), render(error, site, shells, Map.of(), fragments, preview));
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n";
        writeFile(dist.resolve("sitemap.xml"), xml + "<urlset xmlns=\"http://www.sitemaps.org/schemas/sitemap/0.9\">\n" + String.join("\n", urls) + "\n</urlset>\n");
        posts.sort((a,b) -> strcmp(str(b.get("date")), str(a.get("date"))));
        List<String> rss = new ArrayList<>();
        for (var p : posts.stream().limit(20).toList()) {
            String url = origin + encPath(str(p.get("permalink")));
            rss.add("<item><title>" + esc(get(p, "title", "")) + "</title><link>" + url + "</link><guid>" + url
                + "</guid><pubDate>" + date(str(p.get("date"))) + "</pubDate><description>" + esc(get(p, "excerpt", "")) + "</description></item>");
        }
        writeFile(dist.resolve("feed.xml"), xml + "<rss version=\"2.0\"><channel><title>" + esc(name) + "</title><link>" + esc(origin + base)
            + "</link><description>" + esc(get(site, "description", "")) + "</description>\n" + String.join("\n", rss) + "\n</channel></rss>\n");
        if (preview) appendFile(dist.resolve("_headers"), "\n/*\n  X-Robots-Tag: noindex, nofollow\n");
        String msg = "built " + items.size() + " pages → " + dist + (preview ? " (preview, noindex)" : "");
        log(msg);
        var result = new LinkedHashMap<String,Object>();
        result.put("pages", (long) items.size()); result.put("dist", dist.toString()); result.put("preview", preview);
        result.put("_log", "[wp2cf] " + msg);
        return result;
    }
    private static String date(String input) {
        try { return RSS.format(OffsetDateTime.parse(input).atZoneSameInstant(ZoneOffset.UTC)); } catch (DateTimeException ignored) {}
        try { return RSS.format(LocalDateTime.parse(input.replace(' ', 'T')).atOffset(ZoneOffset.UTC)); } catch (DateTimeException ignored) {}
        try { return RSS.format(LocalDate.parse(input).atStartOfDay(ZoneOffset.UTC)); } catch (DateTimeException ignored) {}
        return RSS.format(Instant.EPOCH.atOffset(ZoneOffset.UTC));
    }
}

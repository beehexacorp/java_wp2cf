package com.beehexa.wp2cf;

import org.jsoup.nodes.Comment;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.beehexa.wp2cf.Util.*;

/**
 * Step 2 — export. Usage: wp2cf export --out <workspace> [--sample] [--max-pages 5000] [--concurrency 6] [--no-crawl]
 * --sample: only 3 pages (homepage, one content page, one listing page) — a quick demo of the migrated site.
 * REST metadata + crawl of every public URL. Each URL becomes content/pages/<path>.html = frontmatter (metadata,
 * SEO head, shell + fragment ids) + the page's main content HTML. Theme chrome (header/sidebar/footer) is
 * deduplicated into content/_data/shells.json, CSS/JS into fragments.json. Same-site assets go to public/.
 */
public final class Export {
    static final String DROP_SCRIPT = "(?i)wp-emoji|emoji-release|comment-reply|contact-form-7|wpcf7|recaptcha|grecaptcha|hcaptcha|turnstile|admin-bar|stats\\.wp\\.com|akismet|wpforms|gravityforms|gform|ninja-forms|fluentform|wp-api-fetch|wp\\.apiFetch\\.nonce|wpApiSettings|speculationrules|jetpack-stats|_stq\\b";
    static final String NAV_STATE = "\\b(current-menu-item|current_page_item|current-menu-ancestor|current-menu-parent|current_page_parent|current_page_ancestor|current-cat|current-post-ancestor)\\b";
    static final String SEO_SEL = "head title, head meta[name=description], head meta[name=robots], head meta[name^=\"twitter:\"], head meta[property^=\"og:\"], head meta[property^=\"article:\"], head link[rel=canonical], head link[rel=alternate][hreflang], head link[rel=prev], head link[rel=next], script[type=\"application/ld+json\"]";
    static final String HEAD_KEEP = "link[rel=stylesheet], link[rel=preload], link[rel=preconnect], link[rel=dns-prefetch], link[rel=icon], link[rel=\"shortcut icon\"], link[rel=apple-touch-icon], link[rel=modulepreload], style, script, noscript, meta[name=viewport], meta[name=theme-color], meta[name=\"google-site-verification\"], meta[name=\"facebook-domain-verification\"]";
    static final String STRIP_SEL = "#wpadminbar, link[rel=EditURI], link[rel=wlwmanifest], link[rel=pingback], link[rel=shortlink], link[rel=\"https://api.w.org/\"], link[rel=profile], meta[name=generator], link[type=\"application/json+oembed\"], link[type=\"text/xml+oembed\"], link[rel=alternate][type=\"application/rss+xml\"], link[rel=alternate][type=\"application/atom+xml\"]";
    static final String TEMPLATE_CLASS = "^(home|blog|archive|category|tag|author|date|search|single|page|attachment|error404|single-[a-z-]+|page-template[\\w-]*|post-type-archive[\\w-]*|[\\w-]*sidebar[\\w-]*|elementor-template[\\w-]*|elementor-page|wp-custom-logo|wp-embed-responsive)$";

    // ---- state shared by the steps ----
    Ws ws;
    Map<String, Object> survey, crawl;
    String origin, basePath;
    List<String> hosts;
    Assets assets;
    final Map<String, Map<String, Object>> meta = new LinkedHashMap<>(); // path => REST record
    final Map<String, Object> terms = new LinkedHashMap<>();
    final Map<Object, Map<String, Object>> mediaById = new LinkedHashMap<>();
    final Map<String, String> noscripts = new HashMap<>();
    final LinkedHashMap<String, Object> shells = new LinkedHashMap<>();
    final LinkedHashMap<String, Object> fragments = new LinkedHashMap<>();
    Map<String, String> queryOld = new LinkedHashMap<>();
    final Map<String, String> queryTarget = new LinkedHashMap<>();

    /** One prepared page. */
    static final class Prep {
        Document doc;
        String seo, title, pageTitle, bodyClass, lang;
        List<String> head = new ArrayList<>(), foot = new ArrayList<>(), forms = new ArrayList<>();
        String body, shellId;
    }

    public static void run(String[] argv) { new Export().main(argv); }

    @SuppressWarnings("unchecked")
    void main(String[] argv) {
        Map<String, Object> a = args(argv);
        if (opt(a, "out") == null) throw fail("usage: export --out <dir>", 2);
        ws = new Ws(realpath(opt(a, "out")));
        survey = (Map<String, Object>) readJson(ws.survey, null);
        if (survey == null) throw fail("run survey first");
        if (Boolean.FALSE.equals(survey.get("isWordPress"))) throw fail("not a WordPress site (see " + ws.survey + ")", 3);
        int MAX = (int) lng(a.get("max-pages"), 5000);
        int CONC = (int) lng(a.get("concurrency"), 6);
        if (MAX < 1 || CONC < 1) throw fail("--max-pages and --concurrency must be at least 1", 2);
        boolean SAMPLE = flag(a, "sample");
        origin = str(survey.get("origin"));
        hosts = new ArrayList<>();
        for (Object h : list(survey.get("hosts"))) hosts.add(str(h));
        String input = str(survey.get("input"));
        String inputUrl = input.startsWith("http") ? input : "https://" + input;
        Url iu = parseUrl(inputUrl);
        String ip = iu != null && iu.path != null && !iu.path.isEmpty() ? iu.path : "/";
        Url home = parseUrl(str(survey.get("homeUrl"), inputUrl));
        if (!ip.endsWith("/") && home != null && (ip + "/").equals(home.path)) {
            inputUrl = str(survey.get("homeUrl"));
            ip = home.path;
        }
        basePath = ip.replaceFirst("[^/]*$", "");
        if (basePath.isEmpty()) basePath = "/";
        assets = new Assets(origin, hosts, ws.pub, Math.min(CONC, 8), basePath);
        terms.put("categories", new ArrayList<>());
        terms.put("tags", new ArrayList<>());
        terms.put("authors", new ArrayList<>());

        // ---------- 1. REST metadata ----------
        String rest = str(survey.get("rest"));
        boolean hasRest = truthy(survey.get("rest"));
        String itemFields = "id,type,date,date_gmt,modified,modified_gmt,slug,status,link,title,excerpt,author,featured_media,categories,tags,parent,menu_order,template,comment_status";
        if (hasRest && !SAMPLE) {
            for (Object tv : list(survey.get("types"))) {
                Map<String, Object> t = map(tv);
                Object n = map(survey.get("counts")).get(str(t.get("rest_base")));
                if (!(n instanceof Long ln) || ln <= 0) continue;
                List<Object> items = restAll("/wp/v2/" + t.get("rest_base"), itemFields);
                log("REST " + t.get("rest_base") + ": " + items.size());
                addMeta(items, str(t.get("rest_base")));
            }
            terms.put("categories", restAll("/wp/v2/categories", "id,name,slug,description,parent,count,link"));
            terms.put("tags", restAll("/wp/v2/tags", "id,name,slug,description,count,link"));
            terms.put("authors", restAll("/wp/v2/users", "id,name,slug,description,link"));
            addMedia(restAll("/wp/v2/media", "id,source_url,alt_text,media_details")); // every generated size, so srcset/lightbox links keep working
            log(list(terms.get("categories")).size() + " categories, " + list(terms.get("tags")).size() + " tags, " + list(terms.get("authors")).size() + " authors, " + mediaById.size() + " media");
        } else if (hasRest) {
            addMeta(restOne("/wp/v2/posts", "per_page=2&_fields=" + itemFields), "posts");
            if (meta.isEmpty()) {
                List<Object> pg = new ArrayList<>();
                for (Object x : restOne("/wp/v2/pages", "per_page=5&_fields=" + itemFields)) if (!basePath.equals(sitePath(str(map(x).get("link")), origin, hosts))) pg.add(x);
                addMeta(pg.subList(0, Math.min(2, pg.size())), "pages");
            }
            List<Object> cats = new ArrayList<>();
            for (Object c : restOne("/wp/v2/categories", "per_page=100&orderby=count&order=desc&_fields=id,name,slug,description,parent,count,link"))
                if (lng(map(c).get("count"), 0) > 0) cats.add(c);
            terms.put("categories", cats);
            String tagIds = ids("tags"), authorIds = ids("author"), mediaIds = ids("featured_media");
            if (!tagIds.isEmpty()) terms.put("tags", restOne("/wp/v2/tags", "include=" + tagIds + "&_fields=id,name,slug,description,count,link"));
            if (!authorIds.isEmpty()) terms.put("authors", restOne("/wp/v2/users", "include=" + authorIds + "&_fields=id,name,slug,description,link"));
            if (!mediaIds.isEmpty()) addMedia(restOne("/wp/v2/media", "include=" + mediaIds + "&_fields=id,source_url,alt_text,media_details"));
        }

        // ---------- 2. Crawl (raw HTML kept in migration/raw → rerun later steps with --no-crawl) ----------
        Path crawlFile = ws.m("crawl.json");
        crawl = flag(a, "no-crawl") ? (Map<String, Object>) readJson(crawlFile, null) : null;
        if (crawl == null || crawl.isEmpty()) crawl = doCrawl(SAMPLE, MAX, CONC, crawlFile);
        Map<String, Object> pagesRaw = map(crawl.get("pages"));
        List<String> pagePaths = new ArrayList<>(pagesRaw.keySet());
        log("crawl: " + pagePaths.size() + " pages (" + map(crawl.get("queries")).size() + " from query URLs), " + list(crawl.get("redirects")).size() + " redirects, " + list(crawl.get("failures")).size() + " failures");

        // ---------- 3. Split every page into: head/foot fragments, theme shell, editable content ----------
        for (Map.Entry<String, Object> e : map(crawl.get("queries")).entrySet()) queryOld.put(e.getKey(), str(e.getValue()));
        for (Map.Entry<String, String> e : queryOld.entrySet()) queryTarget.put(e.getValue(), e.getKey());
        for (Map.Entry<String, Object> e : map(crawl.get("aliases")).entrySet()) queryTarget.put(e.getKey(), str(e.getValue()));
        for (Object r : list(crawl.get("redirects"))) {
            List<Object> rr = list(r);
            String from = str(rr.get(0)), to = str(rr.get(1));
            if (from.contains("?") && to != null && to.startsWith("/")) queryTarget.put(from, to);
        }

        // group pages by template, find the content root of each template by diffing 3 spread-out samples
        LinkedHashMap<String, List<String>> groups = new LinkedHashMap<>();
        for (String p : pagePaths) {
            Matcher m = rx("<body[^>]*class=[\"']([^\"']*)[\"']").matcher(readRaw(p));
            String cls = m.find() ? m.group(1) : "";
            groups.computeIfAbsent(templateKey(trim(cls.replaceAll("\\s+", " "))), k -> new ArrayList<>()).add(p);
        }
        Map<String, List<Object[]>> rootPath = new HashMap<>();
        for (Map.Entry<String, List<String>> g : groups.entrySet()) {
            List<String> ps = g.getValue();
            if (ps.size() < 2) { rootPath.put(g.getKey(), null); continue; }
            List<String> picks = new ArrayList<>(new LinkedHashSet<>(List.of(ps.get(0), ps.get(ps.size() / 2), ps.get(ps.size() - 1))));
            List<Prep> S = new ArrayList<>();
            for (String p : picks) S.add(prepare(p));
            List<List<Object[]>> diffs = new ArrayList<>();
            for (int i = 1; i < S.size(); i++) diffPaths(S.get(0), S.get(0).doc.body(), S.get(i), S.get(i).doc.body(), new ArrayList<>(), diffs);
            rootPath.put(g.getKey(), diffs.isEmpty() ? null : lca(diffs));
        }

        Set<String> refs = new HashSet<>();
        for (Object r : list(map(crawl.get("sample")).get("references"))) refs.add(str(r));
        LinkedHashMap<String, Prep> pages = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> g : groups.entrySet()) {
            for (String p : g.getValue()) {
                if (refs.contains(p)) continue; // sample references only helped find the shell
                Prep P = prepare(p);
                Document doc = P.doc;
                List<Object[]> rp = rootPath.get(g.getKey());
                Element node = rp != null && !rp.isEmpty() ? nodeAt(doc, rp) : null; // PHP: [] is falsy
                if (node == null) node = mainFallback(doc);
                String shellId = null, body;
                if (node == doc.body()) body = Html.inner(doc.body());
                else {
                    body = Html.outer(node);
                    node.replaceWith(new Comment("WP2CF-CONTENT"));
                    String norm = normalize(Html.inner(doc.body()), P.pageTitle);
                    int at = norm.indexOf("<!--WP2CF-CONTENT-->");
                    String before = at >= 0 ? norm.substring(0, at) : norm, after = at >= 0 ? norm.substring(at + "<!--WP2CF-CONTENT-->".length()) : "";
                    shellId = hash36(before + after);
                    if (!shells.containsKey(shellId)) {
                        Map<String, Object> sh = new LinkedHashMap<>();
                        sh.put("before", before); sh.put("after", after); sh.put("sample", p);
                        shells.put(shellId, sh);
                        assets.collect(before + after, urlOfPage(p));
                    }
                }
                body = relativize(body, hosts);
                assets.collect(body, urlOfPage(p));
                P.doc = null;
                P.body = body;
                P.shellId = shellId;
                pages.put(p, P);
            }
        }

        // ---------- 4. Write content ----------
        rrmdir(ws.content.resolve("pages"));
        // sample: links to pages that were not migrated go to the live site, so the demo has no dead links
        Set<String> migrated = new HashSet<>();
        for (String p : pages.keySet()) { String k = rtrim(p, "/"); migrated.add(k.isEmpty() ? "/" : k); }
        boolean isSample = truthy(crawl.get("sample"));
        Function<String, String> toOrigin = html -> {
            if (!isSample) return html;
            return replace(rx("(href=[\"'])(/(?!/)[^\"'#?]*)"), html, m -> {
                String d = rawurldecode(m.group(2));
                String k = rtrim(d, "/");
                return assets.isAsset(d) || migrated.contains(k.isEmpty() ? "/" : k) ? m.group() : m.group(1) + origin + m.group(2);
            });
        };
        for (Object shv : shells.values()) {
            Map<String, Object> sh = map(shv);
            sh.put("before", toOrigin.apply(restoreNoscript(str(sh.get("before")))));
            sh.put("after", toOrigin.apply(restoreNoscript(str(sh.get("after")))));
        }
        for (Prep c : pages.values()) { c.body = toOrigin.apply(restoreNoscript(c.body)); c.seo = restoreNoscript(c.seo); }
        for (Object shv : shells.values()) assets.collect(str(map(shv).get("before")) + str(map(shv).get("after")), urlOfPage(str(map(shv).get("sample"), "/"))); // noscript contents were hidden while collecting
        pages.forEach((p, c) -> assets.collect(c.body, urlOfPage(p)));
        Map<String, String> catById = column(terms.get("categories")), tagById = column(terms.get("tags")), userById = column(terms.get("authors"));
        // per base page: old query string -> new location (build sends visitors of the old URL there)
        Map<String, LinkedHashMap<String, Object>> aliasesByBase = new LinkedHashMap<>();
        for (String from : queryTarget.keySet()) {
            String[] bk = from.split("\\?", 2);
            String b = bk[0], key = bk.length > 1 ? bk[1] : "";
            String t = resolveQuery(from);
            if (t != null && !t.equals(b)) aliasesByBase.computeIfAbsent(b, k -> new LinkedHashMap<>()).put(key, t);
        }
        List<Map<String, Object>> index = new ArrayList<>();
        Set<String> usedFiles = new HashSet<>();
        for (Map.Entry<String, Prep> e : pages.entrySet()) {
            String p = e.getKey();
            Prep c = e.getValue();
            Map<String, Object> m = meta.get(p);
            Map<String, Object> fm = new LinkedHashMap<>();
            fm.put("permalink", p);
            fm.put("kind", m != null ? m.get("type") : kindOf(c.bodyClass));
            fm.put("title", c.pageTitle != null && !c.pageTitle.isEmpty() && !c.pageTitle.equals("0") ? c.pageTitle : c.title);
            fm.put("id", m != null ? m.get("id") : null);
            fm.put("date", m != null && truthy(m.get("date_gmt")) ? str(m.get("date_gmt")) + "Z" : null);
            fm.put("modified", m != null && truthy(m.get("modified_gmt")) ? str(m.get("modified_gmt")) + "Z" : null);
            fm.put("author", m != null && truthy(m.get("author")) ? userById.get(str(m.get("author"))) : null);
            fm.put("categories", m != null && truthy(m.get("categories")) ? slugs(m.get("categories"), catById) : null);
            fm.put("tags", m != null && truthy(m.get("tags")) ? slugs(m.get("tags"), tagById) : null);
            if (m != null && truthy(m.get("excerpt"))) {
                String ex = textOf(str(map(m.get("excerpt")).get("rendered"), ""));
                fm.put("excerpt", ex.codePointCount(0, ex.length()) > 400 ? ex.substring(0, ex.offsetByCodePoints(0, 400)) : ex);
            } else fm.put("excerpt", null);
            fm.put("featuredImage", m != null && truthy(m.get("featured_media")) && mediaById.containsKey(m.get("featured_media")) ? mediaById.get(m.get("featured_media")).get("src") : null);
            fm.put("parent", m != null && truthy(m.get("parent")) ? m.get("parent") : null);
            fm.put("menuOrder", m != null && truthy(m.get("menu_order")) ? m.get("menu_order") : null);
            fm.put("forms", c.forms.isEmpty() ? null : c.forms);
            fm.put("queryOf", queryOld.get(p)); // this page was /base/?query on the old site
            fm.put("queryAliases", aliasesByBase.get(p));
            fm.put("lang", c.lang);
            fm.put("bodyClass", c.bodyClass);
            fm.put("shell", c.shellId);
            fm.put("fullBody", c.shellId == null ? true : null);
            fm.put("head", c.head);
            fm.put("foot", c.foot);
            fm.put("seo", c.seo == null || c.seo.isEmpty() || c.seo.equals("0") ? null : c.seo); // raw: absolute URLs stay valid after DNS cutover
            String trimmed = trim(p, "/");
            String name = trimmed.isEmpty() || trimmed.equals("0") ? "index" : trimmed, file = name;
            for (int n = 2; !usedFiles.add(file.toLowerCase(Locale.ROOT)); n++) file = name + "~" + n;
            writeFile(ws.content.resolve("pages/" + file + ".html"), frontmatter(fm, c.body));
            Map<String, Object> ix = new LinkedHashMap<>();
            ix.put("permalink", p); ix.put("kind", fm.get("kind")); ix.put("title", fm.get("title")); ix.put("date", fm.get("date"));
            ix.put("forms", (long) c.forms.size()); ix.put("shell", fm.get("shell"));
            index.add(ix);
        }
        writeJson(ws.data.resolve("shells.json"), shells);
        writeJson(ws.data.resolve("fragments.json"), fragments);
        writeJson(ws.data.resolve("taxonomies.json"), terms);
        Map<String, Object> site = new LinkedHashMap<>();
        site.put("name", survey.get("name")); site.put("description", survey.get("description")); site.put("origin", origin);
        site.put("lang", survey.get("lang")); site.put("basePath", basePath); site.put("exportedAt", gmdateC());
        writeJson(ws.data.resolve("site.json"), site);
        index.sort((x, y) -> strcmp(str(x.get("permalink")), str(y.get("permalink"))));
        writeJson(ws.m("index.json"), index);
        writeJson(ws.m("redirects.json"), crawl.get("redirects"));
        writeJson(ws.m("failures.json"), crawl.get("failures"));

        // ---------- 5. Assets ----------
        log("downloading assets (" + assets.queue.size() + " queued)…");
        assets.flush();
        Map<String, Object> aj = new LinkedHashMap<>();
        aj.put("summary", assets.summary()); aj.put("problems", assets.problems());
        writeJson(ws.m("assets.json"), aj);
        Map<String, Object> kinds = new LinkedHashMap<>();
        for (Map<String, Object> i : index) kinds.put(str(i.get("kind")), lng(kinds.get(str(i.get("kind"))), 0) + 1);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("pages", (long) pages.size());
        result.put("kinds", kinds);
        result.put("templates", (long) groups.size());
        result.put("shells", (long) shells.size());
        result.put("fragments", (long) fragments.size());
        result.put("redirects", (long) list(crawl.get("redirects")).size());
        result.put("failures", (long) list(crawl.get("failures")).size());
        result.put("queryPages", queryOld.keySet().stream().filter(pages::containsKey).count());
        result.put("crawlTruncated", crawl.containsKey("truncated") && crawl.get("truncated") != null ? crawl.get("truncated") : 0L);
        result.put("restItemsNotCrawled", isSample ? 0L : meta.keySet().stream().filter(p -> !pages.containsKey(p)).count());
        Object targets = map(crawl.get("sample")).get("targets");
        result.put("sample", targets);
        result.put("assets", assets.summary());
        result.put("pagesWithForms", index.stream().filter(i -> lng(i.get("forms"), 0) > 0).count());
        writeJson(ws.m("export.json"), result);
        System.out.println(Json.encode(result, true, false));
    }

    // ---------- REST ----------
    String restUrl(String route, String q) {
        String rest = str(survey.get("rest"));
        if (!truthy(survey.get("rest"))) return null;
        if (rest.contains("rest_route=")) return origin + "/?rest_route=" + route + (q.isEmpty() ? "" : "&" + q);
        return rtrim(rest, "/") + route + (q.isEmpty() ? "" : "?" + q);
    }
    @SuppressWarnings("unchecked")
    List<Object> restAll(String route, String fields) {
        List<Object> out = new ArrayList<>();
        for (int page = 1; page < 1000; page++) {
            Object[] dh;
            try { dh = httpJson(restUrl(route, "per_page=100&page=" + page + (fields != null ? "&_fields=" + fields : ""))); }
            catch (HttpError e) { if (e.status == 400 || page > 1) break; log("REST " + route + ": " + e.getMessage()); break; }
            List<Object> d = list(dh[0]);
            out.addAll(d);
            long pages = lng(((Map<String, String>) dh[1]).getOrDefault("x-wp-totalpages", "1"), 1);
            if (page >= pages || d.isEmpty()) break;
        }
        return out;
    }
    List<Object> restOne(String route, String q) {
        try { Object d = httpJson(restUrl(route, q))[0]; return d == null ? new ArrayList<>() : list(d); } catch (RuntimeException e) { return new ArrayList<>(); }
    }
    void addMeta(List<Object> items, String restBase) {
        for (Object it : items) {
            Map<String, Object> m = map(it);
            String link = str(m.get("link"));
            String p = truthy(link) ? sitePath(link, origin, hosts) : null;
            if (p != null && !p.isEmpty() && !p.equals("0")) {
                Map<String, Object> x = new LinkedHashMap<>(m);
                x.putIfAbsent("rest_base", restBase);
                meta.put(p, x);
            }
        }
    }
    void addMedia(List<Object> l) {
        for (Object o : l) {
            Map<String, Object> m = map(o);
            Map<String, Object> x = new LinkedHashMap<>();
            String src = str(m.get("source_url"), "");
            String sp = sitePath(src, origin, hosts);
            x.put("src", sp != null ? sp : src);
            x.put("alt", m.get("alt_text") != null ? m.get("alt_text") : "");
            mediaById.put(m.get("id"), x);
            assets.collect(Json.encode(m), origin);
        }
    }
    String ids(String k) {
        LinkedHashSet<String> v = new LinkedHashSet<>();
        for (Map<String, Object> m : meta.values()) {
            Object x = m.get(k);
            for (Object y : x instanceof List<?> l ? l : x == null ? List.of() : List.of(x)) if (truthy(y)) v.add(str(y));
        }
        return String.join(",", v);
    }

    // ---------- crawl ----------
    Map<String, Object> doCrawl(boolean SAMPLE, int MAX, int CONC, Path crawlFile) {
        String SKIP = "^/(wp-admin|wp-login\\.php|wp-json|xmlrpc\\.php|wp-cron\\.php|wp-signup\\.php|wp-activate\\.php|cgi-bin)|/(feed|trackback)/?$|/amp/?$";
        List<String> queue = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int[] truncated = {0};
        LinkedHashMap<String, String> queries = new LinkedHashMap<>();
        java.util.function.Consumer<String> enqueue = p -> {
            if (p == null || p.isEmpty() || p.equals("0") || seen.contains(p)) return;
            if (!p.startsWith(basePath) || find(SKIP, p) || assets.isAsset(p)) return;
            if (seen.size() >= MAX) { truncated[0]++; return; }
            seen.add(p);
            queue.add(p);
        };
        // query-string URLs that select content (?query-9-page=2, ?paged=2, ?page_id=5 …): crawled at their original
        // URL, stored under a static path (queries: static path => old URL)
        java.util.function.Consumer<Map<String, String>> enqueueQuery = q -> {
            if (q == null || seen.contains(q.get("to")) || !q.get("base").startsWith(basePath) || find(SKIP, q.get("base"))) return;
            queries.put(q.get("to"), q.get("from"));
            enqueue.accept(q.get("to"));
        };
        Map<String, Object> c = new LinkedHashMap<>();
        LinkedHashMap<String, Object> pages = new LinkedHashMap<>();
        LinkedHashMap<String, Object> aliases = new LinkedHashMap<>();
        List<Object> redirects = new ArrayList<>(), failures = new ArrayList<>();
        c.put("pages", pages); c.put("queries", queries); c.put("aliases", aliases); c.put("redirects", redirects); c.put("failures", failures);
        if (SAMPLE) {
            // targets = homepage + one content page + one listing page; references = one more page of the same
            // templates, fetched only so the theme shell can be found by diffing (they are not exported)
            java.util.function.Predicate<String> isListing = p -> find("/(category|tag|author)/|/page/\\d+/?$", p);
            List<String> content = meta.keySet().stream().filter(p -> !p.equals(basePath)).toList();
            List<String> fromSitemap = new ArrayList<>();
            for (Object o : list(survey.get("sitemapPaths"))) { String p = str(o); if (!p.equals(basePath) && p.startsWith(basePath)) fromSitemap.add(p); }
            List<String> cp = !content.isEmpty() ? content : fromSitemap.stream().filter(isListing.negate()).toList();
            List<String> contentPicks = cp.subList(0, Math.min(2, cp.size()));
            List<String> catLinks = new ArrayList<>();
            for (Object t : list(terms.get("categories"))) { String p = sitePath(str(map(t).get("link"), ""), origin, hosts); if (p != null && !p.isEmpty() && !p.equals("0")) catLinks.add(p); }
            List<String> lp = !catLinks.isEmpty() ? catLinks : fromSitemap.stream().filter(isListing).toList();
            List<String> listingPicks = new ArrayList<>(lp.subList(0, Math.min(2, lp.size())));
            if (listingPicks.isEmpty() && !content.isEmpty()) listingPicks.add(basePath + "page/2/");
            List<Object> targets = new ArrayList<>(), references = new ArrayList<>();
            for (String x : Arrays.asList(basePath, contentPicks.size() > 0 ? contentPicks.get(0) : null, listingPicks.size() > 0 ? listingPicks.get(0) : null)) if (truthy(x)) targets.add(x);
            for (String x : Arrays.asList(contentPicks.size() > 1 ? contentPicks.get(1) : null, listingPicks.size() > 1 ? listingPicks.get(1) : null)) if (truthy(x)) references.add(x);
            Map<String, Object> sample = new LinkedHashMap<>();
            sample.put("targets", targets); sample.put("references", references);
            c.put("sample", sample);
            log("sample: " + String.join(" , ", targets.stream().map(Util::str).toList()) + " (refs: " + (references.isEmpty() ? "none" : String.join(" , ", references.stream().map(Util::str).toList())) + ")");
            for (Object p : targets) enqueue.accept(str(p));
            for (Object p : references) enqueue.accept(str(p));
        } else {
            enqueue.accept(basePath);
            for (String p : new ArrayList<>(meta.keySet())) enqueue.accept(p);
            for (Object p : list(survey.get("sitemapPaths"))) enqueue.accept(str(p));
            for (Object u : list(survey.get("sitemapQueries"))) enqueueQuery.accept(queryPath(str(u), origin, hosts));
            for (String k : List.of("categories", "tags", "authors")) for (Object t : list(terms.get(k))) enqueue.accept(sitePath(str(map(t).get("link"), ""), origin, hosts));
        }
        try { Files.createDirectories(ws.raw); } catch (Exception e) { throw new RuntimeException(e); }
        int done = 0;
        Pattern linkRe = rx("(?:href|src)=[\"']([^\"'#]+)[^\"']*[\"']");
        while (!queue.isEmpty()) {
            List<String> batch = new ArrayList<>(queue);
            queue.clear();
            for (int i = 0; i < batch.size(); i += 60) {
                List<String> chunk = batch.subList(i, Math.min(batch.size(), i + 60));
                LinkedHashMap<String, String> urls = new LinkedHashMap<>();
                for (String p : chunk) {
                    String old = queries.getOrDefault(p, p);
                    String[] pq = old.split("\\?", 2);
                    urls.put(p, origin + encPath(pq[0]) + (old.contains("?") ? "?" + pq[1] : ""));
                }
                Map<String, Resp> res = httpMany(urls, CONC, 3);
                for (String p : chunk) {
                    Resp r = res.get(p);
                    String old = queries.getOrDefault(p, p), url = urls.get(p);
                    if (r.status == 0) { failures.add(listOf(old, "error")); continue; }
                    String finalPath = sitePath(r.url, origin, hosts);
                    Map<String, String> finalQ = queryPath(r.url, origin, hosts);
                    String finalOld = finalQ != null ? finalQ.get("from") : finalPath;
                    if (!Objects.equals(finalOld, old)) { // e.g. ?p=12 → /hello-world/ on a site with pretty permalinks
                        redirects.add(listOf(old, truthy(finalOld) ? finalOld : r.url, 301L));
                        if (finalQ != null) enqueueQuery.accept(finalQ); else enqueue.accept(finalPath);
                        continue;
                    }
                    if (!r.ok) { failures.add(listOf(old, (long) r.status)); continue; }
                    if (!r.headers.getOrDefault("content-type", "").contains("text/html")) continue;
                    String file = hash36(p) + ".html";
                    writeBytes(ws.raw.resolve(file), r.body);
                    pages.put(p, file);
                    if (!SAMPLE) {
                        for (String raw : all(linkRe, r.text(), 1)) { // links + iframes (WP post embeds)
                            raw = raw.replace("&amp;", "&");
                            if (!raw.contains("?")) enqueue.accept(sitePath(raw, url, hosts));
                            else {
                                Map<String, String> q = queryPath(raw, url, hosts);
                                if (q != null) enqueueQuery.accept(q); else enqueue.accept(sitePath(raw, url, hosts));
                            }
                        }
                    }
                    if (++done % 50 == 0) log("crawled " + done + ", queued " + queue.size() + ", seen " + seen.size());
                }
            }
        }
        // a query the old site ignored (same main content as its base page) is not a page of its own: keep it as an
        // alias of the base page — a static host serves the base page for it anyway
        for (Map.Entry<String, String> e : new ArrayList<>(queries.entrySet())) {
            String to = e.getKey(), from = e.getValue(), b = from.split("\\?")[0];
            if (!pages.containsKey(to)) continue;
            if (pages.containsKey(b) && mainText(str(pages.get(to))).equals(mainText(str(pages.get(b))))) {
                aliases.put(from, b);
                pages.remove(to);
                queries.remove(to);
            }
        }
        queries.keySet().removeIf(to -> !pages.containsKey(to));
        c.put("truncated", (long) truncated[0]);
        if (truncated[0] > 0) log("WARNING: crawl stopped at --max-pages " + MAX + ": " + truncated[0] + " more URLs were found and NOT exported — rerun with a higher --max-pages");
        writeJson(crawlFile, c);
        return c;
    }

    String mainText(String file) {
        Document d = Html.parse(readString(ws.raw.resolve(file)));
        for (Element n : Html.qsa(d, "script, style, noscript, form")) n.remove();
        // text plus image/link/embed targets (query strings dropped), so a page 2 with other images but the same
        // captions is not mistaken for page 1
        List<String> refs = new ArrayList<>();
        for (Element n : Html.qsa(d, "img[src], img[data-src], source[srcset], a[href], iframe[src], video[src]"))
            for (String k : List.of("src", "data-src", "srcset", "href")) if (n.hasAttr(k)) refs.add(rx("\\?[^\\s,]*").matcher(n.attr(k)).replaceAll(""));
        refs.sort(Util::phpCompare); // sort() with SORT_REGULAR
        return squashU(d.body() != null ? Html.textContent(d.body()) : "") + "\n" + String.join("\n", new LinkedHashSet<>(refs));
    }

    // ---------- noscript placeholders ----------
    // PHP's HTML5 parser runs with scripting OFF, so a <noscript> in <head> that holds an <img> ends the head early.
    // Each <noscript> is swapped for an inert <template> placeholder before parsing and restored when writing; the Java
    // edition keeps the same step so both editions produce the same DOM and the same files.
    String hideNoscript(String html) {
        return replace(rx("(<script\\b.*?</script>)|(<noscript\\b[^>]*>.*?</noscript>)", Pattern.CASE_INSENSITIVE | Pattern.DOTALL), html, m -> {
            if (m.group(1) != null) return m.group(1);
            String id = hash36(m.group(2));
            noscripts.put(id, m.group(2));
            return "<template data-wp2cf-ns=\"" + id + "\"></template>";
        });
    }
    String restoreNoscript(String html) {
        if (html.contains(" space=\"")) html = rx("(?i)(<(?:svg|text|tspan|style|script|pre)\\b[^>]*?)\\sspace=\"(preserve|default)\"").matcher(html).replaceAll("$1 xml:space=\"$2\"");
        if (!html.contains("data-wp2cf-ns=")) return html;
        return replace(rx("<template data-wp2cf-ns=\"([a-z0-9]+)\"></template>"), html, m -> noscripts.getOrDefault(m.group(1), ""));
    }
    String readRaw(String p) { return hideNoscript(readString(ws.raw.resolve(str(map(crawl.get("pages")).get(p))))); }

    String urlOfPage(String p) { return origin + encPath(queryOld.getOrDefault(p, p).split("\\?", 2)[0]); }

    String frag(String html, String base) {
        String h = trim(relativize(restoreNoscript(html), hosts));
        if (h.isEmpty()) return null;
        String id = hash36(h);
        fragments.putIfAbsent(id, h);
        assets.collect(h, base);
        return id;
    }

    String resolveQuery(String from) {
        String t = queryTarget.get(from);
        if (t != null && t.contains("?")) t = queryTarget.get(t);
        return t != null && !t.isEmpty() && !t.contains("?") ? t : null;
    }

    /** Parse + clean one page; pull SEO tags and CSS/JS out of the DOM. Deterministic (same input → same DOM). */
    Prep prepare(String p) {
        Document doc = Html.parse(readRaw(p));
        for (Element n : Html.qsa(doc, STRIP_SEL)) n.remove();
        List<String> forms = new ArrayList<>();
        for (Element f : Html.qsa(doc, "form")) {
            String kind = (Html.matches(f, ".search-form, [role=search]") || !Html.qsa(f, "input[name=s]").isEmpty()) ? "search" : (Html.matches(f, ".comment-form, #commentform") ? "comment" : "form");
            if (kind.equals("comment")) { Element r = Html.closest(f, "#respond, .comment-respond"); (r != null ? r : f).remove(); continue; }
            if (!kind.equals("search")) for (Element h : Html.qsa(f, "input[type=hidden]")) h.remove(); // nonces/post ids: useless statically, break dedupe
            String idv = Html.attrOr(f, "id");
            if (!truthy(idv)) idv = Html.attrOr(f, "class");
            if (!truthy(idv)) idv = Html.attrOr(f, "action");
            if (!truthy(idv)) idv = "";
            forms.add(kind + ":" + substrBytes(idv, 60));
            f.attr("data-wp2cf-form", kind);
        }
        // links like ?query-9-page=2 would serve the base page on a static host → point them at the exported page
        String pageUrl = urlOfPage(p);
        for (Element el : Html.qsa(doc, "a[href*=\"?\"]")) {
            String href = el.attr("href");
            Map<String, String> q = queryPath(href.replace("&amp;", "&"), pageUrl, hosts);
            String t = q != null ? resolveQuery(q.get("from")) : null;
            if (t != null) { Url r = resolveUrl(href, pageUrl); el.attr("href", t + (r != null && r.fragment != null ? "#" + r.fragment : "")); }
        }
        for (Element n : Html.qsa(doc, "[data-nonce], [data-wp-nonce]")) { n.removeAttr("data-nonce"); n.removeAttr("data-wp-nonce"); }
        Prep P = new Prep();
        List<Element> seoEls = Html.qsa(doc, SEO_SEL);
        List<String> seo = new ArrayList<>();
        for (Element e : seoEls) seo.add(Html.outer(e));
        P.seo = String.join("\n", seo);
        Element title = Html.qs(doc, "head title");
        P.title = trim(title != null ? Html.textContent(title) : "");
        for (Element n : Html.qsa(doc, SEO_SEL)) n.remove();
        if (doc.head() != null) for (Element c : Html.kids(doc.head())) if (Html.matches(c, HEAD_KEEP)) { String id = keep(c, pageUrl); if (id != null) P.head.add(id); }
        // scripts/styles in <body> become foot fragments (order kept); removed from the DOM so shells stay clean
        for (Element el : Html.qsa(doc, "body script, body style, body link[rel=stylesheet]")) {
            if (Html.matches(el, "script[type=\"application/ld+json\"]")) continue;
            String id = keep(el, pageUrl);
            if (id != null) P.foot.add(id);
            el.remove();
        }
        Map<String, Object> m = meta.get(p);
        String pt = m != null ? textOf(str(map(m.get("title")).get("rendered"), "")) : "";
        if (!truthy(pt)) { Element h1 = Html.qs(doc, "h1"); pt = trim(h1 != null ? Html.textContent(h1) : ""); }
        P.pageTitle = pt;
        P.doc = doc;
        P.forms = forms;
        P.bodyClass = trim(Html.attrOr(doc.body(), "class").replaceAll("\\s+", " "));
        String lang = doc.children().isEmpty() ? null : Html.attr(doc.child(0), "lang");
        P.lang = truthy(lang) ? lang : null;
        return P;
    }
    /** drop by src (external) or by id + opening code (inline) — never by a word buried in a config object */
    String keep(Element el, String pageUrl) {
        if (el.tagName().equals("script")) {
            String src = Html.attr(el, "src");
            String probe = truthy(src) ? src : Html.attrOr(el, "id") + " " + substrBytes(Html.textContent(el), 300);
            if (find(DROP_SCRIPT, probe)) return null;
        }
        return frag(Html.outer(el), pageUrl);
    }

    static String textOf(String html) { Document d = Html.fragmentDoc(html); return squashU(d.body() != null ? Html.textContent(d.body()) : ""); }

    /** Remove page-specific noise so the same theme chrome hashes the same on every page. */
    String normalize(String html, String title) {
        String out = relativize(html, hosts);
        out = rx(NAV_STATE).matcher(out).replaceAll("");
        out = rx("\\s+aria-current=\"page\"").matcher(out).replaceAll("");
        out = replace(rx("class=\"([^\"]*)\""), out, m -> "class=\"" + trim(m.group(1).replaceAll("\\s+", " ")) + "\"");
        out = rx("\\b(postid|page-id|post|term|category-id|tag-id|author-id)-\\d+\\b").matcher(out).replaceAll("$1-0");
        if (title != null && title.codePointCount(0, title.length()) > 3) {
            String e = Html.escHtml(title);
            LinkedHashSet<String> vs = new LinkedHashSet<>(List.of(title, e, e.replace("\"", "&quot;"),
                    title.replace("'", "&#8217;").replace("–", "&#8211;"), e.replace("'", "&#8217;").replace("–", "&#8211;")));
            for (String v : vs) out = out.replace(">" + v + "<", "><!--WP2CF-TITLE--><");
        }
        return out;
    }

    // ---------- shell detection ----------
    static String attrsJson(Element e) {
        Map<String, Object> o = new LinkedHashMap<>();
        for (org.jsoup.nodes.Attribute at : e.attributes()) o.put(at.getKey(), at.getValue());
        return Json.encode(o);
    }
    /** Element signature used to align children across pages: tag#id.firstClass (numbers normalized). */
    static String sig(Element e) {
        String c = trim(Html.attrOr(e, "class"));
        String cls = c.split("\\s+")[0];
        return e.tagName() + "#" + Html.attrOr(e, "id").replaceAll("\\d+", "0") + "." + cls.replaceAll("\\d+", "0");
    }
    /** Path step = [signature, nth child with that signature] — robust to extra/missing siblings. */
    static Object[] step(Element e) {
        String s = sig(e);
        long n = 0;
        for (Element c : Html.kids(e.parent())) { if (c == e) break; if (sig(c).equals(s)) n++; }
        return new Object[]{s, n};
    }
    /** LCS alignment of two child lists by signature → matched index pairs. */
    static List<int[]> alignKids(List<Element> ca, List<Element> cb) {
        String[] A = ca.stream().map(Export::sig).toArray(String[]::new), B = cb.stream().map(Export::sig).toArray(String[]::new);
        int na = A.length, nb = B.length;
        int[][] L = new int[na + 1][nb + 1];
        for (int i = na - 1; i >= 0; i--) for (int j = nb - 1; j >= 0; j--)
            L[i][j] = A[i].equals(B[j]) ? L[i + 1][j + 1] + 1 : Math.max(L[i + 1][j], L[i][j + 1]);
        List<int[]> pairs = new ArrayList<>();
        for (int i = 0, j = 0; i < na && j < nb; ) {
            if (A[i].equals(B[j])) { pairs.add(new int[]{i, j}); i++; j++; }
            else if (L[i + 1][j] >= L[i][j + 1]) i++; else j++;
        }
        return pairs;
    }
    /** Paths (from <body>, in signature steps) where two pages differ. */
    void diffPaths(Prep A, Element a, Prep B, Element b, List<Object[]> pth, List<List<Object[]>> out) {
        Function<Element, String> html = e -> e.tagName().equals("body") ? Html.inner(e) : Html.outer(e);
        if (normalize(html.apply(a), A.pageTitle).equals(normalize(html.apply(b), B.pageTitle))) return;
        boolean top = pth.isEmpty(); // <body>: its class is stored per page, so don't let it count as a difference
        if (!top && (!squash(Html.ownText(a)).equals(squash(Html.ownText(b))) || !normalize(attrsJson(a), A.pageTitle).equals(normalize(attrsJson(b), B.pageTitle)))) { out.add(pth); return; }
        List<Element> ca = Html.kids(a), cb = Html.kids(b);
        List<int[]> pairs = alignKids(ca, cb);
        if (pairs.isEmpty()) { out.add(pth); return; }
        if (!top && pairs.size() < Math.max(ca.size(), cb.size()) / 2.0) { out.add(pth); return; } // most children unmatched: page-specific
        for (int[] ij : pairs) {
            List<Object[]> np = new ArrayList<>(pth);
            np.add(step(ca.get(ij[0])));
            diffPaths(A, ca.get(ij[0]), B, cb.get(ij[1]), np, out);
        }
    }
    static List<Object[]> lca(List<List<Object[]>> paths) {
        List<Object[]> acc = new ArrayList<>(paths.get(0));
        for (int k = 1; k < paths.size(); k++) {
            List<Object[]> p = paths.get(k);
            int i = 0;
            while (i < acc.size() && i < p.size() && acc.get(i)[0].equals(p.get(i)[0]) && acc.get(i)[1].equals(p.get(i)[1])) i++;
            acc = new ArrayList<>(acc.subList(0, i));
        }
        return acc;
    }
    static Element mainFallback(Document d) {
        for (String sel : List.of("main", "[role=main]", "#main", "#primary", ".site-main", "#content", ".content-area")) {
            Element el = Html.qs(d, sel);
            if (el != null && Html.closest(el, "header, footer, nav") == null) return el;
        }
        return d.body();
    }
    static Element nodeAt(Document d, List<Object[]> pth) {
        Element cur = d.body();
        for (Object[] st : pth) {
            List<Element> m = new ArrayList<>();
            for (Element x : Html.kids(cur)) if (sig(x).equals(st[0])) m.add(x);
            long n = (Long) st[1];
            cur = n < m.size() ? m.get((int) n) : null;
            if (cur == null) return null;
        }
        return cur;
    }

    static String templateKey(String cls) {
        List<String> c = new ArrayList<>();
        for (String x : cls.split(" ", -1)) if (find(TEMPLATE_CLASS, x)) c.add(x);
        c.sort(Util::strcmp);
        return String.join(" ", c);
    }
    static String kindOf(String cls) {
        java.util.function.Predicate<String> h = w -> find("\\b" + w + "\\b", cls);
        return h.test("single-post") ? "post" : (h.test("page") && !h.test("archive") && !h.test("blog") ? "page"
                : (h.test("category") ? "category" : (h.test("tag") ? "tag" : (h.test("author") ? "author" : (h.test("date") ? "date"
                : (h.test("home") || h.test("blog") ? "home" : (h.test("archive") ? "archive" : (h.test("single") ? "single" : "other"))))))));
    }
    static Map<String, String> column(Object list) {
        Map<String, String> o = new HashMap<>();
        for (Object x : Util.list(list)) { Map<String, Object> m = map(x); o.put(str(m.get("id")), str(m.get("slug"))); }
        return o;
    }
    static List<Object> slugs(Object ids, Map<String, String> by) {
        List<Object> o = new ArrayList<>();
        for (Object i : list(ids)) { String s = by.get(str(i)); if (truthy(s)) o.add(s); }
        return o;
    }
}

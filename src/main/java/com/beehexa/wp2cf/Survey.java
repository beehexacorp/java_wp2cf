package com.beehexa.wp2cf;

import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.util.*;
import java.util.function.BiFunction;
import java.util.regex.Matcher;

import static com.beehexa.wp2cf.Util.*;

/** Step 1 — survey a public WordPress site. Usage: wp2cf survey <url> --out <workspace>
 *  Writes migration/survey.json: REST availability, counts, post types, permalinks, theme/plugins, sitemaps, risks. */
public final class Survey {
    public static void run(String[] argv) {
        Map<String, Object> a = args(argv);
        String input = positional(a).isEmpty() ? null : positional(a).get(0);
        if (input == null || opt(a, "out") == null) throw fail("usage: survey <url> --out <dir>", 2);
        Ws ws = new Ws(realpath(opt(a, "out")));

        Resp home = httpGet(input.startsWith("http") ? input : "https://" + input, 2, null);
        if (home.status == 0) throw fail("homepage unreachable: " + home.error);
        if (!home.ok) throw fail("homepage HTTP " + home.status);
        Url u = parseUrl(home.url);
        String origin = u.scheme + "://" + u.host + (u.port != null ? ":" + u.port : ""); // after redirects
        List<String> hosts = siteHosts(origin);
        String html = home.text();
        Document doc = Html.parse(html);

        String apiLink = Html.attr(Html.qs(doc, "link[rel=\"https://api.w.org/\"]"), "href");
        String rest = null;
        Map<String, Object> restRoot = null;
        for (String c : Arrays.asList(apiLink, origin + "/wp-json/", origin + "/?rest_route=/")) {
            if (c == null || c.isEmpty()) continue;
            try {
                Object d = httpJson(c)[0];
                if (d instanceof Map<?, ?> m && m.containsKey("namespaces")) { rest = c; restRoot = map(d); break; }
            } catch (RuntimeException ignored) {}
        }
        String generator = Html.attrOr(Html.qs(doc, "meta[name=generator]"), "content");
        List<Map<String,Object>> signals = new ArrayList<>();
        signals.add(signal("WordPress REST API (wp/v2) answers", "strong",
            restRoot != null && list(restRoot.get("namespaces")).contains("wp/v2")));
        signals.add(signal("<meta name=\"generator\"> says WordPress", "strong", find("(?i)^WordPress\\b", generator)));
        signals.add(signal("REST discovery link (rel=\"https://api.w.org/\") in HTML or Link header", "strong",
            apiLink != null || home.headers.getOrDefault("link", "").contains("api.w.org")));
        for (String dir : List.of("/wp-content/", "/wp-includes/")) {
            boolean sameSite = all(rx("(?i)(?:src|href)=[\"']([^\"']*" + dir + "[^\"']*)[\"']"), html, 1)
                .stream().anyMatch(link -> sitePath(link, origin, hosts) != null);
            signals.add(signal(dir + " assets served from this site", "medium", sameSite));
        }
        signals.add(signal("RSD / xmlrpc.php link or X-Pingback header", "medium",
            find("(?i)xmlrpc\\.php", html) || home.headers.containsKey("x-pingback")));
        signals.add(signal("WordPress emoji / block library scripts", "medium",
            find("wp-emoji-release|wp-block-library|wpemojiSettings", html)));
        var found = signals.stream().filter(sig -> Boolean.TRUE.equals(sig.get("found"))).toList();
        boolean isWp = found.stream().anyMatch(sig -> sig.get("weight").equals("strong")) || found.size() >= 2;
        // what else it may be (markers only, for the report)
        List<String> hints = new ArrayList<>();
        String[][] markers = {
            {"Shopify", "cdn\\.shopify\\.com|Shopify\\.theme"}, {"Wix", "static\\.wixstatic\\.com|wix-code"}, {"Squarespace", "static1\\.squarespace\\.com|Squarespace"},
            {"Webflow", "data-wf-site|webflow\\.js|assets\\.website-files\\.com"}, {"Drupal", "/sites/default/files/|Drupal\\.settings|drupal\\.js"},
            {"Joomla", "/media/jui/|/media/system/js/|content=\"Joomla"}, {"Ghost", "ghost-(?:url|portal)|content=\"Ghost"}, {"Next.js", "__NEXT_DATA__|/_next/static/"},
            {"Nuxt", "__NUXT__|/_nuxt/"}, {"Gatsby", "___gatsby"}, {"Astro", "/_astro/"}, {"Hugo", "content=\"Hugo"}, {"Jekyll", "content=\"Jekyll"},
            {"Magento", "/static/version\\d+/frontend/|mage/cookies|\"Magento_\\w+/js/"}, {"PrestaShop", "var prestashop\\b|/modules/ps_\\w+/"},
            {"HubSpot CMS", "/_hcms/|hubspotusercontent|hs-sites\\.com"}, {"Framer", "framerusercontent\\.com"}};
        for (String[] mk : markers) if (find(mk[1], html)) hints.add(mk[0]);
        if (!generator.isEmpty() && !find("(?i)^WordPress\\b", generator)) hints.add(0, "generator: " + generator);
        hints = new ArrayList<>(new LinkedHashSet<>(hints));
        var check = new LinkedHashMap<String,Object>();
        check.put("isWordPress", isWp);
        check.put("rule", "WordPress if at least 1 strong signal or 2 medium signals");
        check.put("signals", signals); check.put("otherPlatformHints", hints);
        check.put("server", home.headers.get("server")); check.put("poweredBy", home.headers.get("x-powered-by"));
        check.put("finalUrl", home.url); check.put("status", home.status);
        if (!isWp) {
            Map<String, Object> sv = new LinkedHashMap<>();
            sv.put("input", input); sv.put("homeUrl", home.url); sv.put("origin", origin);
            sv.put("surveyedAt", gmdateC()); sv.put("isWordPress", false); sv.put("wordpressCheck", check);
            writeJson(ws.survey, sv);
            List<String> lines = new ArrayList<>(List.of("", "wp2cf: " + origin + " is NOT a WordPress site — nothing was migrated.", "",
                "  URL checked : " + home.url + " (HTTP " + home.status + ")", "  Rule        : " + check.get("rule"), "  Signals     :"));
            for (Map<String, Object> sg : signals)
                lines.add(String.format("  [%s] %-6s %s", Boolean.TRUE.equals(sg.get("found")) ? "x" : " ", sg.get("weight"), sg.get("signal")));
            String srv = home.headers.get("server"), pb = home.headers.get("x-powered-by");
            lines.addAll(List.of("  Looks like  : " + (hints.isEmpty() ? "no known platform marker" : String.join(", ", hints)),
                "  Server      : " + (srv != null ? srv : "-") + (truthy(pb) ? " / " + pb : ""),
                "  Report      : " + ws.survey, "",
                "wp2cf only migrates WordPress sites. If this is WordPress behind a proxy or with these markers removed,",
                "check that the homepage HTML or /wp-json/ is reachable without login.", ""));
            System.err.println(String.join("\n", lines));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("isWordPress", false); out.put("wordpressCheck", check);
            System.out.println(Json.encode(out, true, false));
            throw new Exit(3, "");
        }
        log("WordPress detected: " + String.join("; ", found.stream().map(sig -> str(sig.get("signal"))).toList()));
        final String restF = rest;
        BiFunction<String, String, String> restUrl = (route, q) -> {
            if (restF == null) return null;
            if (restF.contains("rest_route=")) return origin + "/?rest_route=" + route + (q.isEmpty() ? "" : "&" + q);
            return rtrim(restF, "/") + route + (q.isEmpty() ? "" : "?" + q);
        };
        java.util.function.Function<String, Object> total = route -> {
            Resp r = httpGet(restUrl.apply(route, "per_page=1"), 4, "application/json");
            if (!r.ok) { Map<String, Object> e = new LinkedHashMap<>(); e.put("error", (long) r.status); return e; }
            return r.headers.containsKey("x-wp-total") ? (Object) lng(r.headers.get("x-wp-total"), 0) : (Object) (-1L);
        };

        Map<String, Object> counts = new LinkedHashMap<>();
        List<Object> types = new ArrayList<>();
        Set<String> skipTypes = Set.of("attachment", "wp_block", "wp_template", "wp_template_part", "wp_navigation", "wp_font_family", "wp_font_face", "wp_global_styles", "nav_menu_item");
        if (rest != null) {
            try {
                Object d = httpJson(restUrl.apply("/wp/v2/types", ""))[0];
                for (Object tv : list(d)) {
                    Map<String, Object> t = map(tv);
                    if (skipTypes.contains(str(t.get("slug")))) continue;
                    Map<String, Object> x = new LinkedHashMap<>();
                    x.put("slug", t.get("slug"));
                    x.put("rest_base", t.get("rest_base"));
                    x.put("name", t.get("name"));
                    x.put("hierarchical", t.containsKey("hierarchical") && t.get("hierarchical") != null ? t.get("hierarchical") : false);
                    x.put("viewable", t.containsKey("viewable") && t.get("viewable") != null ? t.get("viewable") : true);
                    types.add(x);
                }
            } catch (RuntimeException e) {
                types = new ArrayList<>();
                types.add(new LinkedHashMap<>(Map.of("slug", "post", "rest_base", "posts")));
                types.add(new LinkedHashMap<>(Map.of("slug", "page", "rest_base", "pages")));
                for (Object t : types) { Map<String, Object> m = map(t); Map<String, Object> o = new LinkedHashMap<>(); o.put("slug", m.get("slug")); o.put("rest_base", m.get("rest_base")); m.clear(); m.putAll(o); }
            }
            for (Object tv : types) { String rb = str(map(tv).get("rest_base")); counts.put(rb, total.apply("/wp/v2/" + rb)); }
            for (String r : List.of("categories", "tags", "users", "media", "comments")) counts.put(r, total.apply("/wp/v2/" + r));
        }

        // Sitemaps (recursive)
        LinkedHashMap<String, Boolean> sitemapUrls = new LinkedHashMap<>(), sitemapQueries = new LinkedHashMap<>(), sitemapFiles = new LinkedHashMap<>();
        Set<String> seenSm = new HashSet<>();
        String[] sitemapSource = {null};
        Resp robots = httpGet(origin + "/robots.txt", 2, null);
        List<String> smRoots = new ArrayList<>(all(rx("(?im)^sitemap:\\s*(\\S+)"), robots.text(), 1));
        smRoots.addAll(List.of(origin + "/wp-sitemap.xml", origin + "/sitemap_index.xml", origin + "/sitemap.xml"));
        class Walker {
            void walk(String url, int depth) {
                if (seenSm.contains(url) || depth > 3) return;
                seenSm.add(url);
                Resp r = httpGet(url, 2, null);
                String body = r.text();
                if (!r.ok || !find("<(urlset|sitemapindex)", body)) return;
                if (sitemapSource[0] == null) sitemapSource[0] = url;
                sitemapFiles.put(url, true);
                List<String> locs = new ArrayList<>();
                for (String l : all(rx("<loc>\\s*(?:<!\\[CDATA\\[)?\\s*([^<\\]]+?)\\s*(?:\\]\\]>)?\\s*</loc>"), body, 1)) locs.add(l.replace("&amp;", "&"));
                if (body.contains("<sitemapindex")) for (String l : locs) walk(l, depth + 1);
                else for (String l : locs) {
                    Map<String, String> q = queryPath(l, origin, hosts);
                    if (q != null) sitemapQueries.put(q.get("from"), true);
                    else { String p = sitePath(l, origin, hosts); if (p != null && !p.isEmpty()) sitemapUrls.put(p, true); }
                }
            }
        }
        Walker w = new Walker();
        for (String s : smRoots) w.walk(s, 0); // robots.txt may list only one sub-sitemap; wp-sitemap.xml / Yoast's index has the rest

        // Theme + plugin fingerprints
        List<String> theme = uniq("/wp-content/themes/([^/'\"]+)/", html);
        List<String> plugins = uniq("/wp-content/plugins/([^/'\"]+)/", html);
        String bodyClass = Html.attrOr(Html.qs(doc, "body"), "class");
        Matcher pm = rx("\\bpage-id-(\\d+)\\b").matcher(bodyClass);
        Long frontPageId = pm.find() ? Long.parseLong(pm.group(1)) : null;

        String samplePost = null;
        if (rest != null) {
            try { samplePost = str(map(list(httpJson(restUrl.apply("/wp/v2/posts", "per_page=1&_fields=link"))[0]).stream().findFirst().orElse(null)).get("link")); }
            catch (RuntimeException ignored) {}
        }

        List<String> risks = new ArrayList<>();
        if (rest == null) risks.add("REST API disabled/blocked → fallback: crawl sitemap HTML (less metadata).");
        java.util.function.Predicate<String> has = p -> plugins.stream().anyMatch(x -> x.contains(p));
        if (has.test("woocommerce") || types.stream().anyMatch(t -> "product".equals(map(t).get("slug"))))
            risks.add("WooCommerce: cart/checkout/account cannot run on a static site. Catalog pages can be migrated; selling needs another platform.");
        for (String[] pn : new String[][]{{"contact-form-7", "Contact Form 7"}, {"wpforms", "WPForms"}, {"gravityforms", "Gravity Forms"}, {"ninja-forms", "Ninja Forms"}, {"fluentform", "Fluent Forms"}, {"elementor-pro", "Elementor Pro forms"}})
            if (has.test(pn[0])) risks.add(pn[1] + ": forms need a replacement endpoint (Worker / form service).");
        for (Element f : Html.qsa(doc, "form")) {
            if (!find("(?i)search", Html.attrOr(f, "role") + Html.attrOr(f, "class") + Html.attrOr(f, "action"))) { risks.add("Homepage has a non-search <form> → needs a replacement."); break; }
        }
        if (!Html.qsa(doc, "form[role=search], form.search-form, input[name=s]").isEmpty()) risks.add("Site search (?s=) will not work statically → replaced by client-side search or removed.");
        if (has.test("wpml") || has.test("polylang") || has.test("translatepress")) risks.add("Multilingual plugin detected → verify language URL prefixes and hreflang.");
        if (has.test("elementor")) risks.add("Elementor: per-page CSS + frontend JS are carried over; check sliders/popups/animations visually.");
        if (has.test("revslider") || has.test("LayerSlider")) risks.add("Slider plugin: JS-driven, check visually.");
        if (counts.get("comments") instanceof Long c && c > 0) risks.add(c + " public comments: kept as static HTML; new comments disabled.");
        if (counts.get("media") instanceof Long c && c > 15000) risks.add("Very large media library: Workers static assets max ~20k files per version — may need R2 for uploads.");

        List<String> smPaths = new ArrayList<>(sitemapUrls.keySet());
        smPaths.sort(Util::strcmp);
        List<String> smQueries = new ArrayList<>(sitemapQueries.keySet());
        smQueries.sort(Util::strcmp);

        Map<String, Object> s = new LinkedHashMap<>();
        s.put("input", input);
        s.put("homeUrl", home.url);
        s.put("origin", origin);
        s.put("hosts", hosts);
        s.put("surveyedAt", gmdateC());
        String name;
        if (restRoot != null && restRoot.get("name") != null) name = str(restRoot.get("name"));
        else {
            String og = Html.attr(Html.qs(doc, "meta[property=\"og:site_name\"]"), "content");
            Element t = Html.qs(doc, "title");
            name = og != null && !og.isEmpty() && !og.equals("0") ? og : trim(t != null ? Html.textContent(t) : "");
        }
        s.put("name", name);
        s.put("description", restRoot != null && restRoot.get("description") != null ? restRoot.get("description") : "");
        String lang = Html.attr(Html.qs(doc, "html"), "lang");
        s.put("lang", lang != null && !lang.isEmpty() && !lang.equals("0") ? lang : "en");
        s.put("generator", Html.attr(Html.qs(doc, "meta[name=generator]"), "content"));
        s.put("isWordPress", true);
        s.put("wordpressCheck", check);
        s.put("rest", rest);
        Object ns = restRoot != null && restRoot.get("namespaces") != null ? restRoot.get("namespaces") : new ArrayList<>();
        s.put("namespaces", ns);
        String seo = null;
        for (Object n : list(ns)) if (find("(?i)yoast|rankmath|aioseo|seopress", str(n))) { seo = str(n); break; }
        s.put("seoPlugin", seo);
        s.put("types", types);
        s.put("counts", counts);
        Map<String, Object> fp = new LinkedHashMap<>();
        if (frontPageId != null && frontPageId != 0) { fp.put("type", "page"); fp.put("id", frontPageId); } else fp.put("type", "posts");
        s.put("frontPage", fp);
        s.put("samplePost", samplePost);
        s.put("permalinkHint", samplePost != null && !samplePost.isEmpty() ? parseUrl(samplePost).path : null);
        s.put("theme", theme);
        s.put("plugins", plugins);
        Map<String, Object> sm = new LinkedHashMap<>();
        sm.put("source", sitemapSource[0]);
        sm.put("sources", new ArrayList<>(sitemapFiles.keySet()));
        sm.put("count", (long) sitemapUrls.size());
        s.put("sitemap", sm);
        s.put("sitemapPaths", smPaths);
        s.put("sitemapQueries", smQueries);
        s.put("risks", risks);
        writeJson(ws.survey, s);
        log("surveyed " + origin + ": REST " + (rest != null ? "yes" : "NO") + ", " + Json.encode(counts, false, false) + ", sitemap " + sitemapUrls.size() + " URLs, theme " + String.join(",", theme));
        Map<String, Object> out = new LinkedHashMap<>(s);
        out.put("sitemapPaths", "(" + sitemapUrls.size() + " paths)");
        System.out.println(Json.encode(out, true, false));
    }

    private static Map<String,Object> signal(String name, String weight, boolean found) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("signal", name); m.put("weight", weight); m.put("found", found);
        return m;
    }

    private static List<String> uniq(String re, String html) {
        LinkedHashSet<String> s = new LinkedHashSet<>(all(rx(re), html, 1));
        return new ArrayList<>(s);
    }
}

package com.beehexa.wp2cf;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Downloads same-site static assets into public/ at the SAME path, so every old URL keeps working (port of
 * lib/assets.php). CSS is parsed for url()/@import and fetched recursively; absolute site URLs inside CSS are relativized.
 */
public final class Assets {
    static final String ASSET_EXT = "(?i)\\.(jpe?g|png|gif|webp|avif|svg|ico|bmp|tiff?|css|js|mjs|json|map|woff2?|ttf|otf|eot|mp4|webm|ogg|mp3|wav|m4a|pdf|docx?|xlsx?|pptx?|zip|rar|7z|csv|txt|xml|gz)$";
    static final long MAX_FILE = 25L * 1024 * 1024; // Workers static assets per-file limit

    public final Map<String, String> seen = new LinkedHashMap<>(); // path => ok | pending | missing:404 | too-large | error
    public LinkedHashMap<String, Boolean> queue = new LinkedHashMap<>();
    final String origin, basePath;
    final List<String> hosts;
    final Path publicDir;
    final int concurrency;

    public Assets(String origin, List<String> hosts, Path publicDir, int concurrency, String basePath) {
        this.origin = origin; this.hosts = hosts; this.publicDir = publicDir; this.concurrency = concurrency; this.basePath = basePath;
    }

    public boolean isAsset(String p) {
        return p != null && !p.isEmpty() && Util.find(ASSET_EXT, p)
                && !p.startsWith("/wp-admin") && !p.startsWith("/wp-json")
                && (p.startsWith(basePath) || Util.find("^/(wp-content|wp-includes)/", p)); // subdirectory installs: stay inside the site
    }

    private static final Pattern URLISH = Util.rx("(?:https?:)?//[^\\s\"'()<>,]+|(?<=[\"'(\\s,=])/(?!/)[^\\s\"'()<>,]+");

    private static final Pattern ATTR = Util.rx("(?i)\\b(?:src|href|data-src|data-lazy-src|poster)=[\"']([^\"'\\s]+)[\"']|\\bsrcset=[\"']([^\"']+)[\"']");
    /** Scan an HTML/CSS/JSON string for same-site asset URLs and queue them. */
    public void collect(String str) { collect(str, null); }
    public void collect(String str, String base) {
        if (str == null || str.isEmpty() || str.equals("0")) return;
        if (base == null) base = origin;
        String s = str.replace("\\/", "/");
        Matcher m = URLISH.matcher(s);
        while (m.find()) {
            String u = Util.rtrim(m.group().replace("&amp;", "&"), ".;");
            String p = Util.sitePath(u, base, hosts);
            if (isAsset(p) && !seen.containsKey(p)) queue.put(p, true);
        }
        var attrs = ATTR.matcher(s);
        while (attrs.find()) {
            List<String> cands = new ArrayList<>();
            if (Util.truthy(attrs.group(2))) for (String x : attrs.group(2).split(",", -1)) cands.add(Util.splitWs(x)[0]);
            else cands.add(attrs.group(1));
            for (String entry : cands) {
                String u = entry.replace("&amp;", "&");
                if (u.isEmpty() || Util.find("(?i)^(?:[/#?{]|[a-z][a-z0-9+.-]*:)", u)) continue;
                String path = Util.sitePath(u, base, hosts);
                if (isAsset(path) && !seen.containsKey(path)) queue.put(path, true);
            }
        }
    }

    public void flush() {
        while (!queue.isEmpty()) {
            List<String> batch = new ArrayList<>(queue.keySet());
            queue = new LinkedHashMap<>();
            LinkedHashMap<String, String> todo = new LinkedHashMap<>();
            for (String p : batch) {
                if (seen.containsKey(p)) continue;
                Path dest = Path.of(publicDir + p);
                try {
                    if (Files.isRegularFile(dest) && Files.size(dest) > 0 && !p.endsWith(".css")) { seen.put(p, "ok"); continue; }
                } catch (Exception ignored) {}
                seen.put(p, "pending");
                todo.put(p, Util.rtrim(origin, "/") + Util.encPath(p));
            }
            List<String> keys = new ArrayList<>(todo.keySet());
            for (int i = 0; i < keys.size(); i += 40) {
                LinkedHashMap<String, String> chunk = new LinkedHashMap<>();
                for (String k : keys.subList(i, Math.min(keys.size(), i + 40))) chunk.put(k, todo.get(k));
                Map<String, Util.Resp> res = Util.httpMany(chunk, concurrency, 3);
                for (Map.Entry<String, Util.Resp> e : res.entrySet()) store(e.getKey(), chunk.get(e.getKey()), e.getValue());
            }
        }
    }

    private void store(String p, String url, Util.Resp r) {
        if (!r.ok) { seen.put(p, r.status != 0 ? "missing:" + r.status : "error"); if (r.status == 0) Util.log("asset error", p, r.error); return; }
        if (r.body.length > MAX_FILE) { seen.put(p, "too-large"); Util.log("too large (>25MB), left on origin:", p); return; }
        Path dest = Path.of(publicDir + p);
        byte[] body = r.body;
        if (p.endsWith(".css")) {
            // byte-level like PHP: Latin-1 maps every byte to one char, so any encoding (or invalid UTF-8) survives
            String css = new String(body, StandardCharsets.ISO_8859_1);
            collectCss(css, url);
            body = Util.relativize(css, hosts).getBytes(StandardCharsets.ISO_8859_1);
        }
        try {
            if (dest.getParent() != null) Files.createDirectories(dest.getParent());
            Files.write(dest, body);
        } catch (Exception e) {
            seen.put(p, "error"); Util.log("asset not written", p, "(a file and a folder share this path, or the disk is full)"); return;
        }
        seen.put(p, "ok");
    }

    private static final Pattern CSS_URL = Util.rx("url\\(\\s*(['\"]?)([^'\")]+)\\1\\s*\\)|@import\\s+(['\"])([^'\"]+)\\3");

    /** css: the stylesheet bytes as a Latin-1 string. */
    public void collectCss(String css, String base) {
        Matcher m = CSS_URL.matcher(css);
        while (m.find()) {
            String u = Util.g(m, 2);
            if (u.isEmpty() || u.equals("0")) u = Util.g(m, 4);
            u = new String(Util.trim(u).getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
            if (u.isEmpty() || u.startsWith("data:")) continue;
            String p = Util.sitePath(u, base, hosts);
            if (isAsset(p) && !seen.containsKey(p)) queue.put(p, true);
        }
    }

    public Map<String, Object> summary() {
        Map<String, Object> s = new LinkedHashMap<>();
        for (String v : seen.values()) { String k = v.split(":")[0]; s.put(k, Util.lng(s.get(k), 0) + 1); }
        return s;
    }
    public List<Object> problems() {
        List<Object> o = new ArrayList<>();
        for (Map.Entry<String, String> e : seen.entrySet()) if (!e.getValue().equals("ok")) { Map<String, Object> x = new LinkedHashMap<>(); x.put("path", e.getKey()); x.put("status", e.getValue()); o.add(x); }
        return o;
    }
}

package com.beehexa.wp2cf;

import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.nio.file.*;
import java.io.*;
import java.util.*;
import static com.beehexa.wp2cf.Util.*;
import static com.beehexa.wp2cf.Build.get;

public final class Main {
    private static final String HELP = """
        wp2cf: migrate a public WordPress site to a static site on Cloudflare Workers
        Usage: wp2cf <command> [args]
          migrate <url> [workspace] [--full]   sample of 3 pages unless --full
          survey <url> --out <ws>              WordPress check (exit 3: not WordPress)
          export --out <ws>                    REST + crawl, download assets
          scaffold --out <ws>                  wrangler.jsonc, _redirects, _headers
          build --out <ws> [--preview]         write dist/
          verify --out <ws> [--strict-links]   URL coverage and broken links
          compare --out <ws> --target <url>    visual diff old vs new
          deploy <ws> preview|production       deploy with Wrangler
          summary <ws>                         JSON summary
        """;
    public static void main(String[] raw) {
        try { System.exit(dispatch(raw)); }
        catch (Exit e) { if (e.getMessage() != null && !e.getMessage().isEmpty()) System.err.println(e.getMessage()); System.exit(e.code); }
        catch (Exception e) { log(e.toString()); System.exit(1); }
    }
    private static int dispatch(String[] raw) throws Exception {
        String cmd = raw.length == 0 ? "help" : raw[0];
        String[] rest = Arrays.copyOfRange(raw, Math.min(1, raw.length), raw.length);
        var opts = args(rest);
        Ws ws = new Ws(realpath(str(opt(opts,"out"), ".")));
        switch (cmd) {
            case "help", "-h", "--help" -> System.out.print(HELP);
            case "version", "--version" -> System.out.println("wp2cf (Java edition) 0.1.0");
            case "survey" -> Survey.run(rest);
            case "export" -> Export.run(rest);
            case "scaffold" -> {
                if (opt(opts,"out") == null) throw fail("usage: wp2cf scaffold --out <ws>", 2);
                System.out.println(Json.encodeEscSlashes(Scaffold.run(ws, opt(opts, "name")), false, false));
            }
            case "build" -> { var b = Build.run(ws, flag(opts, "preview") || "1".equals(env("PUBLIC_PREVIEW"))); b.remove("_log"); System.out.println(Json.encodeEscSlashes(b, false, false)); }
            case "verify" -> { return Verify.run(ws, flag(opts, "strict-links"), true); }
            case "compare" -> System.out.println(Json.encode(Compare.run(ws, opts), true, false));
            case "summary" -> print(summary(new Ws(realpath(rest.length > 0 ? rest[0] : ".")), rest.length > 1 ? rest[1] : null));
            case "deploy" -> {
                if (rest.length < 2) throw fail("usage: wp2cf deploy <workspace> preview|production", 2);
                return deploy(new Ws(realpath(rest[0])), rest[1], Arrays.asList(rest).subList(2, rest.length), null);
            }
            case "migrate" -> migrate(rest);
            default -> { System.err.print(HELP); return 2; }
        }
        return 0;
    }
    private static void print(Object v) { System.out.println(Json.pretty(v)); }
    private static void migrate(String[] argv) throws Exception {
        if (argv.length == 0 || argv[0].startsWith("--")) throw fail("usage: wp2cf migrate <url> [workspace] [--full]", 2);
        String url = argv[0];
        var u = parseUrl(url.contains("://") ? url : "https://" + url);
        if (u == null || u.host == null) throw fail("invalid URL", 2);
        String host = u.host.replaceFirst("^www\\.", "");
        int first = argv.length > 1 && !argv[1].startsWith("--") ? 2 : 1;
        Path dir = first == 2 ? realpath(argv[1]) : realpath(Path.of(str(env("WP2CF_WORKSPACE"), "wp2cf-sites"), host).toString());
        Files.createDirectories(dir);
        Ws ws = new Ws(dir);
        Survey.run(new String[]{url, "--out", dir.toString()});
        var exportArgs = new ArrayList<>(List.of("--out",dir.toString()));
        var extra = Arrays.asList(argv).subList(first,argv.length);
        if (!extra.contains("--full")) exportArgs.add("--sample");
        extra.stream().filter(a -> !a.equals("--full")).forEach(exportArgs::add);
        Export.run(exportArgs.toArray(String[]::new));
        var sc = Scaffold.run(ws, null);
        writeFile(ws.m("scaffold.json"), Json.encodeEscSlashes(sc, false, false) + "\n");
        System.err.println(Json.encodeEscSlashes(sc, false, false));
        var b = Build.run(ws, "1".equals(env("PUBLIC_PREVIEW")));
        String buildLog = b.remove("_log") + "\n";
        writeFile(ws.m("build.log"), buildLog + Json.encodeEscSlashes(b, false, false) + "\n");
        if (Verify.run(ws, false, false) != 0) log("verify reported problems (migration/verify.json)");
        if (!"1".equals(env("WP2CF_NO_COMPARE"))) {
            HttpServer server = localServer(ws.root.resolve("dist"));
            try {
                Compare.run(ws, args(new String[]{"--target", "http://127.0.0.1:" + server.getAddress().getPort(), "--n", "12"}));
            } catch (Exception e) { log("compare failed or skipped: " + e.getMessage()); }
            finally { server.stop(0); }
        }
        String preview = null;
        if (!"1".equals(env("WP2CF_NO_DEPLOY"))) {
            if (env("CLOUDFLARE_API_TOKEN") != null || loggedIn(ws)) {
                Path log = ws.m("deploy.log");
                try {
                    if (deploy(ws, "preview", List.of(), log) == 0) {
                        var m = rx("https://[a-zA-Z0-9.-]+\\.workers\\.dev(?:/[^\\s]*)?").matcher(readString(log));
                        if (m.find()) preview = m.group();
                    } else log("preview deploy failed (migration/deploy.log)");
                } catch (Exception e) { log("preview deploy failed: " + e.getMessage()); }
            } else log("no Cloudflare credentials — skipped deploy");
        }
        print(summary(ws, preview));
    }
    private static HttpServer localServer(Path root) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                String urlPath = exchange.getRequestURI().getPath();
                Path f = root.resolve(urlPath.substring(1)).normalize();
                if (f.startsWith(root) && Files.isDirectory(f)) f = f.resolve("index.html");
                if (f.startsWith(root) && !Files.isRegularFile(f) && !urlPath.endsWith("/")) {
                    Path html = f.resolveSibling(f.getFileName() + ".html");
                    if (Files.isRegularFile(html)) f = html;
                }
                if (!f.startsWith(root) || !Files.isRegularFile(f)) {
                    exchange.sendResponseHeaders(404, -1); return;
                }
                String type = Files.probeContentType(f);
                if (type != null) exchange.getResponseHeaders().set("Content-Type", type + (type.startsWith("text/") ? "; charset=utf-8" : ""));
                boolean head = exchange.getRequestMethod().equals("HEAD");
                exchange.sendResponseHeaders(200, head ? -1 : Files.size(f));
                if (!head) Files.copy(f, exchange.getResponseBody());
            }
        });
        server.start();
        return server;
    }
    @SuppressWarnings("unchecked")
    private static Map<String,Object> summary(Ws ws, String preview) {
        var s = map(readJson(ws.survey, null));
        Object exported = readJson(ws.m("export.json"), List.of());
        var v = map(readJson(ws.m("verify.json"), null));
        var compare = list(readJson(ws.m("compare/report.json"), null)).stream().map(Util::map).toList();
        Object visual = "skipped";
        if (!compare.isEmpty()) {
            if (Boolean.TRUE.equals(compare.getFirst().get("skipped"))) visual = "skipped: " + compare.getFirst().get("reason");
            else {
                Double avg = Compare.avg(compare);
                visual = avg == null ? "no screenshots succeeded (see migration/compare/report.json)"
                    : new LinkedHashMap<String,Object>(Map.of("avgDiffPct", avg));
                if (visual instanceof Map<?,?> vm) ((Map<String,Object>) vm).put("worst", compare.stream().filter(r -> r.containsKey("diffPct")).limit(5)
                        .map(r -> r.get("viewport") + " " + r.get("path") + " " + (r.get("diffPct") instanceof Double d ? Json.num(d) : str(r.get("diffPct"))) + "%").toList());
            }
        }
        var result = new LinkedHashMap<String,Object>();
        result.put("workspace", ws.root.toString());
        result.put("mode", truthy(map(exported).get("sample")) ? "sample (3 pages)" : "full");
        result.put("preview", preview == null || preview.isBlank() ? null : preview);
        result.put("origin", s.get("origin")); result.put("risks", s.get("risks")); result.put("export", exported);
        result.put("coverage", v.get("coverage")); result.put("missingOld", list(v.get("missingOld")).size());
        result.put("brokenInternal", v.get("brokenInternal")); result.put("assetsLeftOnOrigin", list(v.get("assetsLeftOnOrigin")).size());
        result.put("pagesWithForms", v.get("pagesWithForms")); result.put("visual", visual);
        return result;
    }
    private static boolean loggedIn(Ws ws) {
        try {
            var p = new ProcessBuilder("npx","--yes","wrangler@4","whoami").directory(ws.root.toFile())
                .redirectErrorStream(true).redirectOutput(ws.m("wrangler-whoami.log").toFile()).start();
            if (!p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) { p.destroyForcibly(); return false; }
            return p.exitValue() == 0 && readString(ws.m("wrangler-whoami.log")).contains("associated with");
        } catch (Exception e) { return false; }
    }
    private static int deploy(Ws ws, String target, List<String> extra, Path output) throws Exception {
        boolean preview = target.equals("preview");
        if (!preview && !target.equals("production")) throw fail("target must be preview or production", 2);
        if (preview && extra.stream().anyMatch(s -> s.equals("-c") || s.startsWith("-c=") || s.startsWith("--config") ||
                s.equals("-e") || s.startsWith("-e=") || s.startsWith("--env") || s.startsWith("--routes")
                || s.startsWith("--route") || s.startsWith("--domain") || s.startsWith("--assets") || s.startsWith("--cwd")))
            throw fail("preview route, config and environment overrides are not supported", 2);
        writeFile(ws.m("scaffold.json"), Json.encodeEscSlashes(Scaffold.run(ws, null), false, false) + "\n");
        Build.run(ws, preview);
        if (Verify.run(ws, !preview, false) != 0) throw fail("verify failed — see migration/verify.json");
        Path config = null;
        try {
            List<String> cmd = new ArrayList<>(List.of("npx", "--yes", "wrangler@4", "deploy", "--env=" + (preview ? "preview" : "")));
            if (preview) {
                // This edition restricts preview deployment to workers.dev, without altering saved routes.
                String saved = readString(ws.root.resolve("wrangler.jsonc"));
                var doc = map(Json.parse(saved.substring(saved.indexOf('\n') + 1)));
                map(map(doc.get("env")).get("preview")).put("routes", List.of());
                doc.put("routes", List.of());
                config = Files.createTempFile(ws.root, "wrangler-preview-", ".json");
                writeJson(config, doc);
                cmd.add("--config=" + config);
            }
            cmd.addAll(extra);
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(ws.root.toFile());
            pb.environment().put("NODE_OPTIONS", (str(env("NODE_OPTIONS"), "") + " --dns-result-order=ipv4first").strip());
            if (output == null) pb.inheritIO();
            else pb.redirectErrorStream(true).redirectOutput(output.toFile());
            return pb.start().waitFor();
        } finally { if (config != null) Files.deleteIfExists(config); }
    }
}

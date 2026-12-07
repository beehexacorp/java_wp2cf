package com.beehexa.wp2cf;

import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.io.IOException;
import javax.imageio.ImageIO;
import java.util.*;
import static com.beehexa.wp2cf.Util.*;
import static com.beehexa.wp2cf.Build.get;

final class Compare {
    record Shot(String path, String viewport, int width, String ua, String url, Path file) {
        Map<String,Object> job() {
            var j = new LinkedHashMap<String,Object>();
            j.put("url", url); j.put("width", width); j.put("height", 900); j.put("ua", ua); j.put("out", file.toString());
            return j;
        }
    }
    static Map<String,Object> run(Ws ws, Map<String,Object> opts) throws Exception {
        String target = opt(opts, "target");
        if (target == null) throw fail("usage: wp2cf compare --out <ws> --target <url>", 2);
        var survey = map(readJson(ws.survey, null));
        String origin = get(survey, "origin", null);
        if (origin == null) throw fail("run survey first");
        Path result = ws.m("compare");
        if (Files.isSymbolicLink(result)) throw fail("compare output must not be a symlink");
        rrmdir(result);
        Files.createDirectories(result);
        Path scratch = Files.createTempDirectory("wp2cf-shots-");
        try {
            Path jobsFile = scratch.resolve("jobs.json"), reply = scratch.resolve("reply.json"), err = scratch.resolve("stderr");
            String js = System.getProperty("wp2cf.shot", "skills/java_wp2cf/scripts/shot.mjs");
            writeJson(jobsFile, List.of());
            boolean playwright = env("WP2CF_NO_PLAYWRIGHT") == null &&
                process(List.of("node", js, jobsFile.toString()), reply, err, 30);
            String chrome = playwright ? null : chrome();
            if (!playwright && chrome == null) {
                boolean node = process(List.of("node", "--version"), reply, err, 30);
                String reason = !node ? "no browser: Node is not installed (Playwright) and no Chrome/Chromium binary was found"
                    : env("WP2CF_NO_PLAYWRIGHT") != null ? "no browser: WP2CF_NO_PLAYWRIGHT is set and no Chrome/Chromium binary was found"
                    : "no browser: Playwright is not installed for Node and no Chrome/Chromium binary was found";
                String fix = "Install Playwright (npm i -g playwright && npx playwright install chromium) or a Chrome/Chromium binary, or set WP2CF_CHROME=/path/to/chrome";
                var row = new LinkedHashMap<String,Object>();
                row.put("skipped", true); row.put("reason", reason); row.put("fix", fix);
                writeJson(result.resolve("report.json"), List.of(row));
                throw fail("compare skipped: " + reason + ". " + fix, 2);
            }
            log(playwright ? "screenshots via Playwright" : "screenshots via Chrome CLI (" + chrome + "): no scrolling, numbers are a rough guide");
            List<String> paths;
            if (flag(opts, "paths")) paths = List.of(opt(opts, "paths").split(","));
            else {
                var site = map(readJson(ws.data.resolve("site.json"), null));
                var index = list(readJson(ws.m("index.json"), null)).stream().map(Util::map).toList();
                var byKind = new LinkedHashMap<String,String>();
                for (var i : index) byKind.putIfAbsent(get(i, "kind", ""), str(i.get("permalink")));
                var set = new LinkedHashSet<String>();
                set.add(get(site, "basePath", "/")); set.addAll(byKind.values());
                var rest = new ArrayList<>(index.stream().map(i -> str(i.get("permalink"))).filter(p -> !set.contains(p)).toList());
                int n = (int) lng(opts.get("n"), 12);
                MtRand mt = new MtRand(7); // mt_srand(7); mt_rand(0, count($rest) - 1) + array_splice, as in PHP
                while (set.size() < n && !rest.isEmpty()) set.add(rest.remove((int) mt.range(0, rest.size() - 1)));
                paths = new ArrayList<>(set);
            }
            var queries = map(map(readJson(ws.m("crawl.json"), null)).get("queries"));
            List<Shot> jobs = new ArrayList<>();
            for (String vp : List.of("desktop", "mobile")) for (String path : paths) {
                int width = vp.equals("mobile") ? 390 : 1366;
                String ua = vp.equals("mobile") ? "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 Mobile/15E148 Safari/604.1" : null;
                String[] old = get(queries, path, path).split("\\?", 2);
                jobs.add(new Shot(path, vp, width, ua, rtrim(origin, "/") + encPath(old[0]) + (old.length > 1 ? "?" + old[1] : ""), scratch.resolve(jobs.size() + "-old.png")));
                jobs.add(new Shot(path, vp, width, ua, rtrim(target, "/") + encPath(path), scratch.resolve(jobs.size() + "-new.png")));
            }
            int height = (int) Math.clamp(lng(opts.get("height"), 3000), 1, 10000);
            if (playwright) {
                writeJson(jobsFile, jobs.stream().map(Shot::job).toList());
                process(List.of("node", js, jobsFile.toString()), reply, err, Math.max(30L, 100L * jobs.size()));
            } else for (Shot s : jobs) {
                List<String> args = new ArrayList<>(List.of(chrome, "--headless=new", "--no-sandbox", "--disable-gpu",
                    "--hide-scrollbars", "--force-device-scale-factor=1", "--window-size=" + s.width + "," + height,
                    "--user-data-dir=" + scratch.resolve("chrome-profile"), "--virtual-time-budget=" + str(env("WP2CF_WAIT_MS"), "15000"),
                    "--run-all-compositor-stages-before-draw", "--screenshot=" + s.file));
                if (s.ua != null) args.add("--user-agent=" + s.ua);
                args.add(s.url);
                process(args, reply, err, 90);
            }
            List<Map<String,Object>> rows = new ArrayList<>();
            for (int i = 0; i < jobs.size(); i += 2) {
                Shot a = jobs.get(i), b = jobs.get(i+1);
                BufferedImage aa = image(a.file), bb = image(b.file);
                var row = new LinkedHashMap<String,Object>();
                row.put("path", a.path); row.put("viewport", a.viewport);
                row.put("old", aa != null ? "ok" : "screenshot failed"); row.put("new", bb != null ? "ok" : "screenshot failed");
                if (aa != null && bb != null) {
                    int ha = playwright ? aa.getHeight() : contentHeight(aa), hb = playwright ? bb.getHeight() : contentHeight(bb);
                    int h = Math.min(playwright ? 5000 : height, Math.max(ha, hb));
                    String slug = trim(a.path, "/").isEmpty() ? "home" : slugify(a.path);
                    Path file = result.resolve(slug + "-" + a.viewport + ".png");
                    row.put("diffPct", diff(aa, bb, a.width, h, file));
                    row.put("heightOld", ha); row.put("heightNew", hb);
                    row.put("image", "migration/compare/" + file.getFileName());
                }
                log("compare " + a.viewport + " " + a.path + " → " + (row.containsKey("diffPct") ? Json.num((Double) row.get("diffPct")) : row.get("new")) + "%");
                rows.add(row);
            }
            rows.sort(Comparator.comparingDouble((Map<String,Object> r) -> r.get("diffPct") instanceof Number n ? n.doubleValue() : 999).reversed());
            writeJson(result.resolve("report.json"), rows);
            var report = new LinkedHashMap<String,Object>();
            report.put("samples", rows.size()); report.put("avgDiffPct", avg(rows));
            report.put("worst", rows.stream().limit(6).toList());
            return report;
        } finally { rrmdir(scratch); }
    }
    static Double avg(List<Map<String,Object>> rows) {
        double sum = 0; int n = 0; // array_sum / count: plain left-to-right sum
        for (var r : rows) if (r.get("diffPct") instanceof Number x) { sum += x.doubleValue(); n++; }
        return n > 0 ? phpRound(sum / n, 2) : null;
    }
    private static boolean process(List<String> args, Path out, Path err, long seconds) throws InterruptedException {
        Process p;
        try { p = new ProcessBuilder(args).redirectOutput(out.toFile()).redirectError(err.toFile()).start(); }
        catch (IOException e) { return false; }
        if (!p.waitFor(seconds, java.util.concurrent.TimeUnit.SECONDS)) {
            p.descendants().forEach(ProcessHandle::destroyForcibly); p.destroyForcibly(); return false;
        }
        return p.exitValue() == 0;
    }
    private static String chrome() {
        List<String> candidates = new ArrayList<>(List.of("chromium", "chromium-browser", "google-chrome", "google-chrome-stable", "chrome"));
        if (env("WP2CF_CHROME") != null) candidates.addFirst(env("WP2CF_CHROME"));
        for (String exe : candidates) {
            if (exe.contains("/") && Files.isExecutable(Path.of(exe))) return exe;
            for (String dir : str(env("PATH"), "").split(":")) if (Files.isExecutable(Path.of(dir, exe))) return Path.of(dir, exe).toString();
        }
        Path cache = Path.of(System.getProperty("user.home"), ".cache/ms-playwright");
        if (Files.isDirectory(cache)) try (var paths = Files.walk(cache, 3)) {
            return paths.filter(p -> p.getFileName().toString().equals("chrome") && Files.isExecutable(p)).findFirst().map(Path::toString).orElse(null);
        } catch (IOException ignored) {}
        return null;
    }
    private static BufferedImage image(Path p) {
        try { return Files.isRegularFile(p) ? ImageIO.read(p.toFile()) : null; } catch (IOException e) { return null; }
    }
    private static int red(int c) { return (c >> 16) & 255; }
    private static int green(int c) { return (c >> 8) & 255; }
    private static int blue(int c) { return c & 255; }
    private static int contentHeight(BufferedImage a) {
        for (int y = a.getHeight()-1; y >= 0; y--) for (int x = 0; x < a.getWidth(); x += 3) {
            int c = a.getRGB(x, y);
            if (red(c) < 250 || green(c) < 250 || blue(c) < 250) return y+1;
        }
        return 1;
    }
    private static int pixel(BufferedImage a, int x, int y) {
        return x < a.getWidth() && y < a.getHeight() ? a.getRGB(x, y) : 0xffffff;
    }
    private static double diff(BufferedImage a, BufferedImage b, int w, int h, Path file) throws IOException {
        var out = new BufferedImage(w * 3 + 20, h, BufferedImage.TYPE_INT_RGB);
        int bad = 0;
        for (int y = 0; y < h; y++) {
            for (int gap = 0; gap < 10; gap++) { out.setRGB(w + gap,y,0x888888); out.setRGB(2*w + 10 + gap,y,0x888888); }
            for (int x = 0; x < w; x++) {
                int c = pixel(a,x,y), d = pixel(b,x,y);
                out.setRGB(x,y,c); out.setRGB(w+10+x,y,d);
                int delta = Math.abs(red(c)-red(d)) + Math.abs(green(c)-green(d)) + Math.abs(blue(c)-blue(d));
                int v = 200 + (red(c)+green(c)+blue(c))/15;
                if (delta > 48) bad++;
                out.setRGB(2*w+20+x,y,delta > 48 ? 0xff0000 : v*0x010101);
            }
        }
        ImageIO.write(out, "png", file.toFile());
        return phpRound(100.0 * bad / ((double) w * h), 2);
    }
}

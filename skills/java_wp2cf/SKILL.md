---
name: java_wp2cf
description: Migrate a public WordPress website to a static site on Cloudflare Workers using Java, without Astro. Survey, export via REST and crawl, preserve old URLs and assets, build, verify coverage, compare screenshots, and prepare a noindex workers.dev preview. Use when the owner asks for the Java edition or types /java_wp2cf <url>.
license: MIT
compatibility: JDK 21+ and Bash. The included Maven wrapper packages the Java CLI with jsoup. Node and Playwright are used for screenshots, with a Chrome CLI fallback. Wrangler via npx and a Cloudflare account are needed for deployment only.
metadata:
  version: "0.1.0"
  derived-from: php_wp2cf 0.1.3
---

# java_wp2cf

`wp2cf` stands for WP (WordPress) to CF (Cloudflare).

Migrate only sites the owner authorizes. Resolve the skill symlink to locate the repository and invoke its `bin/wp2cf` so it cannot accidentally pick up another edition on PATH.

**What runs where.** Java handles survey, REST and HTTP crawl, shell detection, assets, scaffold, build, coverage verification, pixel diff and summary. Node runs only the Playwright helper (`scripts/shot.mjs`) and Wrangler (through `npx`). The migrated site serves static files.

1. Start with `WP2CF_NO_DEPLOY=1 <repo>/bin/wp2cf migrate <url> <workspace>`. The sample targets a home, content and listing page when available. Exit 3 means non-WordPress. Read `migration/survey.json` and stop. Use `--full --concurrency 2` for a full run when requested.
2. Read `migration/verify.json`. Check missing URLs, crawl truncation, empty/oversize files, and links. For full runs cross-check REST counts and sitemap coverage. Query pagination is exported under static paths and the old URL is handled by a small alias script.
3. Review `migration/compare/report.json` and the worst desktop/mobile PNGs. Aim for an average below 2% and no page above 10%. If Playwright is unavailable, the Chrome fallback does not scroll and can overstate lazy-image differences.
4. Adjust the exported `content/pages/*.html`, `content/_data/shells.json`, or `fragments.json` as needed, then rebuild and verify. `export --out <workspace> --no-crawl` reuses the raw HTML. Retain `--sample` when repeating a sample export if changing its crawl mode.
5. Only when authorized and credentials are already available, use `wp2cf deploy <workspace> preview` for a noindex workers.dev URL. Never change DNS for a preview. Production requires explicit owner approval and is separate.
6. Report URL coverage, average and worst diffs, unresolved broken links and static limitations (forms, search, checkout and logins), plus the full preview URL if deployed. Keep secrets out of reports and commits.

Configuration is shared with the PHP and Astro editions through `~/.config/wp2cf/env` and `WP2CF_*`. See the repository README for all commands.

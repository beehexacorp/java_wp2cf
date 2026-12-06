# wp2cf (Java edition)

**wp2cf** migrates a public WordPress site to static HTML on Cloudflare Workers. It discovers pages through REST, sitemaps and links, copies same-site assets at their old paths, rebuilds pages with the original theme HTML and CSS, checks URL coverage, and compares desktop and mobile screenshots.

**Status: early (0.1.0).** The local WordPress fixture exercises sample and full runs. Production themes, plugins, and Workers deployment still need validation.

## Names

| What | Name |
| :-- | :-- |
| Command line | `wp2cf` |
| Maven package | `com.beehexa:java_wp2cf` |
| Claude Code skill | `java_wp2cf` (type `/java_wp2cf <url>`) |
| Repository | `beehexacorp/java_wp2cf` |

## Install

- JDK 21+, Bash, and network access to Maven Central for the first build. The included Maven wrapper downloads Maven. jsoup is the only application dependency.
- Node and Playwright for scrolling screenshots (`npm i -g playwright` and `npx playwright install chromium`), or an installed Chrome/Chromium binary for the no-scroll fallback.
- Node with `npx` and Cloudflare credentials only for Worker deployment.

```bash
git clone https://github.com/beehexacorp/java_wp2cf.git
cd java_wp2cf
./mvnw package
./bin/wp2cf help
export PATH="$PWD/bin:$PATH"

# Install the Claude Code skill without affecting other wp2cf editions.
mkdir -p ~/.claude/skills
ln -s "$PWD/skills/java_wp2cf" ~/.claude/skills/java_wp2cf
```

## Run

```bash
WP2CF_CONFIG=/dev/null WP2CF_NO_DEPLOY=1 wp2cf migrate https://example.com ./example
WP2CF_CONFIG=/dev/null WP2CF_NO_DEPLOY=1 wp2cf migrate https://example.com ./example-full --full --concurrency 2
```

The default sample targets the homepage, a content page and a listing page when available. Only migrate sites you own or have permission to migrate. A non-WordPress site gets a survey report and exit code 3, with no export. By default `migrate` attempts a noindex preview if Wrangler has credentials. Set the config or `WP2CF_NO_DEPLOY=1` to skip it. An explicit `deploy` command is separate.

| Command | Result |
| :-- | :-- |
| `wp2cf migrate <url> [workspace] [--full]` | Survey through summary, with optional preview deployment |
| `wp2cf survey <url> --out <ws>` | WordPress check, REST counts, sitemaps, theme and risks |
| `wp2cf export --out <ws>` | REST metadata, crawl and assets. Also supports `--sample`, `--no-crawl`, `--max-pages` and `--concurrency` |
| `wp2cf scaffold --out <ws>` | Worker config, redirects and headers |
| `wp2cf build --out <ws> [--preview]` | HTML, assets, sitemap, RSS and 404 in `dist/` |
| `wp2cf verify --out <ws> [--strict-links]` | Old URL coverage, broken links, query aliases and asset limits |
| `wp2cf compare --out <ws> --target <url>` | Ranked image diffs and JSON. Supports `--paths`, `--n`, and `--height` (Chrome fallback) |
| `wp2cf deploy <ws> preview\|production` | Build, verify and invoke Wrangler. Preview is noindex and workers.dev only. Production requires owner approval |
| `wp2cf summary <ws>` | JSON run summary |

Config is sourced from `~/.config/wp2cf/env`, or `WP2CF_CONFIG` when set. The Java edition uses the same `WP2CF_*` variables, including `WP2CF_WORKSPACE` (default `$PWD/wp2cf-sites`), `WP2CF_NO_DEPLOY`, `WP2CF_NO_COMPARE`, `WP2CF_NO_PLAYWRIGHT`, `WP2CF_CHROME`, and `WP2CF_WAIT_MS`. `WP2CF_PREVIEW_ZONE` is recognized by scaffold for workspace compatibility, but Java preview deployment strips custom routes without changing the saved config. Wrangler can use `CLOUDFLARE_API_TOKEN` and `CLOUDFLARE_ACCOUNT_ID`. Do not put them in a workspace you plan to share.

## How it differs from the other editions

- **php_wp2cf** uses PHP, curl, PHP DOM and GD. Java uses `java.net.http.HttpClient`, jsoup and JDK ImageIO. The CLI and file formats are shared. jsoup can serialize some HTML differently, and the default random selection of extra screenshot pages may differ. Pass `--paths` to compare the same URLs on both editions.
- **wp2cf** uses Node and Astro for the build. Java renders directly from JSON frontmatter in `content/pages/*.html`, with shared theme shells and fragments in `content/_data/` and assets in `public/`. Neither PHP nor Astro runs during a Java migration.
- Node remains for Playwright (`scripts/shot.mjs`) and Wrangler (via `npx`). The migrated Worker serves static files and does not run Java.

## Compare with PHP

```bash
tests/build-parity.sh [exported-workspace]
tests/sample-parity.sh
tests/full-smoke.sh
```

Set `PHP_WP2CF_REPO` if the PHP checkout is not next to this repository. Build parity copies the same input to two clean workspaces, runs both generators with noindex enabled, and prints a recursive diff or a matching file count. Sample parity runs both pipelines against the same deterministic loopback fixture, reports coverage and six visual comparisons per edition, then checks build parity using the PHP export. These tests never deploy.

## Limits

Coverage measures discovered URLs, not all possible WordPress URLs. Validate it against REST counts, sitemaps and listings before calling a full migration complete. Forms, live search, new comments, carts and logins need separate replacements. Listings are snapshots. JavaScript-only and orphan URLs can be missed. Assets above 25 MB remain on the origin. Subdirectory installs may need Worker routing.

Built by Beehexa. [MIT](LICENSE)

# wp2cf (Java edition)

`wp2cf` stands for WP (WordPress) to CF (Cloudflare).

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

## Results

Sample run (`tests/pipeline-parity.sh`) on the local rich WordPress fixture, both editions on the same machine:

| Edition | URL coverage (sample) | Average visual diff | Comparisons |
| :-- | :-- | :-- | :-- |
| Java (java_wp2cf 0.1.0) | 100% (3/3) | 0.00% | 6 |
| PHP (php_wp2cf 0.1.3) | 100% (3/3) | 0.00% | 6 |

Full and sample runs write byte-identical `content/`, `public/` and `dist/` to the PHP edition (only `exportedAt` differs). Re-running export, scaffold and build on a saved sample workspace of a real Bricks site is byte-identical as well (7 content, 163 public, 169 dist files).

## How it differs from the other editions

- **php_wp2cf** (the reference) uses PHP, curl, PHP 8.4 `Dom\HTMLDocument` (Lexbor) and GD. Java uses `java.net.http.HttpClient`, jsoup and JDK ImageIO. The CLI, workspace layout and every generated file are the same; Java reproduces PHP's HTML serializer, `json_encode`, PCRE, `html_entity_decode`, `round()` and `mt_rand()` behaviour so the outputs match byte for byte, including the extra screenshot pages that compare picks.
- **wp2cf** uses Node and Astro for the build. Java renders directly from JSON frontmatter in `content/pages/*.html`, with shared theme shells and fragments in `content/_data/` and assets in `public/`. Neither PHP nor Astro runs during a Java migration.
- Node remains for Playwright (`scripts/shot.mjs`) and Wrangler (via `npx`). The migrated Worker serves static files and does not run Java.
- `wrangler.jsonc` says "Generated by wp2cf (Java scaffold)" in its first comment line; the JSON is the same. `migrate` runs the local preview server in-process instead of `php -S`. Preview deploys strip custom routes in a temporary config (workers.dev only).

## Dependencies

jsoup (MIT, no transitive dependencies) is the only library. The JDK has no HTML5 parser; jsoup implements the WHATWG tree builder closely enough that, with the corrections in `Html.java`, it builds the same trees as Lexbor on every page we test. Serialization, CSS selector matching (`Css.java`) and JSON are written in this repository, because jsoup's own writer and selector engine differ from PHP's Dom (attribute escaping, case rules, quirks mode). The shaded jar is built by the Maven wrapper; nothing else is downloaded at run time.

## Tests

```bash
tests/pipeline-parity.sh                      # full + sample runs of Java and PHP on the rich fixture, diff of content/ public/ dist/
tests/export-parity.sh <saved-workspace>      # export --no-crawl + scaffold + build of both editions on copies of one workspace, offline
tests/build-parity.sh [exported-workspace]    # both static generators on the same input
tests/sample-parity.sh                        # sample pipelines on the basic fixture, coverage and six visual comparisons each
tests/full-smoke.sh                           # full crawl, query aliases, recursive assets, non-WordPress rejection
```

Set `PHP_WP2CF_REPO` if the PHP checkout is not next to this repository. The fixture (`tests/fixture.py`, `--rich`) serves Vietnamese percent-encoded URLs, entities and `&nbsp;`, inline SVG with `xlink:href`, `<template>`, `<noscript>`, `srcset`, relative images, forms, `?paged=2` and `?query-9-page=2` links and a Vietnamese page with a pagination alias. Fixture ports are picked at random (or `WP2CF_FIXTURE_PORT`). The tests use `WP2CF_CONFIG=/dev/null` and `WP2CF_NO_DEPLOY=1` and never deploy. `export-parity.sh` is fully offline: every HTTP request of both editions goes to a closed local proxy port (`*_proxy` variables, and the same proxy as JVM system properties through `JAVA_TOOL_OPTIONS`), so REST lookups and asset downloads fail the same way in both, and the saved `public/` is copied in so already-downloaded assets are reused. It never contacts the site the workspace came from.

## Limits

Coverage measures discovered URLs, not all possible WordPress URLs. Validate it against REST counts, sitemaps and listings before calling a full migration complete. Forms, live search, new comments, carts and logins need separate replacements. Listings are snapshots. JavaScript-only and orphan URLs can be missed. Assets above 25 MB remain on the origin. Subdirectory installs may need Worker routing.

## Known issues

- The HTML parser is jsoup with corrections, not Lexbor. Checked constructs that match PHP: misnested formatting (`<b>1<i>2</b>3</i>`), foster-parented table text, `<template>` (content not searchable, serialized), SVG/MathML foreign content and attribute case, `<noscript>` in `<head>` with scripting off, whitespace before `<head>` and after `</body>`, CR/CRLF, surrogate character references, `<plaintext>`, nested forms and buttons. Constructs not covered by tests (for example `<frameset>` pages, deeply nested adoption-agency cases beyond the eight-step limit, or `<select>` with unusual content) may still build a different tree than PHP; `tests/export-parity.sh` on a saved workspace shows any such difference as a diff.
- CSS selectors are limited to what wp2cf uses (type, `*`, `#id`, `.class`, attribute operators, descendant and child combinators). Pseudo-classes such as `:not()` match nothing.
- A page in a legacy (non-UTF-8) encoding is decoded as UTF-8 by both editions; invalid bytes become U+FFFD.

Built by Beehexa. [MIT](LICENSE)

## Read more on beehexa.com

- [We Moved a 216-Page WordPress Site to Static: Full Results](https://www.beehexa.com/blog/wordpress-to-static-benchmark/), the benchmark behind the numbers
- [Convert WordPress to a Static Site: 4 Methods Compared](https://www.beehexa.com/blog/wordpress-to-static-site/)
- [How to Migrate a WordPress Site to a New Host, or to a Static Site](https://www.beehexa.com/blog/migrate-wordpress-site/)
- [About this edition and the other wp2cf editions](https://www.beehexa.com/resources/open-source/java_wp2cf/)

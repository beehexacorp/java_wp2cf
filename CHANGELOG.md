# Changelog

## Unreleased

- `tests/export-parity.sh` is fully offline: all HTTP goes to a closed local proxy port (also for the JVM) and the saved `public/` is reused, so it never contacts the site the workspace came from.

## 0.1.0 — early

Status: early. Byte-for-byte parity with php_wp2cf 0.1.3 on the rich fixture (full and sample) and on a saved workspace of a real Bricks site; production themes and Workers deployment still need more validation.

- Parity fixes: empty shell root path falls back to `<main>` like PHP; CR/CRLF normalised before parsing; `<noscript>` in `<head>` parsed with scripting off; whitespace placement around `<head>`/`<body>`; surrogate references; Lexbor selector case rules and quirks mode (`Css.java`); HTML 4.01 `html_entity_decode`; `json_encode` floats; `round()`; MT19937 `mt_rand()` for compare; query-alias JSON; byte-exact CSS assets; survey, verify, scaffold and summary file formats and key order.
- Tests: `pipeline-parity.sh` (rich fixture, full + sample) and `export-parity.sh` from the Python edition; random fixture ports.

- First early release of the Java 21 edition with a Maven wrapper and the `wp2cf` CLI.
- Adds survey, REST export, sample and full crawling, theme shell and fragment extraction, and static generation without Astro.
- Adds URL verification, desktop/mobile pixel diffs, noindex workers.dev preview support, and JSON summary.
- Adds offline fixtures and a byte-for-byte PHP build comparison.

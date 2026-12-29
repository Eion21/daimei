# Daimei changelog

This file records Daimei fork changes. The original [Mihon changelog](CHANGELOG.md) remains the separate upstream history.

## Unreleased

- Added novel source integration and a text reader with chapter navigation and progress handling.
- Extended backup and restore, source integrity, and reader controls for novel content.
- Consolidating Daimei identity: removed stale localized Mihon donation solicitations and the inherited Firebase configuration while retaining disabled telemetry and upstream attribution.
- Documented the deliberate Kitsu User-Agent compatibility exception and separated fork documentation from upstream history.
- No extension repository is configured by default: the user adds every repository, including Daimei's own catalog, which is now removable. The Extensions tab and the repository screen say that repositories and extensions are third-party and that the user is responsible for the content they access. Built-in site names were removed from the app.
- Reader: the reading time is now recorded in History (it was always 0); an incognito source writes no history or reading progress; asking for the next chapter from the end of a chapter marks it read, including chapters that fit on one screen; the chapter being read survives process death; an unchanged position is no longer saved repeatedly; chapter parsing no longer runs on the main thread.
- The source name no longer shows as an object id on the entry screen; the reader settings, the read percentage and the History time are translated into Spanish.
- Novel extensions use the app's network client (derived from NetworkHelper without changing it): shared cookies with WebView, Cloudflare solving, DNS over HTTPS and the configurable browser User-Agent, with the same timeouts and failure contract. The host User-Agent always wins, Host can't be set, an extension Cookie header is dropped (cookies come from the jar only), Referer and other headers pass. Requests are limited to 3 per second per host.
- Covers of novel sources are fetched with that same client and headers; covers of other sources keep their own.
- When a chapter fails to open, the reader offers "Open in WebView" for the chapter's page (http/https only), with the app User-Agent and the shared cookies; coming back reloads the chapter. Verified by unit tests; not exercised on a device, as no installable source in Tinydroid triggered a failure or a Cloudflare check.
- Execution consent for catalog-installed extensions is persisted, bound by HMAC to the package, version, current signers, artifact digest and install stamp, so the extensions keep loading after a restart and in background updates; a signer change, reinstall, uninstall, update or revocation removes it (docs/s39-execution-isolation.md, "Risk 2 revision").
- Two extensions can no longer declare the same novel source: the package already using the id keeps it and the newcomer is refused ("Source conflict"); with both installed at start-up neither loads. Before, the last one registered silently took over the other's library rows and reading progress.
- Backported the Mihon v0.21.3 streaming backup. Creating a backup reads one novel's downloaded text at a time instead of the whole library's, and restoring closes a batch once it holds about 8 MiB of novel text. Backups keep the same format in both directions.
- Backported the Mihon v0.21.3 WebView fixes: source headers are only sent to the source's own site, and an `Origin` header no longer crashes WebView. The Cloudflare banner no longer opens an empty link.

# Third-party CloudStream Anime plugins

SANY IPTV's built-in Anime Series section is restricted to these two Hindi providers:

- **Animedubhindi** — upstream package: https://raw.githubusercontent.com/phisher98/cloudstream-extensions-phisher/builds/Animedubhindi.cs3
- **Animesalt** — upstream package: https://raw.githubusercontent.com/phisher98/cloudstream-extensions-phisher/builds/Animesalt.cs3

Upstream repository and live package index:
https://github.com/phisher98/cloudstream-extensions-phisher

SANY reads the upstream `plugins.json` index, verifies package metadata and SHA-256, installs/updates only these two allowlisted providers, and removes other Anime packages from its private extension storage during synchronization. Both the smartphone and Android TV apps use this shared provider manager.

## Indflix — MultiMovies

- Provider: **MultiMovies v51**
- Upstream source: https://github.com/dipender98/Indflix/tree/main/Multimovies
- Binary package: https://raw.githubusercontent.com/dipender98/Indflix/builds/Multimovies.cs3
- License: GPL-3.0; upstream `LICENSE` and `NOTICE` are included with the imported source under `cloudstream-original/Indflix-Multimovies/`.
- The full Kotlin source and upstream unit tests are preserved there. SANY distributes the original plugin package without modifying its contents; the app-side Movie screen only controls installation, manual selection, display, and playback handoff.

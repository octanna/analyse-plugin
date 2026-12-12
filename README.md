<p align="center">
  <img src=".github/banner.png" alt="Analyse — Understand your players. Grow your server." width="100%">
</p>

<p align="center">
  <strong>Understand your players. Grow your server.</strong><br/>
  <sub>Minecraft server analytics — Paper / Spigot / Purpur / Folia + Velocity / BungeeCord</sub>
</p>

# Analyse

Lightweight player & server analytics for **Paper / Spigot / Purpur / Folia**, **Velocity** and **BungeeCord**.
No open ports. No extra database. No lag — joins reach the dashboard in seconds.

[![Build](https://github.com/octanna/Analyse/actions/workflows/build.yml/badge.svg)](https://github.com/octanna/Analyse/actions/workflows/build.yml)
[![License](https://img.shields.io/badge/license-Proprietary-red.svg)](./LICENSE)

---

### Backends

| Module | Jar | Target | Scheduler |
|---|---|---|---|
| `paper` | `analyse-paper-0.1.0.jar` | Paper 1.21+, Spigot, Purpur | Bukkit async |
| `folia` | `analyse-folia-0.1.0.jar` | Folia 1.21+ (regionised) | `ScheduledExecutorService` — never touches a region thread |
| `velocity` | `analyse-velocity-0.1.0.jar` | Velocity 3.3+ (proxy) | Velocity scheduler |
| `bungeecord` | `analyse-bungeecord-0.1.0.jar` | BungeeCord (proxy) | BungeeCord scheduler |

All four flush **every 10s** (heartbeat `online[]` even when empty) **plus** a `flushSoon()` debounced 1s after every join/quit, so first batch arrives after a join in ~1s, not 30s.

---

### Install

1. **Drop the jar** into `plugins/` (Paper/Folia) or Velocity `plugins/`.
2. **Start once** to generate `plugins/Analyse/config.yml` + `server-id.txt`.
3. **Get your key** at [analyse.mechobliterate.com/dashboard/settings](https://analyse.mechobliterate.com/dashboard/settings) (shown once — store it).
   ```yaml
   # plugins/Analyse/config.yml
   api-key: "av_live_…"
   endpoint: "https://analyse.mechobliterate.com/api/v1/ingest"
   batch-interval-seconds: 10
   update-check:
     enabled: true
     period-hours: 24
     notify-on-join: true
   ```
   Or in-game (Paper): `/analyse link av_live_…` — writes `config.yml` and flushes.
4. **Restart** — first heartbeat should arrive within ~10s. Check `/analyse status`.

*Do not paste the key in chat/logs — it’s a Bearer token, hashed server-side.*

#### Proxy (Velocity / BungeeCord)

`plugins/analyse/config.yml` uses the **same** endpoint, but lower-case folder name. Both proxies track login/disconnect sessions and always emit `online[]` for the whole network. If a backend also reports, keep only one reporting per player — let the proxy be the online authority, or let the backend handle per-mode sessions and the proxy handle network heartbeat. Either is workable; don’t have both emit the same `player_uuid` to the same `server_id` (use network `parent_server_id` grouping on the dashboard).

---

### Commands

All are one line per subcommand (tab-complete identical across platforms):

```
/analyse status
/analyse update
/analyse link <api-key>
/analyse reload
/analyse event <name> [value] [player]
```

Tab-completes `status`/`update`/`link`/`reload`/`event` on the first arg and online player names after `event` (per [PluginCommand Javadoc](https://jd.papermc.io/paper/1.21.3/org/bukkit/command/PluginCommand.html) and `SimpleCommand#suggest`).

*Status* is a single line:
```
71fd06d7 | online | analyse.mechobliterate.com/api/v1/ingest | queue 0/10000 dropped 0
```
Same output for Paper/Folia/Velocity (MiniMessage).


### Custom events (API)

```java
// from another plugin or /analyse event Gems 63 [player]
AnalyseAPI.trackStat(player, "Gems", 63);
AnalyseAPI.trackStat(player, "Votes", 11);
```

`POST /api/v1/ingest` is `batch_id`-idempotent: `5xx` retries `1s→15s`, `4xx` drops, queue bounded 10k. Every batch carries `online[]` — the ingest reconciler closes any `leftAt IS NULL` not listed, which is how a `kill -9` (no `player_quit`) doesn’t leave “online” forever. Dashboard `closeStaleSessions(lastSeenAt + 3min)` is the second gate.

---

### Architecture

```
plugin/
├── core/       pure Java — models, queue, OkHttp client, config, ui.Chat, update.Checker
│                no Bukkit/Velocity deps, fully shaded (OkHttp+Jackson+SnakeYAML)
├── paper/      Bukkit listener @ MONITOR, Flush via Bukkit scheduler (both 10s + flushSoon)
├── folia/      same listener, flush via off-region ScheduledExecutorService (thread-safe)
├── velocity/   PostLogin/Disconnect + ServerConnected, flush via Velocity scheduler
└── bungeecord/ PostLogin/Disconnect, flush via BungeeCord scheduler
```

`server-id.txt` (UUID, generated on first start) is the plugin's local identity, shown by `/analyse status`. The dashboard identifies the server from the API key itself — `server_api_key` stores only its SHA-256 (`key_hash`), presented as `Authorization: Bearer`. You do not need to copy the server-id anywhere.

---

### Security / Privacy

- `api-key` never logged, stored as hash.
- Only `hashed_ip` (SHA-256) leaves the server; country is resolved from that hash server-side and stored as `country_code` only (GDPR minimisation). `sendIpForCountry: true` opts in to sending IP for server-side GeoIP, still discarded after lookup.
- Bedrock players joining through Geyser/Floodgate are recorded with `client_type: "bedrock"` (Java players: `"java"`). Detection uses the Geyser/Floodgate APIs reflectively when those plugins are present, falling back to Geyser's `.` name prefix. No hard dependency.
- `analyse.admin` (op) gates `link/reload/event`. `/analyse optout` is local session-only.
- Update check hits `https://api.github.com/repos/octanna/Analyse/releases/latest` with no token (60/hr/IP). Disable with `update-check.enabled: false`. Rate-limited 403 just retries next period.

---

### Building

Java 21, Maven Wrapper — CI runs `mvn -DskipTests verify` on pushes touching `plugin/**`. Shaded with relocation (`lib.okhttp3`, `lib.jackson`, `lib.yaml`).

```bash
cd plugin
mvn -DskipTests verify
# jars in paper/target/, folia/target/, velocity/target/, bungeecord/target/
```

---

### Status

Private repo. Releases contain the four jars as Release assets — don’t check jars into git (`.gitignore: **/target/**, *.jar`).

Roadmap (not in build yet):
- PlaceholderAPI expansion (`%analyse_stat_Gems%`)
- Dashboard per-mode breakdown (currently network aggregated via `parent_server_id`)

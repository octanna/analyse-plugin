<p align="center">
  <img src=".github/banner.png" alt="Analyse: understand your players, grow your server" width="100%">
</p>

# Analyse

Player analytics for Minecraft servers on Paper, Purpur, Folia, Velocity and BungeeCord. The plugin sends data to [useanalyse.com](https://www.useanalyse.com) over HTTPS, so you don't open any ports.

[![Build](https://github.com/octanna/analyse-plugin/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/octanna/analyse-plugin/actions/workflows/build.yml)
[![License](https://img.shields.io/badge/license-proprietary-lightgrey.svg)](./LICENSE)

**[Download the latest plugin](https://www.useanalyse.com/docs/installation)** or get it from [Releases](https://github.com/octanna/analyse-plugin/releases). `main` can include changes that are not in a release yet.

---

### Platforms

| Module | Jar | Target |
|---|---|---|
| `paper` | `analyse-paper.jar` | Paper 1.21+, Purpur |
| `folia` | `analyse-folia.jar` | Folia 1.21+ |
| `velocity` | `analyse-velocity.jar` | Velocity 3.3+ (proxy) |
| `bungeecord` | `analyse-bungeecord.jar` | BungeeCord (proxy) |

The Paper and Folia jars ship only a `paper-plugin.yml`, so plain Spigot can't load them.

---

### Install

1. Put the jar in `plugins/` and start the server once. It writes `plugins/Analyse/config.yml` (`plugins/analyse/config.yml` on Velocity).
2. Create a server at [useanalyse.com/dashboard](https://www.useanalyse.com/dashboard) and copy its key (shown once).
3. Run `/analyse link <api-key>` from the console. It saves the key to `config.yml` and connects within about a second.

```yaml
api-key: "av_live_…"
endpoint: "https://useanalyse.com/api/v1/ingest"
batch-interval-seconds: 10
max-batch-size: 100
log-level: "INFO" # DEBUG shows why data isn't sending
send-ip-for-country: true
update-check:
  enabled: true
  period-hours: 24
  notify-on-join: true
```

The key is a Bearer token. Keep it out of chat and logs.

#### Networks

Install the proxy jar on the proxy and the Paper or Folia jar on each backend. Give each its own key, then link the backends to the proxy in the dashboard settings.

---

### Commands

Every command needs `analyse.admin`.

| Command | What it does |
|---|---|
| `/analyse status` | Shows the version, whether an API key is added, and whether an update is out. It does not test the connection. Also shows dropped events, if any |
| `/analyse link <api-key>` | Sets the key and sends right away. Saved to `config.yml` |
| `/analyse event <name> [value] [player]` | Sends a custom event. The console must name a player |
| `/analyse referrer <code>` | Sets the default referrer. Saved to `config.yml` |
| `/analyse reload` | Re-reads `config.yml`. Queued events are kept |
| `/analyse update` | Downloads and installs the newest version. Restart to finish |

### Java API (Paper and Purpur only)

Custom stats need this API, so they only work on Paper and Purpur. Folia, Velocity and BungeeCord have no Java API and can only send custom events, with `/analyse event`.

```java
import net.analyse.paper.AnalyseAPI;

AnalyseAPI.trackStat(player, "Gems", 63);
AnalyseAPI.trackCustomEvent(player, "dungeon_cleared", 1.0, Map.of("dungeon", "ember"));
double gems = AnalyseAPI.getStat(player, "Gems"); // cached, never blocks
```

With PlaceholderAPI installed, the Paper jar also registers `%analyse_playtime%`, `%analyse_sessions%`, `%analyse_stat_<name>%`, `%analyse_stat_<name>_rank%` and the leaderboard placeholders.

`trackStat` works on every plan. Custom events, `getStat` and the placeholders need Pro or Network; on Free, reads return 0.

---

### Architecture

```
.
├── core/       pure Java: Dispatcher, queue, models, JDK HTTP client, JSON/YAML readers, update checker
├── paper/      Bukkit listener, Java API, PlaceholderAPI expansion
├── folia/      same listener, never touches a region thread
├── velocity/   PostLogin / Disconnect
└── bungeecord/ PostLogin / Disconnect
```

All four platforms send through core's `Dispatcher`:

- One background thread, so only one request is in flight at a time.
- Queued events go out every 10 s (`batch-interval-seconds`). A join or quit sends within about a second, with everything else from that second in the same request.
- An idle server checks in every 25 s. The full `online[]` list goes out with the first batch, then every 5 minutes, and right after an outage, a rejected batch or dropped events.
- Bodies over 256 bytes are gzipped.
- Network errors, 5xx, 408 and 429 are retried with the same batch id after 2 s, 4 s and so on, up to 60 s. The server ignores a batch id it already has. Any other 4xx drops the batch and pauses sending for 60 s.
- Joins and quits are sent before anything else that is waiting, also when the server stops.
- A request holds up to 100 events (`max-batch-size`). When only stats are waiting it can hold 1,000, unless `max-batch-size` is set below 100.
- The queue holds 10,000 events in memory. More than that are dropped and counted: stats and custom events first, joins and quits only when nothing else is left.
- Each session is closed exactly once. After a crash with no quit events, the server closes sessions missing from the next `online[]`, or after 3 minutes of silence.

`server-id.txt` is a local id written on first start. The dashboard identifies the server by its API key, so nobody needs to copy it.

---

### Security and privacy

The plugin sends player names and UUIDs, Java or Bedrock, game version, join and quit times, session length, who is online, the server address the player typed to join, the player's IP address (for their country, off with `send-ip-for-country: false`), and the custom events and stats you send.

- The key is only sent over `https://`, or `http://` to localhost for testing. Analyse stores its SHA-256 hash.
- With `send-ip-for-country` on (the default), the player's IP is sent so the server can look up a country code. The IP is not stored. No hashed IP is sent.
- Bedrock players (Geyser/Floodgate) are sent as `client_type: "bedrock"`. Neither plugin is required.
- Joins include the player's skin texture hash, so the dashboard can show their head.
- The update check reads `https://useanalyse.com/api/plugin/latest`. `/analyse update` downloads from the same origin and installs only if the SHA-256 matches. Paper and Folia use the server's update folder (`plugins/update/`). Velocity and BungeeCord replace the plugin jar. Turn it all off with `update-check.enabled: false`.
- Report security issues to [security@useanalyse.com](mailto:security@useanalyse.com).

---

### Building

Java 21 and Maven:

```bash
mvn verify
```

Each jar is written to its module's `target/` folder. `mvn verify` also runs the unit tests in `core/`, and CI runs the same command on every pull request.

Core has no runtime dependencies, so the Paper, Folia and Velocity jars hold only Analyse's own classes. BungeeCord also bundles Adventure, relocated to `net.analyse.bungeecord.lib.kyori`.

### Releases

Each release is tagged `v<version>` and carries the four jars and `SHA256SUMS.txt`. useanalyse.com serves those same files.

Publishing a release also uploads it to Modrinth and Hangar (`.github/workflows/publish.yml`). Each site needs a secret and a repository variable: `MODRINTH_TOKEN` and `MODRINTH_PROJECT`, `HANGAR_API_KEY` and `HANGAR_PROJECT`. Run the workflow by hand with a tag to publish an existing release. SpigotMC has no upload API, so copy the notes from the run summary and post them there.

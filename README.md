<p align="center">
  <img src=".github/banner.png" alt="Analyse: understand your players, grow your server" width="100%">
</p>

# Analyse

Player analytics for Minecraft servers. The plugin sends data to [useanalyse.com](https://www.useanalyse.com) over HTTPS, so you don't open any ports.

[![Build](https://github.com/octanna/analyse-plugin/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/octanna/analyse-plugin/actions/workflows/build.yml)
[![License](https://img.shields.io/badge/license-proprietary-lightgrey.svg)](./LICENSE)

**[Download the latest plugin](https://www.useanalyse.com/docs/installation)**. The source here is version 0.2.0, which is older than the download.

## Setup

These steps are for jars built from this source. The Paper jar is for Paper and Purpur (1.21+), not Spigot. Folia, Velocity and BungeeCord have their own jars.

1. Put the jar in `plugins/` and start the server.
2. Copy your API key from [your dashboard settings](https://www.useanalyse.com/dashboard/settings).
3. Set `api-key` in `plugins/Analyse/config.yml` and restart. On Velocity, create `plugins/analyse/config.yml` yourself:

   ```yaml
   api-key: "your key"
   ```

## Commands

All need the `analyse.admin` permission.

| Command | What it does |
|---|---|
| `/analyse status` | Shows whether an API key is set |
| `/analyse link <api-key>` | Saves your API key (not on Velocity) |
| `/analyse reload` | Reloads the config |
| `/analyse event <name> [value] [player]` | Sends a custom event |
| `/analyse referrer <code>` | Sets the referrer for players who join by IP |
| `/analyse update` | Checks GitHub, which has no releases. Use the download link above |

Custom events need a Pro or Network plan.

## What gets sent

- Player name and UUID, and whether they play Java or Bedrock
- Join and quit times, session length and who is online
- The server address the player typed to join
- The player's IP address, used to show their country. Set `send-ip-for-country: false` to stop sending it.
- Custom events and stats you send

The plugin also checks GitHub for new releases. Set `update-check.enabled: false` to turn that off.

## For developers

Other Paper plugins can send events and stats:

```java
AnalyseAPI.trackCustomEvent(player, "crate_opened", 1.0);
AnalyseAPI.trackStat(player, "Gems", 63);
```

With PlaceholderAPI installed, Paper servers get `%analyse_playtime%`, `%analyse_sessions%` and `%analyse_stat_<name>%`. These need a Pro or Network plan.

Build with JDK 21 and Maven:

```bash
mvn verify
```

Each jar is written to its module's `target/` folder.

## Security

Report vulnerabilities to [security@useanalyse.com](mailto:security@useanalyse.com).

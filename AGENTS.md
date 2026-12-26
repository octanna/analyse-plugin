# Agent notes

## Shared machine

- Run one Maven build at a time, as `mvn -B verify`. If a `useanalyse.com` checkout with `scripts/heavy.sh` is on this machine, run it through that: `bash <checkout>/scripts/heavy.sh mvn -B verify`.
- Stop any Minecraft servers and containers you start before you finish.

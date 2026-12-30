# Agent notes

## Shared machine

- Run one Maven build at a time, as `mvn -B verify`. If a `useanalyse.com` checkout with `scripts/heavy.sh` is on this machine, run it through that: `bash <checkout>/scripts/heavy.sh mvn -B verify`.
- Stop any Minecraft servers and containers you start before you finish.

## Usage limits

- Run one agent at a time unless asked for more, and start a new task in a fresh thread.
- Send Maven output to a file and read the end: `mvn -B -ntp verify > "$TMPDIR/mvn.log" 2>&1; tail -40 "$TMPDIR/mvn.log"`.
- While fixing a failure, build only the module you changed (`-pl <module> -am`). Run the full build once before pushing.
- Do not wait with `sleep` loops. Run the command in the background or use a monitor.

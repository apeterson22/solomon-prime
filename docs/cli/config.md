---
summary: "CLI reference for `solomonprime config` (get/set/unset config values)"
read_when:
  - You want to read or edit config non-interactively
title: "config"
---

# `solomonprime config`

Config helpers: get/set/unset values by path. Run without a subcommand to open
the configure wizard (same as `solomonprime configure`).

## Examples

```bash
solomonprime config get browser.executablePath
solomonprime config set browser.executablePath "/usr/bin/google-chrome"
solomonprime config set agents.defaults.heartbeat.every "2h"
solomonprime config set agents.list[0].tools.exec.node "node-id-or-name"
solomonprime config unset tools.web.search.apiKey
```

## Paths

Paths use dot or bracket notation:

```bash
solomonprime config get agents.defaults.workspace
solomonprime config get agents.list[0].id
```

Use the agent list index to target a specific agent:

```bash
solomonprime config get agents.list
solomonprime config set agents.list[1].tools.exec.node "node-id-or-name"
```

## Values

Values are parsed as JSON5 when possible; otherwise they are treated as strings.
Use `--strict-json` to require JSON5 parsing. `--json` remains supported as a legacy alias.

```bash
solomonprime config set agents.defaults.heartbeat.every "0m"
solomonprime config set gateway.port 19001 --strict-json
solomonprime config set channels.whatsapp.groups '["*"]' --strict-json
```

Restart the gateway after edits.

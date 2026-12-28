---
summary: "CLI reference for `solomonprime daemon` (legacy alias for gateway service management)"
read_when:
  - You still use `solomonprime daemon ...` in scripts
  - You need service lifecycle commands (install/start/stop/restart/status)
title: "daemon"
---

# `solomonprime daemon`

Legacy alias for Gateway service management commands.

`solomonprime daemon ...` maps to the same service control surface as `solomonprime gateway ...` service commands.

## Usage

```bash
solomonprime daemon status
solomonprime daemon install
solomonprime daemon start
solomonprime daemon stop
solomonprime daemon restart
solomonprime daemon uninstall
```

## Subcommands

- `status`: show service install state and probe Gateway health
- `install`: install service (`launchd`/`systemd`/`schtasks`)
- `uninstall`: remove service
- `start`: start service
- `stop`: stop service
- `restart`: restart service

## Common options

- `status`: `--url`, `--token`, `--password`, `--timeout`, `--no-probe`, `--deep`, `--json`
- `install`: `--port`, `--runtime <node|bun>`, `--token`, `--force`, `--json`
- lifecycle (`uninstall|start|stop|restart`): `--json`

## Prefer

Use [`solomonprime gateway`](/cli/gateway) for current docs and examples.

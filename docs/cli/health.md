---
summary: "CLI reference for `solomonprime health` (gateway health endpoint via RPC)"
read_when:
  - You want to quickly check the running Gateway’s health
title: "health"
---

# `solomonprime health`

Fetch health from the running Gateway.

```bash
solomonprime health
solomonprime health --json
solomonprime health --verbose
```

Notes:

- `--verbose` runs live probes and prints per-account timings when multiple accounts are configured.
- Output includes per-agent session stores when multiple agents are configured.

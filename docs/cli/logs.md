---
summary: "CLI reference for `solomonprime logs` (tail gateway logs via RPC)"
read_when:
  - You need to tail Gateway logs remotely (without SSH)
  - You want JSON log lines for tooling
title: "logs"
---

# `solomonprime logs`

Tail Gateway file logs over RPC (works in remote mode).

Related:

- Logging overview: [Logging](/logging)

## Examples

```bash
solomonprime logs
solomonprime logs --follow
solomonprime logs --json
solomonprime logs --limit 500
solomonprime logs --local-time
solomonprime logs --follow --local-time
```

Use `--local-time` to render timestamps in your local timezone.

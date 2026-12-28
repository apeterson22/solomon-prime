---
summary: "CLI reference for `solomonprime reset` (reset local state/config)"
read_when:
  - You want to wipe local state while keeping the CLI installed
  - You want a dry-run of what would be removed
title: "reset"
---

# `solomonprime reset`

Reset local config/state (keeps the CLI installed).

```bash
solomonprime reset
solomonprime reset --dry-run
solomonprime reset --scope config+creds+sessions --yes --non-interactive
```

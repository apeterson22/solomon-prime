---
summary: "CLI reference for `solomonprime devices` (device pairing + token rotation/revocation)"
read_when:
  - You are approving device pairing requests
  - You need to rotate or revoke device tokens
title: "devices"
---

# `solomonprime devices`

Manage device pairing requests and device-scoped tokens.

## Commands

### `solomonprime devices list`

List pending pairing requests and paired devices.

```
solomonprime devices list
solomonprime devices list --json
```

### `solomonprime devices remove <deviceId>`

Remove one paired device entry.

```
solomonprime devices remove <deviceId>
solomonprime devices remove <deviceId> --json
```

### `solomonprime devices clear --yes [--pending]`

Clear paired devices in bulk.

```
solomonprime devices clear --yes
solomonprime devices clear --yes --pending
solomonprime devices clear --yes --pending --json
```

### `solomonprime devices approve [requestId] [--latest]`

Approve a pending device pairing request. If `requestId` is omitted, SolomonPrime
automatically approves the most recent pending request.

```
solomonprime devices approve
solomonprime devices approve <requestId>
solomonprime devices approve --latest
```

### `solomonprime devices reject <requestId>`

Reject a pending device pairing request.

```
solomonprime devices reject <requestId>
```

### `solomonprime devices rotate --device <id> --role <role> [--scope <scope...>]`

Rotate a device token for a specific role (optionally updating scopes).

```
solomonprime devices rotate --device <deviceId> --role operator --scope operator.read --scope operator.write
```

### `solomonprime devices revoke --device <id> --role <role>`

Revoke a device token for a specific role.

```
solomonprime devices revoke --device <deviceId> --role node
```

## Common options

- `--url <url>`: Gateway WebSocket URL (defaults to `gateway.remote.url` when configured).
- `--token <token>`: Gateway token (if required).
- `--password <password>`: Gateway password (password auth).
- `--timeout <ms>`: RPC timeout.
- `--json`: JSON output (recommended for scripting).

Note: when you set `--url`, the CLI does not fall back to config or environment credentials.
Pass `--token` or `--password` explicitly. Missing explicit credentials is an error.

## Notes

- Token rotation returns a new token (sensitive). Treat it like a secret.
- These commands require `operator.pairing` (or `operator.admin`) scope.
- `devices clear` is intentionally gated by `--yes`.
- If pairing scope is unavailable on local loopback (and no explicit `--url` is passed), list/approve can use a local pairing fallback.

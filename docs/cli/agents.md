---
summary: "CLI reference for `solomonprime agents` (list/add/delete/bindings/bind/unbind/set identity)"
read_when:
  - You want multiple isolated agents (workspaces + routing + auth)
title: "agents"
---

# `solomonprime agents`

Manage isolated agents (workspaces + auth + routing).

Related:

- Multi-agent routing: [Multi-Agent Routing](/concepts/multi-agent)
- Agent workspace: [Agent workspace](/concepts/agent-workspace)

## Examples

```bash
solomonprime agents list
solomonprime agents add work --workspace ~/.solomonprime/workspace-work
solomonprime agents bindings
solomonprime agents bind --agent work --bind telegram:ops
solomonprime agents unbind --agent work --bind telegram:ops
solomonprime agents set-identity --workspace ~/.solomonprime/workspace --from-identity
solomonprime agents set-identity --agent main --avatar avatars/solomonprime.png
solomonprime agents delete work
```

## Routing bindings

Use routing bindings to pin inbound channel traffic to a specific agent.

List bindings:

```bash
solomonprime agents bindings
solomonprime agents bindings --agent work
solomonprime agents bindings --json
```

Add bindings:

```bash
solomonprime agents bind --agent work --bind telegram:ops --bind discord:guild-a
```

If you omit `accountId` (`--bind <channel>`), SolomonPrime resolves it from channel defaults and plugin setup hooks when available.

### Binding scope behavior

- A binding without `accountId` matches the channel default account only.
- `accountId: "*"` is the channel-wide fallback (all accounts) and is less specific than an explicit account binding.
- If the same agent already has a matching channel binding without `accountId`, and you later bind with an explicit or resolved `accountId`, SolomonPrime upgrades that existing binding in place instead of adding a duplicate.

Example:

```bash
# initial channel-only binding
solomonprime agents bind --agent work --bind telegram

# later upgrade to account-scoped binding
solomonprime agents bind --agent work --bind telegram:ops
```

After the upgrade, routing for that binding is scoped to `telegram:ops`. If you also want default-account routing, add it explicitly (for example `--bind telegram:default`).

Remove bindings:

```bash
solomonprime agents unbind --agent work --bind telegram:ops
solomonprime agents unbind --agent work --all
```

## Identity files

Each agent workspace can include an `IDENTITY.md` at the workspace root:

- Example path: `~/.solomonprime/workspace/IDENTITY.md`
- `set-identity --from-identity` reads from the workspace root (or an explicit `--identity-file`)

Avatar paths resolve relative to the workspace root.

## Set identity

`set-identity` writes fields into `agents.list[].identity`:

- `name`
- `theme`
- `emoji`
- `avatar` (workspace-relative path, http(s) URL, or data URI)

Load from `IDENTITY.md`:

```bash
solomonprime agents set-identity --workspace ~/.solomonprime/workspace --from-identity
```

Override fields explicitly:

```bash
solomonprime agents set-identity --agent main --name "SolomonPrime" --emoji "🦞" --avatar avatars/solomonprime.png
```

Config sample:

```json5
{
  agents: {
    list: [
      {
        id: "main",
        identity: {
          name: "SolomonPrime",
          theme: "space lobster",
          emoji: "🦞",
          avatar: "avatars/solomonprime.png",
        },
      },
    ],
  },
}
```

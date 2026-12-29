---
summary: "CLI reference for `solomonprime channels` (accounts, status, login/logout, logs)"
read_when:
  - You want to add/remove channel accounts (WhatsApp/Telegram/Discord/Google Chat/Slack/Mattermost (plugin)/Signal/iMessage)
  - You want to check channel status or tail channel logs
title: "channels"
---

# `solomonprime channels`

Manage chat channel accounts and their runtime status on the Gateway.

Related docs:

- Channel guides: [Channels](/channels/index)
- Gateway configuration: [Configuration](/gateway/configuration)

## Common commands

```bash
solomonprime channels list
solomonprime channels status
solomonprime channels capabilities
solomonprime channels capabilities --channel discord --target channel:123
solomonprime channels resolve --channel slack "#general" "@jane"
solomonprime channels logs --channel all
```

## Add / remove accounts

```bash
solomonprime channels add --channel telegram --token <bot-token>
solomonprime channels remove --channel telegram --delete
```

Tip: `solomonprime channels add --help` shows per-channel flags (token, app token, signal-cli paths, etc).

When you run `solomonprime channels add` without flags, the interactive wizard can prompt:

- account ids per selected channel
- optional display names for those accounts
- `Bind configured channel accounts to agents now?`

If you confirm bind now, the wizard asks which agent should own each configured channel account and writes account-scoped routing bindings.

You can also manage the same routing rules later with `solomonprime agents bindings`, `solomonprime agents bind`, and `solomonprime agents unbind` (see [agents](/cli/agents)).

When you add a non-default account to a channel that is still using single-account top-level settings (no `channels.<channel>.accounts` entries yet), SolomonPrime moves account-scoped single-account top-level values into `channels.<channel>.accounts.default`, then writes the new account. This preserves the original account behavior while moving to the multi-account shape.

Routing behavior stays consistent:

- Existing channel-only bindings (no `accountId`) continue to match the default account.
- `channels add` does not auto-create or rewrite bindings in non-interactive mode.
- Interactive setup can optionally add account-scoped bindings.

If your config was already in a mixed state (named accounts present, missing `default`, and top-level single-account values still set), run `solomonprime doctor --fix` to move account-scoped values into `accounts.default`.

## Login / logout (interactive)

```bash
solomonprime channels login --channel whatsapp
solomonprime channels logout --channel whatsapp
```

## Troubleshooting

- Run `solomonprime status --deep` for a broad probe.
- Use `solomonprime doctor` for guided fixes.
- `solomonprime channels list` prints `Claude: HTTP 403 ... user:profile` → usage snapshot needs the `user:profile` scope. Use `--no-usage`, or provide a claude.ai session key (`CLAUDE_WEB_SESSION_KEY` / `CLAUDE_WEB_COOKIE`), or re-auth via Claude Code CLI.

## Capabilities probe

Fetch provider capability hints (intents/scopes where available) plus static feature support:

```bash
solomonprime channels capabilities
solomonprime channels capabilities --channel discord --target channel:123
```

Notes:

- `--channel` is optional; omit it to list every channel (including extensions).
- `--target` accepts `channel:<id>` or a raw numeric channel id and only applies to Discord.
- Probes are provider-specific: Discord intents + optional channel permissions; Slack bot + user scopes; Telegram bot flags + webhook; Signal daemon version; MS Teams app token + Graph roles/scopes (annotated where known). Channels without probes report `Probe: unavailable`.

## Resolve names to IDs

Resolve channel/user names to IDs using the provider directory:

```bash
solomonprime channels resolve --channel slack "#general" "@jane"
solomonprime channels resolve --channel discord "My Server/#support" "@someone"
solomonprime channels resolve --channel matrix "Project Room"
```

Notes:

- Use `--kind user|group|auto` to force the target type.
- Resolution prefers active matches when multiple entries share the same name.

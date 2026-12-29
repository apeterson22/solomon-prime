---
summary: "CLI reference for `solomonprime browser` (profiles, tabs, actions, extension relay)"
read_when:
  - You use `solomonprime browser` and want examples for common tasks
  - You want to control a browser running on another machine via a node host
  - You want to use the Chrome extension relay (attach/detach via toolbar button)
title: "browser"
---

# `solomonprime browser`

Manage SolomonPrime’s browser control server and run browser actions (tabs, snapshots, screenshots, navigation, clicks, typing).

Related:

- Browser tool + API: [Browser tool](/tools/browser)
- Chrome extension relay: [Chrome extension](/tools/chrome-extension)

## Common flags

- `--url <gatewayWsUrl>`: Gateway WebSocket URL (defaults to config).
- `--token <token>`: Gateway token (if required).
- `--timeout <ms>`: request timeout (ms).
- `--browser-profile <name>`: choose a browser profile (default from config).
- `--json`: machine-readable output (where supported).

## Quick start (local)

```bash
solomonprime browser --browser-profile chrome tabs
solomonprime browser --browser-profile solomonprime start
solomonprime browser --browser-profile solomonprime open https://example.com
solomonprime browser --browser-profile solomonprime snapshot
```

## Profiles

Profiles are named browser routing configs. In practice:

- `solomonprime`: launches/attaches to a dedicated SolomonPrime-managed Chrome instance (isolated user data dir).
- `chrome`: controls your existing Chrome tab(s) via the Chrome extension relay.

```bash
solomonprime browser profiles
solomonprime browser create-profile --name work --color "#FF5A36"
solomonprime browser delete-profile --name work
```

Use a specific profile:

```bash
solomonprime browser --browser-profile work tabs
```

## Tabs

```bash
solomonprime browser tabs
solomonprime browser open https://docs.solomonprime.local
solomonprime browser focus <targetId>
solomonprime browser close <targetId>
```

## Snapshot / screenshot / actions

Snapshot:

```bash
solomonprime browser snapshot
```

Screenshot:

```bash
solomonprime browser screenshot
```

Navigate/click/type (ref-based UI automation):

```bash
solomonprime browser navigate https://example.com
solomonprime browser click <ref>
solomonprime browser type <ref> "hello"
```

## Chrome extension relay (attach via toolbar button)

This mode lets the agent control an existing Chrome tab that you attach manually (it does not auto-attach).

Install the unpacked extension to a stable path:

```bash
solomonprime browser extension install
solomonprime browser extension path
```

Then Chrome → `chrome://extensions` → enable “Developer mode” → “Load unpacked” → select the printed folder.

Full guide: [Chrome extension](/tools/chrome-extension)

## Remote browser control (node host proxy)

If the Gateway runs on a different machine than the browser, run a **node host** on the machine that has Chrome/Brave/Edge/Chromium. The Gateway will proxy browser actions to that node (no separate browser control server required).

Use `gateway.nodes.browser.mode` to control auto-routing and `gateway.nodes.browser.node` to pin a specific node if multiple are connected.

Security + remote setup: [Browser tool](/tools/browser), [Remote access](/gateway/remote), [Tailscale](/gateway/tailscale), [Security](/gateway/security)

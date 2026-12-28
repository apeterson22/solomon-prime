# SolomonPrime

SolomonPrime is a local-first personal AI operating environment, multi-channel gateway, and trusted device network designed for security, observability, model governance, and cross-provider session portability.

## Architecture & Key Capabilities

| Capability                        | Description                                                                              | Location                                                                    |
| --------------------------------- | ---------------------------------------------------------------------------------------- | --------------------------------------------------------------------------- |
| **Multi-Channel Gateway & CLI**   | WebSocket control plane, routing, device/node pairing, TLS, and Tailscale integration    | `src/gateway/`, `src/cli/`, `solomonprime.mjs`                              |
| **SNN-LNN Memory Optimization**   | Hybrid Spiking Neural Network + Liquid Neural Network memory compression & summarization | `extensions/memory-snn-lnn/`                                                |
| **Cross-Provider Session Memory** | Canonical session key resolution preserving context across provider switches             | `src/config/sessions/cross-provider-memory.ts`                              |
| **Device Pairing Plugin**         | QR / setup-code onboarding and `/pair` operator approval workflow                        | `extensions/device-pair/`                                                   |
| **Model Quota Tracker**           | Free/local model registry, health tracking, and read-only quota visibility               | `tools/model-quota/`                                                        |
| **Native Companion Clients**      | macOS, iOS, Android, and shared Swift kit clients                                        | `apps/macos/`, `apps/ios/`, `apps/android/`, `apps/shared/SolomonPrimeKit/` |
| **Observability & Telemetry**     | OpenTelemetry diagnostics with secret redaction                                          | `extensions/diagnostics-otel/`                                              |
| **AegisQR Artifact Plan**         | Encrypted, signed capsule design (XChaCha20-Poly1305 + Ed25519) for artifact transfer    | `docs/integration/aegisqr-integration-plan.md`                              |

## Quick Start

```bash
# 1. Clone and install dependencies (Node 22+ and pnpm 10+)
git clone git@github.com:apeterson22/solomon-prime.git
cd solomon-prime
pnpm install

# 2. Build the gateway and CLI
pnpm build

# 3. Create local-only configuration (never committed to Git)
mkdir -p ~/.local/state/solomonprime
cp .env.example .env.local
cp config.example.yaml ~/.local/state/solomonprime/config.local.yaml
# Edit .env.local (generate a token via: openssl rand -hex 32)

# 4. Start the gateway (loopback-only by default)
pnpm solomonprime gateway
```

## Configuration & Secret Hygiene

- **Templates:** Use [`.env.example`](.env.example) and [`config.example.yaml`](config.example.yaml) as starting points.
- **Local-only runtime state:** Store real secrets, TLS keys, device pairing stores, and active SQLite databases strictly outside Git in `~/.local/state/solomonprime/` (via `SOLOMONPRIME_STATE_DIR`) or `.env.local`.
- **Automated push guard:** `.gitignore` excludes `.env*` (except `.env.example`), `config.local.*`, `.private/`, `*.key`, `*.pem`, `*.keystore`, and `*.db*`. Run `pnpm check:sanitization` (also enforced in CI and available as a Git pre-commit hook via `bash scripts/install-sanitization-hook.sh`) before pushing.

---

## Adding a Trusted PC, Laptop, or Phone

SolomonPrime uses **Gateway-owned device and node pairing** with Ed25519 device identities, explicit network transport controls, and mandatory **Admin Approval** before any new device is trusted. Pending pairing requests automatically expire after **5 minutes**.

### Step 1: Choose Network Transport (Tailscale or Private LAN)

Pick one of the implemented gateway transport modes:

1. **Tailscale Serve (Recommended for PCs, laptops, and phones):**
   Keep the gateway bound strictly to loopback (`127.0.0.1`) while Tailscale terminates HTTPS on your tailnet (`wss://<your-host>.<your-tailnet>.ts.net`):

   ```bash
   # Requires tailscale CLI logged into your tailnet with HTTPS enabled
   solomonprime gateway --tailscale serve
   ```

   Or set `gateway.bind: "loopback"` and `gateway.tailscale.mode: "serve"` in your local config. With `gateway.auth.allowTailscale: true`, Control UI/WebSocket auth validates Tailscale identity headers via local `tailscale whois` (HTTP API routes still require token/password auth). Set `gateway.auth.allowTailscale: false` if untrusted local code runs on the gateway host.

2. **Direct Tailnet Bind (no Serve/Funnel):**
   Set `gateway.bind: "tailnet"` and `gateway.auth.mode: "token"`. Clients connect to `ws://<tailscale-ip>:18789` (or `wss://` when gateway TLS is enabled).

3. **Private LAN with Gateway TLS (cert + SHA-256 fingerprint pinning):**
   Set `gateway.bind: "lan"` and `gateway.tls.enabled: true`. On startup (`src/infra/tls/gateway.ts`), SolomonPrime loads or auto-generates a local self-signed RSA-2048 certificate and `0600` private key under `$SOLOMONPRIME_STATE_DIR/gateway/tls/` (`gateway-cert.pem`, `gateway-key.pem`) and computes its SHA-256 fingerprint for client pinning.

> **Security note:** Avoid `tailscale funnel` for device/node onboarding; Funnel exposes a public internet endpoint and refuses to start unless `gateway.auth.mode: "password"` is configured.

### Step 2: Configure Auth Token & Enroll the Device

Ensure `SOLOMONPRIME_GATEWAY_TOKEN` (generated with `openssl rand -hex 32`) is set in your gateway's local `.env.local` or `$SOLOMONPRIME_STATE_DIR/.env`. Every connecting client automatically generates a local Ed25519 device identity keypair (`src/infra/device-identity.ts`, `DeviceIdentityStore.kt`, `DeviceIdentity.swift`) and submits a signed pairing request on first connect.

#### Option A: Adding a Trusted PC or Laptop (Linux / macOS / Windows)

Use the built-in headless node host CLI (`src/cli/node-cli/register.ts`):

```bash
# Test in the foreground first (use --tls and --tls-fingerprint <sha256> when TLS is enabled)
solomonprime node run \
  --host <gateway-tailscale-or-lan-host> \
  --port 18789 \
  --tls \
  --tls-fingerprint <gateway-cert-sha256> \
  --display-name "Workstation Laptop"

# Once verified, install as a persistent background service (systemd / launchd / schtasks)
solomonprime node install \
  --host <gateway-tailscale-or-lan-host> \
  --port 18789 \
  --tls \
  --tls-fingerprint <gateway-cert-sha256> \
  --display-name "Workstation Laptop"

# Check daemon status
solomonprime node status
```

#### Option B: Adding a Trusted Phone or Tablet (iOS / Android)

Use the bundled `device-pair` plugin (`extensions/device-pair/`):

1. Enable `plugins.entries.device-pair.enabled: true` (and optionally set `plugins.entries.device-pair.config.publicUrl` to your `wss://` gateway URL if not auto-detected from Tailscale Serve or LAN bind).
2. From an authorized operator channel, run `/pair` to generate a QR code and base64url setup code containing `{ url, token | password }`.
3. On your phone (iOS `apps/ios` or Android `apps/android`), open **Settings → Gateway**, scan the QR code or paste the setup code, verify the gateway TLS fingerprint if using self-signed LAN TLS, and tap **Connect**.

### Step 3: Admin Approval (Required)

Connecting does **not** grant access until an administrator explicitly approves the pending request (requires `operator.pairing` or `operator.admin` scope):

```bash
# 1. Inspect pending WS device pairing requests (PCs, laptops, phones)
solomonprime devices list

# 2. Approve a specific request (or --latest) — issues a scoped device token
solomonprime devices approve <requestId>
# Reject an unrecognized request immediately:
solomonprime devices reject <requestId>
```

If using the `device-pair` chat plugin, you can also run `/pair pending` followed by `/pair approve <requestId>` from an authorized operator channel.

For clients using the explicit `node.pair.*` gateway protocol flow, approve and verify via:

```bash
solomonprime nodes pending
solomonprime nodes approve <requestId>
solomonprime nodes status
```

### Step 4: Ongoing Device Token Hygiene

Paired device records and issued tokens are stored strictly in local private state (`$SOLOMONPRIME_STATE_DIR/devices/paired.json` and `$SOLOMONPRIME_STATE_DIR/nodes/paired.json`, never in Git). Rotate or revoke credentials at any time:

```bash
# Rotate a device token for a specific role
solomonprime devices rotate --device <deviceId> --role node

# Revoke a role token or remove a lost/decommissioned device
solomonprime devices revoke --device <deviceId> --role node
solomonprime devices remove <deviceId>
```

For full references, see [`docs/gateway/pairing.md`](docs/gateway/pairing.md), [`docs/cli/devices.md`](docs/cli/devices.md), and [`docs/gateway/tailscale.md`](docs/gateway/tailscale.md).

---

## Model Management & SNN-LNN Memory

```bash
# List configured models via CLI
pnpm solomonprime models list

# Inspect local/free model quota status (reads tools/model-quota/model-registry.yaml)
python3 tools/model-quota/model_quota.py status

# Switch to best available free or local model
python3 tools/model-quota/switch_model.py free
python3 tools/model-quota/switch_model.py local

# Start the SNN-LNN memory optimization model server
python3 extensions/memory-snn-lnn/model/server.py
```

## Development & Verification

```bash
pnpm check                  # Format check, TypeScript typecheck (tsgo), lint, boundary checks
pnpm check:sanitization     # Verify zero hardcoded private IPs, hostnames, paths, or real secrets
pnpm check:docs             # Docs formatting, markdown lint, and link audit
pnpm test                   # Run Vitest suite
```

## License

MIT — see [`LICENSE`](LICENSE) for details.

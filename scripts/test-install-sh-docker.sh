#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SMOKE_IMAGE="${SOLOMONPRIME_INSTALL_SMOKE_IMAGE:-${CLAWDBOT_INSTALL_SMOKE_IMAGE:-solomonprime-install-smoke:local}}"
NONROOT_IMAGE="${SOLOMONPRIME_INSTALL_NONROOT_IMAGE:-${CLAWDBOT_INSTALL_NONROOT_IMAGE:-solomonprime-install-nonroot:local}}"
INSTALL_URL="${SOLOMONPRIME_INSTALL_URL:-${CLAWDBOT_INSTALL_URL:-https://solomonprime.bot/install.sh}}"
CLI_INSTALL_URL="${SOLOMONPRIME_INSTALL_CLI_URL:-${CLAWDBOT_INSTALL_CLI_URL:-https://solomonprime.bot/install-cli.sh}}"
SKIP_NONROOT="${SOLOMONPRIME_INSTALL_SMOKE_SKIP_NONROOT:-${CLAWDBOT_INSTALL_SMOKE_SKIP_NONROOT:-0}}"
LATEST_DIR="$(mktemp -d)"
LATEST_FILE="${LATEST_DIR}/latest"

echo "==> Build smoke image (upgrade, root): $SMOKE_IMAGE"
docker build \
  -t "$SMOKE_IMAGE" \
  -f "$ROOT_DIR/scripts/docker/install-sh-smoke/Dockerfile" \
  "$ROOT_DIR/scripts/docker/install-sh-smoke"

echo "==> Run installer smoke test (root): $INSTALL_URL"
docker run --rm -t \
  -v "${LATEST_DIR}:/out" \
  -e SOLOMONPRIME_INSTALL_URL="$INSTALL_URL" \
  -e SOLOMONPRIME_INSTALL_METHOD=npm \
  -e SOLOMONPRIME_INSTALL_LATEST_OUT="/out/latest" \
  -e SOLOMONPRIME_INSTALL_SMOKE_PREVIOUS="${SOLOMONPRIME_INSTALL_SMOKE_PREVIOUS:-${CLAWDBOT_INSTALL_SMOKE_PREVIOUS:-}}" \
  -e SOLOMONPRIME_INSTALL_SMOKE_SKIP_PREVIOUS="${SOLOMONPRIME_INSTALL_SMOKE_SKIP_PREVIOUS:-${CLAWDBOT_INSTALL_SMOKE_SKIP_PREVIOUS:-0}}" \
  -e SOLOMONPRIME_NO_ONBOARD=1 \
  -e DEBIAN_FRONTEND=noninteractive \
  "$SMOKE_IMAGE"

LATEST_VERSION=""
if [[ -f "$LATEST_FILE" ]]; then
  LATEST_VERSION="$(cat "$LATEST_FILE")"
fi

if [[ "$SKIP_NONROOT" == "1" ]]; then
  echo "==> Skip non-root installer smoke (SOLOMONPRIME_INSTALL_SMOKE_SKIP_NONROOT=1)"
else
  echo "==> Build non-root image: $NONROOT_IMAGE"
  docker build \
    -t "$NONROOT_IMAGE" \
    -f "$ROOT_DIR/scripts/docker/install-sh-nonroot/Dockerfile" \
    "$ROOT_DIR/scripts/docker/install-sh-nonroot"

  echo "==> Run installer non-root test: $INSTALL_URL"
  docker run --rm -t \
    -e SOLOMONPRIME_INSTALL_URL="$INSTALL_URL" \
    -e SOLOMONPRIME_INSTALL_METHOD=npm \
    -e SOLOMONPRIME_INSTALL_EXPECT_VERSION="$LATEST_VERSION" \
    -e SOLOMONPRIME_NO_ONBOARD=1 \
    -e DEBIAN_FRONTEND=noninteractive \
    "$NONROOT_IMAGE"
fi

if [[ "${SOLOMONPRIME_INSTALL_SMOKE_SKIP_CLI:-${CLAWDBOT_INSTALL_SMOKE_SKIP_CLI:-0}}" == "1" ]]; then
  echo "==> Skip CLI installer smoke (SOLOMONPRIME_INSTALL_SMOKE_SKIP_CLI=1)"
  exit 0
fi

if [[ "$SKIP_NONROOT" == "1" ]]; then
  echo "==> Skip CLI installer smoke (non-root image skipped)"
  exit 0
fi

echo "==> Run CLI installer non-root test (same image)"
docker run --rm -t \
  --entrypoint /bin/bash \
  -e SOLOMONPRIME_INSTALL_URL="$INSTALL_URL" \
  -e SOLOMONPRIME_INSTALL_CLI_URL="$CLI_INSTALL_URL" \
  -e SOLOMONPRIME_NO_ONBOARD=1 \
  -e DEBIAN_FRONTEND=noninteractive \
  "$NONROOT_IMAGE" -lc "curl -fsSL \"$CLI_INSTALL_URL\" | bash -s -- --set-npm-prefix --no-onboard"

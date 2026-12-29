#!/usr/bin/env bash
set -euo pipefail

cd /repo

export SOLOMONPRIME_STATE_DIR="/tmp/solomonprime-test"
export SOLOMONPRIME_CONFIG_PATH="${SOLOMONPRIME_STATE_DIR}/solomonprime.json"

echo "==> Build"
pnpm build

echo "==> Seed state"
mkdir -p "${SOLOMONPRIME_STATE_DIR}/credentials"
mkdir -p "${SOLOMONPRIME_STATE_DIR}/agents/main/sessions"
echo '{}' >"${SOLOMONPRIME_CONFIG_PATH}"
echo 'creds' >"${SOLOMONPRIME_STATE_DIR}/credentials/marker.txt"
echo 'session' >"${SOLOMONPRIME_STATE_DIR}/agents/main/sessions/sessions.json"

echo "==> Reset (config+creds+sessions)"
pnpm solomonprime reset --scope config+creds+sessions --yes --non-interactive

test ! -f "${SOLOMONPRIME_CONFIG_PATH}"
test ! -d "${SOLOMONPRIME_STATE_DIR}/credentials"
test ! -d "${SOLOMONPRIME_STATE_DIR}/agents/main/sessions"

echo "==> Recreate minimal config"
mkdir -p "${SOLOMONPRIME_STATE_DIR}/credentials"
echo '{}' >"${SOLOMONPRIME_CONFIG_PATH}"

echo "==> Uninstall (state only)"
pnpm solomonprime uninstall --state --yes --non-interactive

test ! -d "${SOLOMONPRIME_STATE_DIR}"

echo "OK"

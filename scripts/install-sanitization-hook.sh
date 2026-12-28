#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(git rev-parse --show-toplevel)"
HOOK_DIR="$(git rev-parse --git-path hooks)"
HOOK_FILE="${HOOK_DIR}/pre-commit"

mkdir -p "${HOOK_DIR}"

if [[ -f "${HOOK_FILE}" ]] && grep -q "check-public-sanitization.py" "${HOOK_FILE}"; then
  echo "Sanitization pre-commit hook already installed at ${HOOK_FILE}"
  exit 0
fi

if [[ -f "${HOOK_FILE}" ]]; then
  cat >> "${HOOK_FILE}" <<'EOF'

# SolomonPrime public-repo sanitization & secret-scan gate
python3 "$(git rev-parse --show-toplevel)/scripts/check-public-sanitization.py" --staged
EOF
else
  cat > "${HOOK_FILE}" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail

# SolomonPrime public-repo sanitization & secret-scan gate
python3 "$(git rev-parse --show-toplevel)/scripts/check-public-sanitization.py" --staged
EOF
fi

chmod +x "${HOOK_FILE}"
echo "Installed SolomonPrime sanitization pre-commit hook at ${HOOK_FILE}"

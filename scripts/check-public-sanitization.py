#!/usr/bin/env python3
"""Public-repository sanitization and secret-scan gate for SolomonPrime.

Usage:
  python3 scripts/check-public-sanitization.py           # Scan all git-tracked files
  python3 scripts/check-public-sanitization.py --staged  # Scan staged files (pre-commit)

Fails closed (exit code 1) if any tracked or staged file contains:
  - Forbidden secret/state filenames (.env, .env.local, *.key, *.pem, *.keystore, .private/*, *.db)
  - Private homelab hostnames or internal domains
  - Personal filesystem paths or leaked personal config directory paths
  - Hardcoded private homelab LAN / Tailscale IPs
  - Real API keys, OAuth tokens, cloud credentials, or private PEM keys
  - Legacy OpenClaw branding regressions
"""

from __future__ import annotations

import argparse
import re
import subprocess
import sys
from pathlib import Path

SELF_REL_PATH = "scripts/check-public-sanitization.py"

FORBIDDEN_PATH_PATTERNS = [
    re.compile(r"(^|/)\.env$"),
    re.compile(r"(^|/)\.env\.local$"),
    re.compile(r"(^|/)\.env\.[^/]+\.local$"),
    re.compile(r"(^|/)config\.local\.(ya?ml|json)$"),
    re.compile(r"(^|/)\.private/"),
    re.compile(r"(^|/)local-state/"),
    re.compile(r"\.(key|pem|p12|pfx|jks|keystore|db|db-wal|db-shm|sqlite|sqlite3)$", re.I),
]

# Allowed fixture paths for PEM certs/keys used exclusively in unit tests
ALLOWED_TEST_PATH_RE = re.compile(r"(^|/)(tests?|__tests__|fixtures|test-fixtures)/|\.test\.|\.spec\.|Tests?\.swift$|Test\.kt$", re.I)

CONTENT_RULES: list[tuple[str, re.Pattern[str], bool]] = [
    # (rule_name, regex, allow_in_tests)
    (
        "homelab_hostname_or_domain",
        re.compile(r"\b(jarvis2|pwrgmr|homecore01|peterson\.home\.arpa|ad\.peterson|peterson\s+farmsteads)\b", re.I),
        False,
    ),
    (
        "personal_filesystem_path",
        re.compile(r"(/home/aaron|/home/jarvis|/Users/aaron|C:\\Users\\aaron|\.apeterson22/solomon-prime)", re.I),
        False,
    ),
    (
        "hardcoded_homelab_ip",
        re.compile(r"\b(10\.0\.0\.(241|154|155)|100\.106\.(13\.100|161\.80))\b"),
        False,
    ),
    (
        "legacy_openclaw_branding",
        re.compile(r"openclaw", re.I),
        False,
    ),
    (
        "live_secret_or_private_key",
        re.compile(
            r"(sk-or-v1-[A-Za-z0-9]{20,}"
            r"|sk-ant-[A-Za-z0-9\-_]{20,}"
            r"|ghp_[A-Za-z0-9]{20,}"
            r"|gho_[A-Za-z0-9]{20,}"
            r"|github_pat_[A-Za-z0-9_]{20,}"
            r"|AKIA[0-9A-Z]{16}"
            r"|AIza[0-9A-Za-z\-_]{35}"
            r"|xox[baprs]-[0-9A-Za-z\-]{20,}"
            r"|-----BEGIN (?:RSA |EC |OPENSSH |DSA )?PRIVATE KEY-----)"
        ),
        True,
    ),
]


def _git_files(repo: Path, staged: bool) -> list[str]:
    if staged:
        cmd = ["git", "-C", str(repo), "diff", "--cached", "--name-only", "--diff-filter=ACMR", "-z"]
    else:
        cmd = ["git", "-C", str(repo), "ls-files", "-z"]
    out = subprocess.check_output(cmd).decode("utf-8", errors="ignore")
    return [item for item in out.split("\0") if item]


def scan_repo(repo: Path, *, staged: bool = False) -> list[str]:
    violations: list[str] = []
    files = _git_files(repo, staged=staged)

    for rel in files:
        if rel == SELF_REL_PATH:
            continue
        is_test = bool(ALLOWED_TEST_PATH_RE.search(rel))

        # 1. Forbidden file path check
        if not is_test:
            for pat in FORBIDDEN_PATH_PATTERNS:
                if pat.search(rel):
                    violations.append(f"[forbidden_path] {rel}")
                    break

        p = repo / rel
        if not p.is_file() or p.stat().st_size > 2_000_000:
            continue
        raw = p.read_bytes()
        if b"\x00" in raw[:4096]:
            continue
        text = raw.decode("utf-8", errors="ignore")

        # 2. Content checks
        for lineno, line in enumerate(text.splitlines(), 1):
            for rule_name, pat, allow_in_tests in CONTENT_RULES:
                if allow_in_tests and is_test:
                    continue
                if pat.search(line):
                    snippet = line.strip()[:120]
                    violations.append(f"[{rule_name}] {rel}:{lineno}: {snippet}")

    return violations


def main() -> int:
    parser = argparse.ArgumentParser(description="SolomonPrime public-repo sanitization and secret-scan gate")
    parser.add_argument("--staged", action="store_true", help="Scan only git-staged files (pre-commit mode)")
    args = parser.parse_args()

    repo = Path(__file__).resolve().parent.parent
    violations = scan_repo(repo, staged=args.staged)
    if violations:
        print(f"SANITIZATION GATE FAILED ({len(violations)} violation(s)):", file=sys.stderr)
        for v in violations[:50]:
            print(f"  - {v}", file=sys.stderr)
        if len(violations) > 50:
            print(f"  ... (+{len(violations) - 50} more)", file=sys.stderr)
        return 1

    mode = "staged" if args.staged else "tracked"
    print(f"SANITIZATION_GATE_PASS ({mode} files clean)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

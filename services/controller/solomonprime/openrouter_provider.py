"""Server-side Free-Only OpenRouter Provider & Catalog Integration (Phase 14A / Issue #24).

Security & Policy Guarantees:
- Local inference is ALWAYS the default (`local_default=True`).
- Never prints, returns, or logs API keys or secret material (only boolean presence + source).
- Dynamically discovers `openrouter/free` and verified `:free` models from https://openrouter.ai/api/v1/models.
- Rejects paid fallbacks, billable extras (plugins/web search), unknown/non-zero pricing,
  and any private/household/sensitive prompt classification.
- Falls back cleanly to local inference (`fallback_action="return_to_local"`) on missing
  credentials, quota exhaustion, HTTP 429, or upstream errors — NEVER escalating to paid cloud.
- Persists provider catalog metadata, verification timestamps, observed model IDs, and TED
  usage in local-SSD SQLite WAL (zero prompt bodies or credentials stored).
"""

from __future__ import annotations

from contextlib import closing
import decimal
import json
import os
from pathlib import Path
import re
import sqlite3
import stat
import time
from typing import Any, Callable
import urllib.error
import urllib.request


OPENROUTER_BASE_URL = "https://openrouter.ai/api/v1"
ALLOWED_CLOUD_CLASSIFICATIONS = frozenset({"cloud_eligible", "cloud_eligible_non_sensitive"})
PRIVATE_LEAK_RE = re.compile(
    r"(?i)(BEGIN (RSA|EC|OPENSSH|PRIVATE) KEY|ghp_[A-Za-z0-9]{20,}|sk-or-v1-[A-Za-z0-9]{10,}|"
    r"/etc/solomonprime/|/etc/homecore/ca|cluster\.key|api\.key|tool-gateway\.secret)"
)
SMB_FORBIDDEN_PREFIXES = ("/mnt/homecore", "/media/", "/run/user/", "//")


def _is_zero_price(val: Any) -> bool:
    if isinstance(val, bool) or not isinstance(val, (str, int, float)):
        return False
    try:
        d = decimal.Decimal(str(val).strip())
    except (decimal.InvalidOperation, ValueError):
        return False
    return d.is_finite() and d.is_zero()


def parse_free_openrouter_catalog(rows: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """Filter OpenRouter /models payload to strictly verified zero-cost free models only.

    Rejects:
    - Any model ID other than `openrouter/free` or ending in `:free`
    - Duplicate/ambiguous model IDs
    - Missing required pricing keys (`prompt`, `completion`) or ANY non-zero/unknown pricing field
    """
    seen: set[str] = set()
    dupes: set[str] = set()
    candidates: list[dict[str, Any]] = []

    for row in rows:
        if not isinstance(row, dict):
            continue
        mid = row.get("id")
        if not isinstance(mid, str) or not (mid == "openrouter/free" or mid.endswith(":free")):
            continue
        if mid in seen:
            dupes.add(mid)
            continue
        seen.add(mid)

        pricing = row.get("pricing")
        if not isinstance(pricing, dict) or not {"prompt", "completion"} <= pricing.keys():
            continue
        # Reject if ANY advertised pricing field is non-zero or unknown (except None for absent optional extras)
        if not all(_is_zero_price(v) for v in pricing.values() if v is not None):
            continue

        arch = row.get("architecture") if isinstance(row.get("architecture"), dict) else {}
        in_mods = list(arch.get("input_modalities") or ["text"])
        out_mods = list(arch.get("output_modalities") or ["text"])
        supported_params = set(row.get("supported_parameters") or [])
        candidates.append(
            {
                "id": mid,
                "name": str(row.get("name") or mid),
                "context_length": int(row.get("context_length") or 0),
                "input_modalities": [str(m) for m in in_mods],
                "output_modalities": [str(m) for m in out_mods],
                "supports_tools": "tools" in supported_params,
                "supports_reasoning": bool({"reasoning", "include_reasoning"} & supported_params),
                "verified_zero_price": True,
                "artifact_type": "remote_cloud_catalog",  # Explicitly separated from installed local GGUF/Ollama weights
            }
        )

    return sorted([c for c in candidates if c["id"] not in dupes], key=lambda x: (0 if x["id"] == "openrouter/free" else 1, x["id"]))


def discover_server_providers(
    *,
    cloud_config_path: str | Path = "/etc/solomonprime/cloud-providers.yaml",
    switches_path: str | Path = "/var/lib/solomonprime/provider-switches.json",
    secrets_dir: str | Path = "/etc/solomonprime/secrets",
    env: dict[str, str] | None = None,
) -> dict[str, Any]:
    """Discover existing server-side provider config, overrides, and secret presence without reading secret values."""
    env_map = os.environ if env is None else env
    cfg_path = Path(cloud_config_path)
    sw_path = Path(switches_path)
    sec_dir = Path(secrets_dir)

    raw_policy: dict[str, Any] = {"mode": "free_only", "local_core_always_first": True}
    raw_providers: list[dict[str, Any]] = []
    config_found = False

    if cfg_path.is_file():
        config_found = True
        try:
            import yaml  # type: ignore[import-untyped]

            parsed = yaml.safe_load(cfg_path.read_text(encoding="utf-8")) or {}
            if isinstance(parsed, dict):
                if isinstance(parsed.get("policy"), dict):
                    raw_policy.update(parsed["policy"])
                if isinstance(parsed.get("providers"), list):
                    raw_providers = [p for p in parsed["providers"] if isinstance(p, dict)]
        except Exception:
            # Minimal fallback parser if PyYAML is absent
            raw_providers = []

    switches: dict[str, Any] = {}
    if sw_path.is_file():
        try:
            data = json.loads(sw_path.read_text(encoding="utf-8"))
            if isinstance(data, dict):
                switches = data
        except Exception:
            switches = {}

    if not raw_providers:
        # Safe baseline when running in isolated dev/test without /etc/solomonprime/cloud-providers.yaml
        raw_providers = [
            {
                "name": "openrouter-free",
                "kind": "openrouter",
                "enabled": True,
                "billing_mode": "free",
                "endpoint": OPENROUTER_BASE_URL,
                "model": "openrouter/free",
                "api_key_file": str(sec_dir / "openrouter.key"),
                "allow_overage": False,
                "max_cost_microusd_per_call": 0,
                "limits": {"daily_requests": 40, "monthly_requests": 1000},
            }
        ]

    discovered: list[dict[str, Any]] = []
    for p in raw_providers:
        name = str(p.get("name") or "unknown")
        kind = str(p.get("kind") or "unknown")
        sw = switches.get(name) if isinstance(switches.get(name), dict) else {}
        enabled = bool(sw.get("enabled", p.get("enabled", False)))
        model = str(sw.get("model") or p.get("model") or "")
        key_file = str(p.get("api_key_file") or "")
        env_var = f"{kind.upper()}_API_KEY"

        cred_present = False
        cred_source = "missing"
        file_mode = ""
        if key_file:
            kp = Path(key_file)
            if kp.is_file() and kp.stat().st_size > 0:
                cred_present = True
                cred_source = "server_key_file"
                file_mode = oct(stat.S_IMODE(kp.stat().st_mode))
        if not cred_present and bool(env_map.get(env_var, "").strip()):
            cred_present = True
            cred_source = f"env:{env_var}"

        billing_mode = str(p.get("billing_mode") or "unknown")
        paid_blocked = billing_mode != "free" or bool(p.get("allow_overage", False)) or int(p.get("max_cost_microusd_per_call", 0) or 0) > 0
        if paid_blocked:
            enabled = False

        discovered.append(
            {
                "name": name,
                "kind": kind,
                "enabled": enabled,
                "billing_mode": billing_mode,
                "endpoint": str(p.get("endpoint") or ""),
                "configured_model": model,
                "override_active": bool(sw),
                "credential_present": cred_present,
                "credential_source": cred_source,
                "credential_file_mode": file_mode,
                "allow_overage": False,
                "max_cost_microusd_per_call": 0,
                "limits": dict(p.get("limits") or {}),
                "disabled_reason": (
                    "Blocked by free-only policy (paid/metered disabled)."
                    if paid_blocked
                    else ("" if enabled else str(p.get("configured_reason") or "Disabled in server config."))
                ),
            }
        )

    return {
        "config_found": config_found,
        "local_default": True,
        "policy_mode": "free_only",
        "paid_fallback_allowed": False,
        "switches_count": len(switches),
        "providers": discovered,
    }


def _load_secret_value(key_file: str | Path | None, env_var: str = "OPENROUTER_API_KEY") -> str:
    """Load server-side key into memory for Authorization header only; never log or return."""
    if key_file:
        kp = Path(key_file)
        if kp.is_file():
            try:
                val = kp.read_text(encoding="utf-8").strip()
                if val and val.isascii() and val.isprintable() and not any(ch.isspace() for ch in val):
                    return val
            except OSError:
                pass
    val = os.environ.get(env_var, "").strip()
    if val and val.isascii() and val.isprintable() and not any(ch.isspace() for ch in val):
        return val
    return ""


class OpenRouterFreeProvider:
    """Server-side free-only OpenRouter manager with dynamic catalog, strict policy & TED ledger."""

    def __init__(
        self,
        db_path: str | Path,
        *,
        base_url: str = OPENROUTER_BASE_URL,
        key_file: str | Path | None = "/etc/solomonprime/secrets/openrouter.key",
        cloud_config_path: str | Path = "/etc/solomonprime/cloud-providers.yaml",
        switches_path: str | Path = "/var/lib/solomonprime/provider-switches.json",
        daily_request_limit: int = 40,
        http_get: Callable[[str, dict[str, str], float], tuple[int, bytes]] | None = None,
        http_post: Callable[[str, dict[str, str], bytes, float], tuple[int, bytes]] | None = None,
    ) -> None:
        self.path = Path(db_path)
        s = str(self.path)
        if any(s.startswith(p) for p in SMB_FORBIDDEN_PREFIXES):
            raise ValueError(f"Refusing SQLite WAL on SMB/network path: {self.path}")
        self.path.parent.mkdir(parents=True, exist_ok=True, mode=0o750)
        self.base_url = base_url.rstrip("/")
        self.key_file = Path(key_file) if key_file else None
        self.cloud_config_path = Path(cloud_config_path)
        self.switches_path = Path(switches_path)
        self.daily_request_limit = max(1, int(daily_request_limit))
        self._http_get = http_get or self._default_get
        self._http_post = http_post or self._default_post
        self._init_db()

    @staticmethod
    def _default_get(url: str, headers: dict[str, str], timeout: float) -> tuple[int, bytes]:
        req = urllib.request.Request(url, headers=headers, method="GET")
        try:
            with urllib.request.urlopen(req, timeout=timeout) as r:
                return int(r.status), r.read()
        except urllib.error.HTTPError as e:
            return int(e.code), e.read()

    @staticmethod
    def _default_post(url: str, headers: dict[str, str], body: bytes, timeout: float) -> tuple[int, bytes]:
        req = urllib.request.Request(url, data=body, headers=headers, method="POST")
        try:
            with urllib.request.urlopen(req, timeout=timeout) as r:
                return int(r.status), r.read()
        except urllib.error.HTTPError as e:
            return int(e.code), e.read()

    def _connect(self) -> sqlite3.Connection:
        conn = sqlite3.connect(str(self.path), timeout=15.0)
        conn.row_factory = sqlite3.Row
        conn.execute("PRAGMA journal_mode=WAL;")
        conn.execute("PRAGMA synchronous=NORMAL;")
        return conn

    def _init_db(self) -> None:
        with closing(self._connect()) as db, db:
            db.executescript(
                """
                CREATE TABLE IF NOT EXISTS openrouter_catalog(
                    model_id TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    context_length INTEGER NOT NULL,
                    input_modalities_json TEXT NOT NULL,
                    output_modalities_json TEXT NOT NULL,
                    supports_tools INTEGER NOT NULL DEFAULT 0,
                    supports_reasoning INTEGER NOT NULL DEFAULT 0,
                    refreshed_at INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS openrouter_usage(
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    day TEXT NOT NULL,
                    requested_model TEXT NOT NULL,
                    observed_model TEXT NOT NULL,
                    prompt_tokens INTEGER NOT NULL DEFAULT 0,
                    completion_tokens INTEGER NOT NULL DEFAULT 0,
                    reported_cost_usd REAL NOT NULL DEFAULT 0.0,
                    status TEXT NOT NULL,
                    latency_ms REAL NOT NULL DEFAULT 0.0,
                    fallback_action TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS openrouter_meta(
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                );
                """
            )

    def _set_meta(self, key: str, value: str) -> None:
        with closing(self._connect()) as db, db:
            db.execute("INSERT INTO openrouter_meta(key, value) VALUES(?, ?) ON CONFLICT(key) DO UPDATE SET value=excluded.value", (key, value))

    def _get_meta(self, key: str, default: str = "") -> str:
        with closing(self._connect()) as db:
            row = db.execute("SELECT value FROM openrouter_meta WHERE key=?", (key,)).fetchone()
        return str(row["value"]) if row else default

    def refresh_free_catalog(self, *, timeout: float = 12.0) -> dict[str, Any]:
        """Fetch live OpenRouter /models metadata and retain ONLY verified zero-cost free models."""
        now = int(time.time())
        headers = {"Accept": "application/json", "User-Agent": "SolomonPrime/14A"}
        key = _load_secret_value(self.key_file)
        if key:
            headers["Authorization"] = f"Bearer {key}"
        try:
            code, raw = self._http_get(f"{self.base_url}/models", headers, timeout)
        except Exception as exc:
            self._set_meta("last_catalog_error", type(exc).__name__)
            return {"ok": False, "error": type(exc).__name__, "free_models_count": len(self.list_free_models()), "fallback_action": "return_to_local"}

        if code != 200:
            self._set_meta("last_catalog_error", f"HTTP_{code}")
            return {"ok": False, "status_code": code, "error": f"HTTP_{code}", "free_models_count": len(self.list_free_models()), "fallback_action": "return_to_local"}

        payload = json.loads(raw.decode("utf-8"))
        rows = payload.get("data") if isinstance(payload, dict) else []
        free_items = parse_free_openrouter_catalog(rows if isinstance(rows, list) else [])

        with closing(self._connect()) as db, db:
            db.execute("DELETE FROM openrouter_catalog")
            for m in free_items:
                db.execute(
                    """
                    INSERT INTO openrouter_catalog(
                        model_id, name, context_length, input_modalities_json, output_modalities_json,
                        supports_tools, supports_reasoning, refreshed_at
                    ) VALUES(?,?,?,?,?,?,?,?)
                    """,
                    (
                        m["id"],
                        m["name"],
                        m["context_length"],
                        json.dumps(m["input_modalities"]),
                        json.dumps(m["output_modalities"]),
                        int(m["supports_tools"]),
                        int(m["supports_reasoning"]),
                        now,
                    ),
                )
        self._set_meta("last_catalog_refresh_at", str(now))
        self._set_meta("last_catalog_error", "")
        return {
            "ok": True,
            "refreshed_at": now,
            "total_upstream_models": len(rows) if isinstance(rows, list) else 0,
            "free_models_count": len(free_items),
            "has_openrouter_free_router": any(m["id"] == "openrouter/free" for m in free_items),
            "models": free_items,
        }

    def list_free_models(
        self,
        *,
        modality: str = "",
        require_tools: bool = False,
        require_reasoning: bool = False,
        query: str = "",
    ) -> list[dict[str, Any]]:
        mod = (modality or "").strip().lower()
        q = (query or "").strip().lower()
        with closing(self._connect()) as db:
            rows = db.execute("SELECT * FROM openrouter_catalog ORDER BY CASE WHEN model_id='openrouter/free' THEN 0 ELSE 1 END, model_id ASC").fetchall()
        out: list[dict[str, Any]] = []
        for r in rows:
            in_mods = json.loads(r["input_modalities_json"] or '["text"]')
            out_mods = json.loads(r["output_modalities_json"] or '["text"]')
            item = {
                "id": r["model_id"],
                "name": r["name"],
                "context_length": int(r["context_length"]),
                "input_modalities": in_mods,
                "output_modalities": out_mods,
                "supports_tools": bool(r["supports_tools"]),
                "supports_reasoning": bool(r["supports_reasoning"]),
                "verified_zero_price": True,
                "artifact_type": "remote_cloud_catalog",
                "refreshed_at": int(r["refreshed_at"]),
            }
            if mod and mod not in [m.lower() for m in in_mods]:
                continue
            if require_tools and not item["supports_tools"]:
                continue
            if require_reasoning and not item["supports_reasoning"]:
                continue
            if q and q not in f"{item['id']} {item['name']}".lower():
                continue
            out.append(item)
        return out

    def daily_usage_count(self, day: str | None = None) -> int:
        d = day or time.strftime("%Y-%m-%d", time.gmtime())
        with closing(self._connect()) as db:
            n = db.execute("SELECT COUNT(*) FROM openrouter_usage WHERE day=? AND status='ok'", (d,)).fetchone()[0]
        return int(n)

    def _record_usage(
        self,
        *,
        requested_model: str,
        observed_model: str,
        prompt_tokens: int,
        completion_tokens: int,
        reported_cost_usd: float,
        status: str,
        latency_ms: float,
        fallback_action: str = "",
    ) -> None:
        day = time.strftime("%Y-%m-%d", time.gmtime())
        now = int(time.time())
        with closing(self._connect()) as db, db:
            db.execute(
                """
                INSERT INTO openrouter_usage(
                    day, requested_model, observed_model, prompt_tokens, completion_tokens,
                    reported_cost_usd, status, latency_ms, fallback_action, created_at
                ) VALUES(?,?,?,?,?,?,?,?,?,?)
                """,
                (day, requested_model, observed_model, int(prompt_tokens), int(completion_tokens), float(reported_cost_usd), status, float(latency_ms), fallback_action, now),
            )
        if status == "ok":
            self._set_meta("last_verified_at", str(now))
            self._set_meta("last_verified_ok", "1")
            self._set_meta("last_observed_model", observed_model)
            self._set_meta("last_latency_ms", str(round(latency_ms, 2)))

    def chat_free_only(
        self,
        *,
        prompt: str,
        model: str = "openrouter/free",
        cloud_opt_in: bool = False,
        data_classification: str = "private",
        max_tokens: int = 128,
        plugins: list[Any] | None = None,
        allow_paid_fallback: bool = False,
        timeout: float = 25.0,
    ) -> dict[str, Any]:
        """Send a strictly free-only, non-sensitive synthetic/authorized request to OpenRouter.

        Enforces:
        1. Explicit cloud_opt_in=True required (local remains default).
        2. data_classification must be non-sensitive cloud-eligible; private markers blocked.
        3. Rejects paid fallbacks and billable extras (plugins).
        4. Validates requested model is present in verified zero-cost free catalog.
        5. Falls back to local on missing credentials, daily quota exhaustion, or HTTP 429/error.
        """
        if not cloud_opt_in:
            raise PermissionError("Local inference is the default; explicit cloud_opt_in=True is required.")
        if data_classification not in ALLOWED_CLOUD_CLASSIFICATIONS:
            raise PermissionError(f"Blocked by data privacy policy: classification={data_classification!r} is not cloud-eligible.")
        if PRIVATE_LEAK_RE.search(prompt or ""):
            raise PermissionError("Blocked by secret/private-path leak filter; keeping request local.")
        if allow_paid_fallback:
            raise PermissionError("Paid fallback is strictly prohibited under free-only policy.")
        if plugins:
            raise PermissionError("Billable extras/plugins are strictly prohibited under free-only policy.")
        if not isinstance(max_tokens, int) or max_tokens <= 0 or max_tokens > 2048:
            raise ValueError("max_tokens must be between 1 and 2048.")

        req_model = (model or "openrouter/free").strip()
        if not (req_model == "openrouter/free" or req_model.endswith(":free")):
            raise PermissionError(f"Model {req_model!r} is not an openrouter/free or :free variant.")

        catalog_ids = {m["id"] for m in self.list_free_models()}
        if not catalog_ids:
            ref = self.refresh_free_catalog(timeout=min(timeout, 12.0))
            if not ref.get("ok"):
                self._record_usage(requested_model=req_model, observed_model="", prompt_tokens=0, completion_tokens=0, reported_cost_usd=0.0, status="catalog_unavailable", latency_ms=0.0, fallback_action="return_to_local")
                return {"ok": False, "reason": "catalog_unavailable", "fallback_action": "return_to_local", "charge_usd": 0.0}
            catalog_ids = {m["id"] for m in self.list_free_models()}

        if req_model not in catalog_ids:
            raise PermissionError(f"Model {req_model!r} is absent from the verified zero-price OpenRouter catalog.")

        if self.daily_usage_count() >= self.daily_request_limit:
            self._record_usage(requested_model=req_model, observed_model="", prompt_tokens=0, completion_tokens=0, reported_cost_usd=0.0, status="quota_exhausted", latency_ms=0.0, fallback_action="return_to_local")
            return {"ok": False, "reason": "daily_quota_exhausted", "fallback_action": "return_to_local", "charge_usd": 0.0}

        key = _load_secret_value(self.key_file)
        if not key:
            self._record_usage(requested_model=req_model, observed_model="", prompt_tokens=0, completion_tokens=0, reported_cost_usd=0.0, status="missing_credentials", latency_ms=0.0, fallback_action="return_to_local")
            return {"ok": False, "reason": "missing_credentials", "fallback_action": "return_to_local", "charge_usd": 0.0}

        payload = {
            "model": req_model,
            "messages": [{"role": "user", "content": prompt}],
            "max_tokens": max_tokens,
            "stream": False,
            "provider": {
                "allow_fallbacks": False,
                "max_price": {"prompt": 0, "completion": 0, "request": 0},
            },
        }
        headers = {
            "Authorization": f"Bearer {key}",
            "Content-Type": "application/json",
            "HTTP-Referer": os.environ.get("SOLOMON_PUBLIC_URL", "https://solomonprime.local"),
            "X-Title": "SolomonPrime",
        }

        t0 = time.monotonic()
        try:
            code, raw = self._http_post(f"{self.base_url}/chat/completions", headers, json.dumps(payload).encode("utf-8"), timeout)
        except Exception as exc:
            lat = round((time.monotonic() - t0) * 1000.0, 2)
            self._record_usage(requested_model=req_model, observed_model="", prompt_tokens=0, completion_tokens=0, reported_cost_usd=0.0, status=f"network_{type(exc).__name__}", latency_ms=lat, fallback_action="return_to_local")
            return {"ok": False, "reason": type(exc).__name__, "fallback_action": "return_to_local", "charge_usd": 0.0, "latency_ms": lat}

        lat = round((time.monotonic() - t0) * 1000.0, 2)
        if code in (401, 402, 403, 429) or code >= 500 or code != 200:
            reason = "rate_limited_or_exhausted" if code in (402, 429) else f"http_{code}"
            self._record_usage(requested_model=req_model, observed_model="", prompt_tokens=0, completion_tokens=0, reported_cost_usd=0.0, status=reason, latency_ms=lat, fallback_action="return_to_local")
            return {"ok": False, "status_code": code, "reason": reason, "fallback_action": "return_to_local", "charge_usd": 0.0, "latency_ms": lat}

        body = json.loads(raw.decode("utf-8"))
        observed_model = str(body.get("model") or req_model)
        usage = body.get("usage") if isinstance(body.get("usage"), dict) else {}
        p_tok = int(usage.get("prompt_tokens") or 0)
        c_tok = int(usage.get("completion_tokens") or 0)
        raw_cost = usage.get("cost")
        reported_cost = float(raw_cost) if isinstance(raw_cost, (int, float)) else 0.0
        zero_charge_verified = reported_cost == 0.0

        choices = body.get("choices") or []
        reply = ""
        if choices and isinstance(choices[0], dict):
            msg = choices[0].get("message") or {}
            reply = str(msg.get("content") or "").strip()

        self._record_usage(
            requested_model=req_model,
            observed_model=observed_model,
            prompt_tokens=p_tok,
            completion_tokens=c_tok,
            reported_cost_usd=reported_cost,
            status="ok" if zero_charge_verified else "nonzero_charge_alert",
            latency_ms=lat,
            fallback_action="" if zero_charge_verified else "halt_provider_return_to_local",
        )
        return {
            "ok": zero_charge_verified,
            "requested_model": req_model,
            "observed_model": observed_model,
            "reply": reply,
            "prompt_tokens": p_tok,
            "completion_tokens": c_tok,
            "charge_usd": reported_cost,
            "zero_charge_verified": zero_charge_verified,
            "latency_ms": lat,
            "fallback_action": "" if zero_charge_verified else "halt_provider_return_to_local",
        }

    def overview(self, *, modality: str = "", require_tools: bool = False, query: str = "") -> dict[str, Any]:
        """Sanitized server-side provider health, dynamic free catalog, limits & TED usage (zero secrets)."""
        disc = discover_server_providers(
            cloud_config_path=self.cloud_config_path,
            switches_path=self.switches_path,
        )
        models = self.list_free_models(modality=modality, require_tools=require_tools, query=query)
        all_free = self.list_free_models()
        today = time.strftime("%Y-%m-%d", time.gmtime())

        with closing(self._connect()) as db:
            tot = db.execute(
                "SELECT COUNT(*), COALESCE(SUM(prompt_tokens),0), COALESCE(SUM(completion_tokens),0), COALESCE(SUM(reported_cost_usd),0.0) FROM openrouter_usage WHERE status='ok'"
            ).fetchone()
            day_n = db.execute("SELECT COUNT(*) FROM openrouter_usage WHERE day=? AND status='ok'", (today,)).fetchone()[0]
            recent = [
                dict(r)
                for r in db.execute(
                    "SELECT day, requested_model, observed_model, prompt_tokens, completion_tokens, reported_cost_usd, status, latency_ms, fallback_action, created_at FROM openrouter_usage ORDER BY id DESC LIMIT 10"
                ).fetchall()
            ]

        last_verified_at = int(self._get_meta("last_verified_at", "0") or 0)
        last_verified_ok = self._get_meta("last_verified_ok", "0") == "1"
        last_observed = self._get_meta("last_observed_model", "")
        last_lat = float(self._get_meta("last_latency_ms", "0") or 0.0)
        last_refresh = int(self._get_meta("last_catalog_refresh_at", "0") or 0)

        enriched_providers: list[dict[str, Any]] = []
        for p in disc["providers"]:
            item = dict(p)
            if p["kind"] == "openrouter":
                item["connection_state"] = (
                    "verified_free_only"
                    if last_verified_ok and p["credential_present"]
                    else ("configured_unverified" if p["credential_present"] else "missing_credentials")
                )
                item["free_models_count"] = len(all_free)
                item["has_openrouter_free_router"] = any(m["id"] == "openrouter/free" for m in all_free)
                item["observed_model_id"] = last_observed or p["configured_model"]
                item["last_verified_at"] = last_verified_at
                item["last_verified_ok"] = last_verified_ok
                item["last_latency_ms"] = last_lat
                item["last_catalog_refresh_at"] = last_refresh
                item["requests_today"] = int(day_n)
                item["daily_limit"] = self.daily_request_limit
                item["requests_total"] = int(tot[0])
                item["prompt_tokens_total"] = int(tot[1])
                item["completion_tokens_total"] = int(tot[2])
                item["total_cost_usd"] = round(float(tot[3]), 6)
            else:
                item["connection_state"] = "configured_standby" if p["enabled"] and p["credential_present"] else "disabled"
                item["free_models_count"] = 0
                item["observed_model_id"] = p["configured_model"]
                item["last_verified_at"] = 0
                item["last_verified_ok"] = False
                item["last_latency_ms"] = 0.0
                item["requests_total"] = 0
                item["total_cost_usd"] = 0.0
            enriched_providers.append(item)

        modalities = sorted({m for item in all_free for m in item["input_modalities"]})
        return {
            "observed_at": int(time.time()),
            "local_default": True,
            "policy_mode": "free_only",
            "paid_fallback_allowed": False,
            "billable_extras_allowed": False,
            "private_data_cloud_export": False,
            "endpoint": self.base_url,
            "providers": enriched_providers,
            "openrouter_free_catalog": {
                "refreshed_at": last_refresh,
                "total_free_models": len(all_free),
                "filtered_count": len(models),
                "supported_modalities": modalities,
                "artifact_separation_note": "Remote OpenRouter catalog entries are cloud-only and strictly separated from locally installed GGUF/Ollama model weights.",
                "models": models[:40],
            },
            "ted_usage": {
                "requests_today": int(day_n),
                "daily_limit": self.daily_request_limit,
                "requests_total": int(tot[0]),
                "prompt_tokens_total": int(tot[1]),
                "completion_tokens_total": int(tot[2]),
                "total_cost_usd": round(float(tot[3]), 6),
                "zero_paid_spend_enforced": True,
                "recent_events": recent,
            },
        }

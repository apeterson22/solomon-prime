"""Read-only adapter for tools/model-quota registry and state files.

Exposes compact model-quota telemetry into RuntimeTelemetryCache and worker
telemetry WITHOUT mutating quota state, making external network calls, or
bypassing the authoritative controller/broker quota gates.
"""

from __future__ import annotations

import json
from pathlib import Path
from typing import Any

try:
    import yaml  # type: ignore[import-untyped]
except Exception:  # pragma: no cover - optional fallback
    yaml = None


class ReadOnlyModelQuotaAdapter:
    """Strictly read-only view over tools/model-quota registry and state."""

    def __init__(
        self,
        registry_path: str | Path,
        state_path: str | Path | None = None,
    ) -> None:
        self.registry_path = Path(registry_path)
        self.state_path = Path(state_path) if state_path is not None else None

    def load_registry(self) -> dict[str, Any]:
        if not self.registry_path.exists():
            return {"models": [], "routing": {}, "policy": {}}
        raw = self.registry_path.read_text(encoding="utf-8")
        if yaml is not None:
            parsed = yaml.safe_load(raw) or {}
            return parsed if isinstance(parsed, dict) else {}
        return json.loads(raw) if raw.strip().startswith("{") else {"models": [], "routing": {}, "policy": {}}

    def load_state(self) -> dict[str, Any]:
        if self.state_path is None or not self.state_path.exists():
            return {}
        try:
            parsed = json.loads(self.state_path.read_text(encoding="utf-8"))
            return parsed if isinstance(parsed, dict) else {}
        except Exception:
            return {}

    def snapshot(self) -> dict[str, Any]:
        """Return a compact, sanitized, read-only summary for RuntimeTelemetryCache."""
        registry = self.load_registry()
        state = self.load_state()
        models = registry.get("models") or []
        if not isinstance(models, list):
            models = []

        free_cloud: list[str] = []
        local_models: list[str] = []
        paid_excluded = 0
        for item in models:
            if not isinstance(item, dict):
                continue
            model_id = str(item.get("id") or "").strip()
            cost = float(item.get("cost_per_1m_tokens") or 0.0)
            tier = str(item.get("tier") or "").strip().lower()
            mtype = str(item.get("type") or "").strip().lower()
            if cost > 0.0 or tier == "paid":
                paid_excluded += 1
                continue
            if mtype == "local" or tier == "local":
                if model_id:
                    local_models.append(model_id)
            elif tier == "free" and cost == 0.0:
                if model_id:
                    free_cloud.append(model_id)

        health_checks = state.get("health_checks") or {}
        if not isinstance(health_checks, dict):
            health_checks = {}
        error_threshold = int((registry.get("policy") or {}).get("error_threshold") or 3)
        degraded_models = sorted(
            mid
            for mid, info in health_checks.items()
            if isinstance(info, dict) and int(info.get("errors") or 0) >= error_threshold
        )

        return {
            "read_only": True,
            "bypasses_broker_quota": False,
            "registry_present": self.registry_path.exists(),
            "state_present": bool(self.state_path and self.state_path.exists()),
            "current_model": state.get("current_model"),
            "free_cloud_count": len(free_cloud),
            "local_model_count": len(local_models),
            "paid_models_excluded": paid_excluded,
            "degraded_models": degraded_models[:10],
            "total_tokens_today": int(state.get("total_tokens_today") or 0),
            "total_requests_today": int(state.get("total_requests_today") or 0),
            "daily_cost_usd": round(float(state.get("daily_cost") or 0.0), 6),
        }

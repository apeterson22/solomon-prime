# SolomonPrime Controller Services (Wave 2 Consolidation)

This directory stages the authoritative Python controller modules consolidated into `apeterson22/solomon-prime` under **Wave 2 (Telemetry, Fleet, Agents, Providers & Energy)** for Project #3.

## Architectural Boundary

- **Single Coordinator Authority:** SolomonPrime's Python controller/broker is the sole authoritative scheduler, lease owner, and quota gate. The TypeScript gateway (`src/gateway/`) acts strictly as a channel, client, and UI edge adapter and must never run a second competing orchestrator or job queue.
- **Public-Repo Hygiene:** Zero private keys, API tokens, household data, LAN IPs, or personal hostnames are stored in this repository. Runtime host identities and URLs are configured via environment variables (`SOLOMON_PUBLIC_URL`, `SOLOMON_WEBUI_URL`, etc.).

## Wave 2 Modules & Issue Mapping

| Module                                                            | Issues              | Responsibility                                                                                                                                                  |
| ----------------------------------------------------------------- | ------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `runtime_telemetry_cache.py`                                      | `#12`, `#23`, `#25` | Local-SSD SQLite WAL cache + background poller + single-call `solomon_runtime_snapshot` (<3.2 KB) preventing tool-call budget exhaustion.                       |
| `context_budget.py`, `context_manager.py`, `context_telemetry.py` | `#12`, `#23`        | Single leading `messages[0]`, selective tool loading, lazy skill loading, oversized instruction ingestion, paginated tool results, and sanitized TED telemetry. |
| `agent_registry.py`                                               | `#23`               | Authoritative registry for 18 first-party SolomonPrime specialist agents.                                                                                       |
| `openrouter_provider.py`                                          | `#24`               | Strict `$0.00` free-only OpenRouter catalog verification with paid dispatch disabled by default and outbound secret redaction.                                  |
| `gpu_attribution.py`                                              | `#25`               | Accurate per-host GPU attribution preventing cross-host inference/workstation misattribution.                                                                   |
| `energy.py`                                                       | `#22`               | Conservative component-sensor kWh/Wh ledger (SQLite WAL on local SSD) with `ted_summary()` watt-hour reconciliation.                                            |
| `quota_adapter.py`                                                | `#24`               | Strictly read-only adapter ingesting `tools/model-quota/` snapshots into `RuntimeTelemetryCache` without bypassing broker quota gates.                          |
| `capability_catalog.py`                                           | `#23`               | Capability catalog defaulting all new integrations to `disabled_unverified`.                                                                                    |
| `memory_manager.py`                                               | `#12`               | 12-layer local-SSD SQLite WAL memory manager with strict owner/group ACL checks and zero auto-training on private docs.                                         |
| `openwebui_config_profile.py`                                     | `#20`               | Open WebUI `v0.14.3` compatibility profile keeping native automations and coding-agent terminals disabled.                                                      |

## Verification

```bash
PYTHONPATH=services/controller python3 -m pytest -q services/controller/tests/
```

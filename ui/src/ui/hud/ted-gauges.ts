import { html, type TemplateResult } from "lit";

export type GpuRoleClass =
  | "primary_inference"
  | "avatar_dedicated"
  | "short_burst_compute"
  | "fallback_loops";

export interface GpuDeviceGauge {
  id: string;
  label: string;
  role: GpuRoleClass;
  vramUsedMiB: number | null;
  vramTotalMiB: number | null;
  tempC: number | null;
  utilizationPct: number | null;
  historyPct?: number[];
}

export interface TedMetricsSnapshot {
  sourceStatus: "fresh" | "stale" | "missing";
  ageSeconds: number | null;
  gpus: GpuDeviceGauge[];
  energyMeasuredWh: number | null;
  energyEstimatedWh: number | null;
  energyUnknownEvents: number;
  costMeasuredUsd: number | null;
  costEstimatedUsd: number | null;
  quotaUsedPct: number | null;
  avgLatencyMs: number | null;
}

const ROLE_LABELS: Record<GpuRoleClass, string> = {
  primary_inference: "PRIMARY INFERENCE",
  avatar_dedicated: "AVATAR DEDICATED",
  short_burst_compute: "SHORT-BURST ONLY",
  fallback_loops: "BAKED LOOPS FALLBACK",
};

export function computeVramPercent(used: number | null, total: number | null): number | null {
  if (used == null || total == null || total <= 0) {
    return null;
  }
  return Math.max(0, Math.min(100, (used / total) * 100));
}

export function formatNullableMetric(value: number | null, unit: string, digits = 1): string {
  if (value == null || Number.isNaN(value)) {
    return "UNKNOWN";
  }
  return `${value.toFixed(digits)} ${unit}`;
}

export function renderSegmentedBar(percent: number | null, segments = 16): TemplateResult {
  const filled =
    percent == null ? 0 : Math.round((Math.max(0, Math.min(100, percent)) / 100) * segments);
  const tone =
    percent == null
      ? "var(--sp-steel-muted)"
      : percent >= 90
        ? "var(--sp-status-error)"
        : percent >= 75
          ? "var(--sp-status-warn)"
          : "var(--sp-cyan)";

  return html`
    <div
      style="display: grid; grid-template-columns: repeat(${segments}, 1fr); gap: 2px; height: 8px; margin-top: 6px;"
      aria-label=${percent == null ? "Unknown utilization" : `${percent.toFixed(0)} percent`}
    >
      ${Array.from({ length: segments }, (_, idx) => {
        const active = idx < filled;
        return html`
          <span
            style="display: block; height: 100%; border-radius: 1px; background: ${
              active ? tone : "var(--sp-steel-hairline)"
            };"
          ></span>
        `;
      })}
    </div>
  `;
}

export function renderSparklineSvg(
  points: number[] | undefined,
  width = 120,
  height = 26,
): TemplateResult {
  const safe = (points ?? []).filter((v) => Number.isFinite(v));
  if (safe.length < 2) {
    return html`
      <svg width=${width} height=${height} viewBox="0 0 ${width} ${height}" aria-hidden="true">
        <line
          x1="0"
          y1=${height / 2}
          x2=${width}
          y2=${height / 2}
          stroke="var(--sp-chart-grid)"
          stroke-dasharray="3 3"
        />
      </svg>
    `;
  }
  const min = Math.min(...safe, 0);
  const max = Math.max(...safe, 100);
  const span = Math.max(1, max - min);
  const coords = safe
    .map((val, idx) => {
      const x = (idx / (safe.length - 1)) * width;
      const y = height - 2 - ((val - min) / span) * (height - 4);
      return `${x.toFixed(1)},${y.toFixed(1)}`;
    })
    .join(" ");

  return html`
    <svg width=${width} height=${height} viewBox="0 0 ${width} ${height}" aria-hidden="true">
      <polyline fill="none" stroke="var(--sp-cyan)" stroke-width="1.25" points=${coords} />
    </svg>
  `;
}

export function renderHairlineArcGauge(
  label: string,
  percent: number | null,
  readout: string,
  sublabel: string,
): TemplateResult {
  const r = 24;
  const circ = 2 * Math.PI * r;
  const clamped = percent == null ? 0 : Math.max(0, Math.min(100, percent));
  const dash = (clamped / 100) * circ;
  const stroke =
    percent == null
      ? "var(--sp-steel-muted)"
      : clamped >= 95
        ? "var(--sp-status-error)"
        : clamped >= 80
          ? "var(--sp-status-warn)"
          : "var(--sp-cyan)";

  return html`
    <div
      class="stat"
      style="display: grid; grid-template-columns: 60px 1fr; align-items: center; gap: 12px;"
    >
      <svg width="60" height="60" viewBox="0 0 60 60" aria-hidden="true">
        <circle cx="30" cy="30" r=${r} fill="none" stroke="var(--sp-steel-hairline)" stroke-width="2" />
        <circle
          cx="30"
          cy="30"
          r=${r}
          fill="none"
          stroke=${stroke}
          stroke-width="2.25"
          stroke-dasharray="${dash.toFixed(1)} ${circ.toFixed(1)}"
          transform="rotate(-90 30 30)"
        />
        <text
          x="30"
          y="34"
          text-anchor="middle"
          fill="var(--sp-text-primary)"
          style="font-family: var(--sp-font-mono); font-size: 11px; font-variant-numeric: tabular-nums;"
        >
          ${percent == null ? "--" : `${Math.round(clamped)}%`}
        </text>
      </svg>
      <div>
        <div class="stat-label">${label}</div>
        <div class="mono" style="font-size: 16px; font-weight: 600; color: var(--sp-text-primary); margin-top: 2px;">
          ${readout}
        </div>
        <div class="mono" style="font-size: 11px; color: var(--sp-text-secondary); margin-top: 2px;">
          ${sublabel}
        </div>
      </div>
    </div>
  `;
}

export function renderTedTelemetrySection(snapshot: TedMetricsSnapshot): TemplateResult {
  const statusTone =
    snapshot.sourceStatus === "fresh"
      ? "var(--sp-status-mint)"
      : snapshot.sourceStatus === "stale"
        ? "var(--sp-status-warn)"
        : "var(--sp-steel-blue)";

  const energyReadout =
    snapshot.energyMeasuredWh != null
      ? `${snapshot.energyMeasuredWh.toFixed(3)} Wh`
      : snapshot.energyEstimatedWh != null
        ? `~${snapshot.energyEstimatedWh.toFixed(3)} Wh`
        : "UNKNOWN";
  const energySub =
    snapshot.energyMeasuredWh != null
      ? `MEASURED | UNK=${snapshot.energyUnknownEvents}`
      : snapshot.energyEstimatedWh != null
        ? `ESTIMATED | UNK=${snapshot.energyUnknownEvents}`
        : `NO TELEMETRY (UNK=${snapshot.energyUnknownEvents})`;

  const costReadout =
    snapshot.costMeasuredUsd != null
      ? `$${snapshot.costMeasuredUsd.toFixed(4)}`
      : snapshot.costEstimatedUsd != null
        ? `~$${snapshot.costEstimatedUsd.toFixed(4)}`
        : "UNKNOWN";

  return html`
    <section class="card sp-ticks" data-hud-module="ted-gauges">
      <div style="display: flex; align-items: center; justify-content: space-between; gap: 12px; margin-bottom: 14px;">
        <div>
          <div class="card-title">T.E.D. // GPU, VRAM, ENERGY &amp; QUOTA TELEMETRY</div>
          <div class="card-sub">
            Wired to bounded SQLite runtime snapshot; separates measured, estimated, and unknown values.
          </div>
        </div>
        <span class="mono" style="font-size: 11px; color: ${statusTone};">
          ${snapshot.sourceStatus.toUpperCase()}${snapshot.ageSeconds != null ? ` // ${snapshot.ageSeconds}s` : ""}
        </span>
      </div>

      <div class="grid grid-cols-3" style="gap: 12px;">
        ${renderHairlineArcGauge(
          "QUOTA WINDOW",
          snapshot.quotaUsedPct,
          snapshot.quotaUsedPct == null ? "UNKNOWN" : `${snapshot.quotaUsedPct.toFixed(1)}%`,
          "98% HARD HOLD CEILING",
        )}
        ${renderHairlineArcGauge(
          "ENERGY (T.E.D.)",
          snapshot.energyMeasuredWh != null ? Math.min(100, snapshot.energyMeasuredWh * 100) : null,
          energyReadout,
          energySub,
        )}
        ${renderHairlineArcGauge(
          "COST / LATENCY",
          snapshot.avgLatencyMs != null
            ? Math.min(100, (snapshot.avgLatencyMs / 2000) * 100)
            : null,
          costReadout,
          snapshot.avgLatencyMs == null
            ? "LATENCY: UNKNOWN"
            : `AVG ${snapshot.avgLatencyMs.toFixed(0)} ms`,
        )}
      </div>

      <div class="grid grid-cols-2" style="gap: 12px; margin-top: 14px;">
        ${
          snapshot.gpus.length === 0
            ? html`
                <div
                  class="stat mono"
                  style="grid-column: 1 / -1; color: var(--sp-text-secondary); font-size: 12px"
                >
                  NO GPU RUNTIME SNAPSHOT AVAILABLE — AWAITING /tools/runtime_snapshot
                </div>
              `
            : snapshot.gpus.map((gpu) => {
                const vramPct = computeVramPercent(gpu.vramUsedMiB, gpu.vramTotalMiB);
                const roleBadgeColor =
                  gpu.role === "short_burst_compute"
                    ? "var(--sp-status-warn)"
                    : gpu.role === "primary_inference"
                      ? "var(--sp-cyan)"
                      : "var(--sp-status-mint)";
                return html`
                  <div class="stat">
                    <div style="display: flex; justify-content: space-between; align-items: center; gap: 8px;">
                      <span class="sp-hud-heading" style="font-size: 13px;">${gpu.label}</span>
                      <span
                        class="mono"
                        style="font-size: 10px; padding: 1px 6px; border: 1px solid ${roleBadgeColor}; color: ${roleBadgeColor};"
                      >
                        ${ROLE_LABELS[gpu.role]}
                      </span>
                    </div>
                    <div
                      style="display: flex; justify-content: space-between; align-items: baseline; margin-top: 6px;"
                    >
                      <span class="mono" style="font-size: 12px; color: var(--sp-text-primary);">
                        VRAM:
                        ${
                          gpu.vramUsedMiB != null && gpu.vramTotalMiB != null
                            ? `${gpu.vramUsedMiB} / ${gpu.vramTotalMiB} MiB`
                            : "UNKNOWN"
                        }
                      </span>
                      <span class="mono" style="font-size: 11px; color: var(--sp-text-secondary);">
                        ${formatNullableMetric(gpu.tempC, "C", 0)}
                      </span>
                    </div>
                    ${renderSegmentedBar(vramPct)}
                    <div style="display: flex; justify-content: space-between; align-items: center; margin-top: 8px;">
                      <span class="mono" style="font-size: 11px; color: var(--sp-text-secondary);">
                        LOAD: ${gpu.utilizationPct == null ? "UNKNOWN" : `${gpu.utilizationPct.toFixed(0)}%`}
                      </span>
                      ${renderSparklineSvg(gpu.historyPct)}
                    </div>
                  </div>
                `;
              })
        }
      </div>
    </section>
  `;
}

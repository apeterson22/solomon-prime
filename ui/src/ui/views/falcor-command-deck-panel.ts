import { html } from "lit";
import {
  renderCoordinatorHandoffPanel,
  type CoordinatorHandoffViewModel,
} from "../hud/coordinator-handoff-panel.ts";
import { renderFalcorStageSlot, type FalcorAvatarState } from "../hud/falcor-stage-slot.ts";
import {
  renderFleetTopologyGraph,
  type TopologyLink,
  type TopologyNode,
} from "../hud/fleet-topology-graph.ts";
import type { RfMonitorStatusModel } from "../hud/rf-spectrum-panel.ts";
import { renderTedTelemetrySection, type TedMetricsSnapshot } from "../hud/ted-gauges.ts";
import type { TelemetryPoint } from "../hud/telemetry-stream-chart.ts";
import "../hud/falcor-gods-eye-stage.ts";
import "../hud/kiosk-controller.ts";
import "../hud/rf-spectrum-panel.ts";
import "../hud/telemetry-stream-chart.ts";
import "../hud/action-modal.ts";

export type CommandDeckSummary = {
  connected: boolean;
  edgeNodeCount?: number;
  rfReadinessState?: RfMonitorStatusModel["readinessState"];
  trustedActiveCount?: number;
  avatarState?: FalcorAvatarState;
  tedSnapshot?: TedMetricsSnapshot;
  rfStatus?: RfMonitorStatusModel;
  streamPoints?: TelemetryPoint[];
  topologyNodes?: TopologyNode[];
  topologyLinks?: TopologyLink[];
  coordinatorStatus?: CoordinatorHandoffViewModel;
  onRequestRfScan?: () => void;
};

const DEFAULT_TED_SNAPSHOT: TedMetricsSnapshot = {
  sourceStatus: "missing",
  ageSeconds: null,
  gpus: [],
  energyMeasuredWh: null,
  energyEstimatedWh: null,
  energyUnknownEvents: 0,
  costMeasuredUsd: null,
  costEstimatedUsd: null,
  quotaUsedPct: null,
  avgLatencyMs: null,
};

const DEFAULT_RF_STATUS: RfMonitorStatusModel = {
  readinessState: "standby",
  detail: "No RTL-SDR capture active",
  rtl433Installed: false,
  rtlsdrUsbPresent: false,
  servicePermissionsOk: false,
  centerFreqMhz: 433.92,
  spanMhz: 2.0,
  samples: [],
};

/**
 * Unified @tactical_cyan_hud Command Deck shell integrating:
 * - Parameterized FalcorStageContract mount slot (zero coupling to Copilot's shader internals)
 * - Responsive IPS Kiosk & AMOLED OLED Safe Mode controls
 * - High-precision T.E.D. GPU/VRAM/Energy/Quota gauges
 * - Honest RF Spectrum + Waterfall panel ("No RTL-SDR capture active" when empty)
 * - Pure Canvas 2D streaming telemetry chart & SVG Fleet/Agent topology graph
 */
export function renderFalcorCommandDeckPanel(summary: CommandDeckSummary) {
  const avatarState: FalcorAvatarState =
    summary.avatarState ?? (summary.connected ? "idle" : "degraded_loop");
  const rfStatus: RfMonitorStatusModel = summary.rfStatus ?? {
    ...DEFAULT_RF_STATUS,
    readinessState: summary.rfReadinessState ?? "standby",
  };
  const tedSnapshot = summary.tedSnapshot ?? DEFAULT_TED_SNAPSHOT;
  const topologyNodes: TopologyNode[] = summary.topologyNodes ?? [
    {
      id: "ctrl",
      label: "CONTROLLER",
      kind: "controller",
      state: summary.connected ? "online" : "offline",
      meta: "PRIMARY",
    },
    {
      id: "wk1",
      label: "COMPUTE GPU",
      kind: "worker",
      state: summary.connected ? "online" : "offline",
      meta: "INFERENCE",
    },
    {
      id: "edge1",
      label: "EDGE FLEET",
      kind: "edge",
      state: (summary.edgeNodeCount ?? 0) > 0 ? "online" : "offline",
      meta: `${summary.edgeNodeCount ?? 0} NODES`,
    },
    {
      id: "ag1",
      label: "ROUTER AGENT",
      kind: "agent",
      state: summary.connected ? "online" : "offline",
      meta: "LOCAL ONLY",
    },
  ];
  const topologyLinks: TopologyLink[] = summary.topologyLinks ?? [
    { from: "ctrl", to: "wk1", active: summary.connected },
    { from: "ctrl", to: "edge1", active: summary.connected && (summary.edgeNodeCount ?? 0) > 0 },
    { from: "ctrl", to: "ag1", active: summary.connected },
  ];

  return html`
    <section class="card sp-ticks sp-command-deck-panel" style="margin-top: 18px;">
      <div
        style="display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 12px; margin-bottom: 14px;"
      >
        <div>
          <div class="card-title" style="color: var(--sp-cyan);">
            SOLOMONPRIME // TACTICAL COMMAND HUD
          </div>
          <div class="card-sub">
            Unified Operator Surface — Telemetry, RF Spectrum, Fleet Topology &amp; Mobile Kiosk Controls
          </div>
        </div>
        <sp-kiosk-controls></sp-kiosk-controls>
      </div>

      <div
        style="display: grid; grid-template-columns: repeat(auto-fit, minmax(260px, 1fr)); gap: 16px; align-items: stretch;"
      >
        ${renderFalcorStageSlot({
          state: avatarState,
          connected: summary.connected,
          label: "FALCOR // STAGE CONTRACT",
        })}

        <div style="display: grid; gap: 12px; align-content: start;">
          <div class="stat-grid">
            <div class="stat">
              <div class="stat-label">EDGE NODES</div>
              <div class="stat-value mono">${summary.edgeNodeCount ?? 0}</div>
              <div class="muted">API-24+ Voice / Sensor / IR</div>
            </div>
            <div class="stat">
              <div class="stat-label">RF MONITOR</div>
              <div class="stat-value mono">${rfStatus.readinessState.toUpperCase()}</div>
              <div class="muted">RTL-SDR / rtl_433 Guarded</div>
            </div>
            <div class="stat">
              <div class="stat-label">TRUSTED DEVICES</div>
              <div class="stat-value mono">${summary.trustedActiveCount ?? 0}</div>
              <div class="muted">Mode A AegisQR + Mode B mTLS</div>
            </div>
            <div class="stat">
              <div class="stat-label">SHELL MODE</div>
              <div class="stat-value mono">${summary.connected ? "ONLINE" : "STANDBY"}</div>
              <div class="muted">Single-Controller Auth</div>
            </div>
          </div>
          <sp-telemetry-stream-chart .points=${summary.streamPoints ?? []}></sp-telemetry-stream-chart>
        </div>
      </div>

      <div style="margin-top: 16px;">
        ${renderTedTelemetrySection(tedSnapshot)}
      </div>

      ${
        summary.coordinatorStatus
          ? html`<div style="margin-top: 16px;">
              ${renderCoordinatorHandoffPanel(summary.coordinatorStatus)}
            </div>`
          : html``
      }

      <div style="display: grid; grid-template-columns: repeat(auto-fit, minmax(300px, 1fr)); gap: 16px; margin-top: 16px;">
        <sp-rf-spectrum-panel
          .status=${rfStatus}
          @rf-request-scan=${() => summary.onRequestRfScan?.()}
        ></sp-rf-spectrum-panel>
        ${renderFleetTopologyGraph(topologyNodes, topologyLinks)}
      </div>
    </section>
  `;
}

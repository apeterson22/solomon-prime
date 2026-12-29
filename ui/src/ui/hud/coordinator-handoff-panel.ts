import { html, type TemplateResult } from "lit";

export interface CoordinatorLeaseView {
  role: string;
  holderId: string;
  state: "ACTIVE" | "HELD_CHECKPOINT" | "EXPIRED";
  quotaPct: number;
  checkpointAcked: boolean;
}

export interface FreeProviderPoolView {
  localReady: boolean;
  localModels: string[];
  freeCloudHealthyCount: number;
  freeCloudSample: string[];
  degradedModels: string[];
  paidDispatchEnabled: boolean;
}

export interface DeviceBrainSummaryView {
  totalMappedDevices: number;
  verified3dCount: number;
  topLocations: string[];
}

export interface CoordinatorHandoffViewModel {
  mode: "SHADOW" | "ACTIVE";
  authorityOwner: string;
  readyForTransfer: boolean;
  gatesPassed: number;
  gatesTotal: number;
  missingGates: string[];
  leases: CoordinatorLeaseView[];
  providers: FreeProviderPoolView;
  deviceBrain?: DeviceBrainSummaryView;
  onRefreshFreeCatalog?: () => void;
  onRunShadowCheck?: () => void;
}

export function formatCoordinatorReadiness(vm: CoordinatorHandoffViewModel): string {
  const pct = vm.gatesTotal > 0 ? Math.round((vm.gatesPassed / vm.gatesTotal) * 100) : 0;
  return `${vm.gatesPassed}/${vm.gatesTotal} GATES (${pct}%)`;
}

/**
 * Tactical Cyan HUD panel exposing SolomonPrime's Coordinator Handoff state (#11),
 * exclusive worker leases (#16/#9/T19), strict local-first + $0.00 free cloud model pool (#24),
 * and Device Knowledge Brain awareness. Consumes --sp-* tokens exclusively.
 */
export function renderCoordinatorHandoffPanel(vm: CoordinatorHandoffViewModel): TemplateResult {
  const modeTone = vm.mode === "ACTIVE" ? "var(--sp-status-mint)" : "var(--sp-status-warn)";
  const paidBadgeColor = vm.providers.paidDispatchEnabled
    ? "var(--sp-status-error)"
    : "var(--sp-status-mint)";

  return html`
    <section
      class="sp-hud-panel sp-ticks"
      data-panel="coordinator-handoff"
      style="padding: 14px; background: var(--sp-obsidian); border: var(--sp-border-hairline); display: grid; gap: 12px;"
    >
      <div
        style="display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 8px; border-bottom: var(--sp-border-hairline); padding-bottom: 8px;"
      >
        <div>
          <div class="sp-hud-heading" style="font-size: 13px; color: var(--sp-cyan);">
            COORDINATOR HANDOFF &amp; FREE-MODEL ROUTER
          </div>
          <div class="mono" style="font-size: 11px; color: var(--sp-text-secondary);">
            OWNER: ${vm.authorityOwner.toUpperCase()} · ${formatCoordinatorReadiness(vm)}
          </div>
        </div>
        <div style="display: flex; flex-wrap: wrap; gap: 6px; align-items: center;">
          <span
            class="mono"
            style="padding: 3px 8px; font-size: 11px; border: 1px solid ${modeTone}; color: ${modeTone}; border-radius: var(--sp-radius-sharp);"
          >
            MODE: ${vm.mode}
          </span>
          <span
            class="mono"
            style="padding: 3px 8px; font-size: 11px; border: 1px solid ${paidBadgeColor}; color: ${paidBadgeColor}; border-radius: var(--sp-radius-sharp);"
          >
            PAID FALLBACK: ${vm.providers.paidDispatchEnabled ? "ENABLED" : "LOCKED OFF"}
          </span>
        </div>
      </div>

      <div style="display: grid; grid-template-columns: repeat(auto-fit, minmax(220px, 1fr)); gap: 10px;">
        <div
          style="padding: 10px; background: var(--sp-slate-glass); border: var(--sp-border-hairline); border-radius: var(--sp-radius-sharp); display: grid; gap: 4px;"
        >
          <div class="sp-hud-heading" style="font-size: 11px; color: var(--sp-cyan);">
            LOCAL + FREE MODEL POOL ($0.00)
          </div>
          <div class="mono" style="font-size: 12px; color: var(--sp-text-primary);">
            LOCAL: ${vm.providers.localModels.length} · FREE CLOUD: ${vm.providers.freeCloudHealthyCount}
          </div>
          <div class="mono" style="font-size: 10px; color: var(--sp-text-secondary);">
            ${
              vm.providers.localModels.length > 0
                ? vm.providers.localModels.slice(0, 3).join(" · ")
                : "NO LOCAL MODELS DETECTED"
            }
          </div>
          <div class="mono" style="font-size: 10px; color: var(--sp-status-mint);">
            ${
              vm.providers.freeCloudSample.length > 0
                ? vm.providers.freeCloudSample.slice(0, 3).join(" · ")
                : "FREE CATALOG STANDBY"
            }
          </div>
        </div>

        <div
          style="padding: 10px; background: var(--sp-slate-glass); border: var(--sp-border-hairline); border-radius: var(--sp-radius-sharp); display: grid; gap: 4px;"
        >
          <div class="sp-hud-heading" style="font-size: 11px; color: var(--sp-cyan);">
            EXCLUSIVE WORKER LEASES (#16 / #9)
          </div>
          ${
            vm.leases.length === 0
              ? html`
                  <div class="mono" style="font-size: 11px; color: var(--sp-text-secondary)">
                    NO ACTIVE WORKER LEASES
                  </div>
                `
              : vm.leases.slice(0, 4).map(
                  (lease) => html`
                    <div
                      class="mono"
                      style="display: flex; justify-content: space-between; font-size: 10px; color: var(--sp-text-primary);"
                    >
                      <span>${lease.role.toUpperCase()} (${lease.holderId})</span>
                      <span
                        style="color: ${
                          lease.state === "ACTIVE"
                            ? "var(--sp-status-mint)"
                            : "var(--sp-status-warn)"
                        };"
                      >
                        ${lease.state} · ${Math.round(lease.quotaPct)}%
                      </span>
                    </div>
                  `,
                )
          }
        </div>

        <div
          style="padding: 10px; background: var(--sp-slate-glass); border: var(--sp-border-hairline); border-radius: var(--sp-radius-sharp); display: grid; gap: 4px;"
        >
          <div class="sp-hud-heading" style="font-size: 11px; color: var(--sp-cyan);">
            DEVICE KNOWLEDGE BRAIN
          </div>
          <div class="mono" style="font-size: 12px; color: var(--sp-text-primary);">
            MAPPED: ${vm.deviceBrain?.totalMappedDevices ?? 0} · 3D VERIFIED: ${vm.deviceBrain?.verified3dCount ?? 0}
          </div>
          <div class="mono" style="font-size: 10px; color: var(--sp-text-secondary);">
            ${
              vm.deviceBrain && vm.deviceBrain.topLocations.length > 0
                ? vm.deviceBrain.topLocations.slice(0, 4).join(" · ")
                : "TAG DEVICES FROM MOBILE MAP TO INDEX"
            }
          </div>
        </div>
      </div>

      ${
        vm.missingGates.length > 0
          ? html`
              <div class="mono" style="font-size: 10px; color: var(--sp-status-warn);">
                PENDING HANDOFF GATES: ${vm.missingGates.join(" · ")}
              </div>
            `
          : html`
              <div class="mono" style="font-size: 10px; color: var(--sp-status-mint)">
                ALL HANDOFF GATES VERIFIED — READY FOR OWNER AUTHORITY TRANSFER (REVERSE TRANSFER ARMED)
              </div>
            `
      }

      <div style="display: flex; flex-wrap: wrap; gap: 8px;">
        <button
          type="button"
          class="btn"
          style="border-radius: var(--sp-radius-sharp);"
          @click=${() => vm.onRefreshFreeCatalog?.()}
        >
          REFRESH FREE CATALOG
        </button>
        <button
          type="button"
          class="btn"
          style="border-radius: var(--sp-radius-sharp);"
          @click=${() => vm.onRunShadowCheck?.()}
        >
          RUN SHADOW HANDOFF CHECK
        </button>
      </div>
    </section>
  `;
}

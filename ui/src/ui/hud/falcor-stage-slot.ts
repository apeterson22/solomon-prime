import { html, type TemplateResult } from "lit";

/**
 * Clean mount contract between the global HUD shell (owned by feat/webui-hud-design-system)
 * and Copilot's FalcorGodsEyeStage shader/avatar component (owned by feat/falcor-graphics-polish).
 * Zero coupling to shader internals; renders a lightweight obsidian standby frame if rendered standalone.
 */
export type FalcorAvatarState =
  | "idle"
  | "listening"
  | "thinking"
  | "speaking"
  | "barge_in"
  | "degraded_loop";

export interface FalcorStageContract {
  state: FalcorAvatarState;
  connected: boolean;
  ttsActive?: boolean;
  mountTagName?: string;
  label?: string;
}

export function isFalcorStageRegistered(tagName = "falcor-gods-eye-stage"): boolean {
  return typeof customElements !== "undefined" && Boolean(customElements.get(tagName));
}

export function renderFalcorStageSlot(contract: FalcorStageContract): TemplateResult {
  const tagName = contract.mountTagName ?? "falcor-gods-eye-stage";
  const registered = isFalcorStageRegistered(tagName);
  const stateLabel = contract.state.toUpperCase().replace("_", " ");
  const dotColor =
    contract.state === "speaking" || contract.state === "listening"
      ? "var(--sp-cyan)"
      : contract.state === "degraded_loop"
        ? "var(--sp-status-warn)"
        : contract.connected
          ? "var(--sp-status-mint)"
          : "var(--sp-steel-blue)";

  return html`
    <div
      class="sp-hud-panel sp-ticks"
      data-slot="falcor-stage"
      data-stage-registered=${registered ? "true" : "false"}
      style="min-height: 240px; display: flex; flex-direction: column; overflow: hidden; background: var(--sp-obsidian);"
    >
      <div
        style="display: flex; align-items: center; justify-content: space-between; padding: 8px 12px; border-bottom: var(--sp-border-hairline); background: var(--sp-slate-glass);"
      >
        <span class="sp-hud-heading" style="font-size: 12px; color: var(--sp-cyan);">
          ${contract.label ?? "FALCOR // STAGE SLOT"}
        </span>
        <span class="mono" style="display: inline-flex; align-items: center; gap: 6px; font-size: 11px;">
          <span
            style="width: 6px; height: 6px; border-radius: 1px; background: ${dotColor}; display: inline-block;"
          ></span>
          ${stateLabel}
        </span>
      </div>
      ${
        registered
          ? html`
              <div style="flex: 1; min-height: 204px;">
                <falcor-gods-eye-stage
                  .state=${contract.state}
                  .connected=${contract.connected}
                ></falcor-gods-eye-stage>
              </div>
            `
          : html`
              <div
                style="flex: 1; min-height: 204px; display: grid; place-items: center; padding: 20px; text-align: center; background: radial-gradient(circle at 50% 45%, var(--sp-slate-glass) 0%, var(--sp-obsidian) 72%);"
              >
                <div style="display: grid; gap: 8px; justify-items: center;">
                  <svg
                    width="48"
                    height="48"
                    viewBox="0 0 48 48"
                    fill="none"
                    stroke="var(--sp-cyan-hairline)"
                    aria-hidden="true"
                  >
                    <circle cx="24" cy="24" r="18" stroke-dasharray="4 4" />
                    <circle cx="24" cy="24" r="10" />
                    <line x1="24" y1="2" x2="24" y2="8" />
                    <line x1="24" y1="40" x2="24" y2="46" />
                    <line x1="2" y1="24" x2="8" y2="24" />
                    <line x1="40" y1="24" x2="46" y2="24" />
                  </svg>
                  <div class="sp-hud-heading" style="font-size: 13px; color: var(--sp-text-primary);">
                    FALCOR STAGE STANDBY
                  </div>
                  <div class="mono" style="font-size: 11px; color: var(--sp-text-secondary);">
                    CONTRACT READY // ${contract.connected ? "ONLINE" : "OFFLINE"}
                  </div>
                </div>
              </div>
            `
      }
    </div>
  `;
}

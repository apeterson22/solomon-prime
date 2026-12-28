import { html, nothing } from "lit";
import type { AppViewState } from "../app-view-state.ts";

export function renderGatewayUrlConfirmation(state: AppViewState) {
  const { pendingGatewayUrl } = state;
  if (!pendingGatewayUrl) {
    return nothing;
  }

  return html`
    <div class="exec-approval-overlay" role="dialog" aria-modal="true" aria-live="polite">
      <div class="exec-approval-card sp-ticks">
        <div class="exec-approval-header">
          <div>
            <div class="exec-approval-title">CHANGE GATEWAY ENDPOINT</div>
            <div class="exec-approval-sub mono">RECONNECTS SESSION TO TARGET GATEWAY</div>
          </div>
        </div>
        <div class="exec-approval-command mono">${pendingGatewayUrl}</div>
        <div class="sp-modal-callout sp-modal-callout--warn" style="margin-top: 12px;">
          VERIFY ENDPOINT TRUST BEFORE CONFIRMING. UNTRUSTED GATEWAYS CAN COMPROMISE CREDENTIALS.
        </div>
        <div class="exec-approval-actions">
          <button
            class="btn primary"
            @click=${() => state.handleGatewayUrlConfirm()}
          >
            Confirm
          </button>
          <button
            class="btn"
            @click=${() => state.handleGatewayUrlCancel()}
          >
            Cancel
          </button>
        </div>
      </div>
    </div>
  `;
}

import { LitElement, css, html, nothing } from "lit";
import { customElement, property, state } from "lit/decorators.js";

export interface ActionModalHttpResult {
  ok: boolean;
  status: number;
  errorCode?: string;
  detail?: string;
  body?: unknown;
}

export interface ActionModalState {
  open: boolean;
  submitting: boolean;
  reviewNote: string;
  errorStatus: number | null;
  errorSeverity: "warn" | "error" | null;
  errorMessage: string | null;
}

/**
 * Pure testable state machine that eliminates silent-close modals across SolomonPrime
 * (RF Monitoring scan, Device Approval/Revocation, Exec Approvals):
 * - Rejects empty required review notes inline before firing network I/O.
 * - Blocks double-submit while awaiting the real backend response.
 * - Keeps the modal OPEN on any 4xx/5xx/network failure with real HTTP status + detail.
 * - Auto-refreshes backing tables via onSuccess and closes ONLY on 2xx success.
 */
export class ActionModalController {
  state: ActionModalState = {
    open: false,
    submitting: false,
    reviewNote: "",
    errorStatus: null,
    errorSeverity: null,
    errorMessage: null,
  };

  constructor(private readonly requireReviewNote = true) {}

  openModal(): void {
    this.state = {
      open: true,
      submitting: false,
      reviewNote: "",
      errorStatus: null,
      errorSeverity: null,
      errorMessage: null,
    };
  }

  closeModal(): void {
    if (this.state.submitting) {
      return; // Never silent-close mid-flight
    }
    this.state = { ...this.state, open: false };
  }

  setReviewNote(note: string): void {
    this.state = {
      ...this.state,
      reviewNote: note,
      errorMessage: this.state.errorStatus === 400 ? null : this.state.errorMessage,
      errorStatus: this.state.errorStatus === 400 ? null : this.state.errorStatus,
    };
  }

  async confirm(
    executor: (reviewNote: string) => Promise<ActionModalHttpResult>,
    onSuccess?: (result: ActionModalHttpResult) => Promise<void> | void,
  ): Promise<boolean> {
    if (this.state.submitting) {
      return false; // Prevent double-submit
    }
    const cleanNote = this.state.reviewNote.trim();
    if (this.requireReviewNote && !cleanNote) {
      this.state = {
        ...this.state,
        open: true,
        errorStatus: 400,
        errorSeverity: "warn",
        errorMessage:
          "HTTP 400 // REVIEW_NOTE_REQUIRED: Enter a non-empty operator review note before confirming.",
      };
      return false;
    }

    this.state = {
      ...this.state,
      submitting: true,
      errorStatus: null,
      errorSeverity: null,
      errorMessage: null,
    };

    try {
      const res = await executor(cleanNote);
      if (res.ok && res.status >= 200 && res.status < 300) {
        if (onSuccess) {
          await onSuccess(res);
        }
        this.state = {
          open: false,
          submitting: false,
          reviewNote: "",
          errorStatus: null,
          errorSeverity: null,
          errorMessage: null,
        };
        return true;
      }
      const severity: "warn" | "error" = res.status >= 400 && res.status < 500 ? "warn" : "error";
      const codePart = res.errorCode ? ` (${res.errorCode})` : "";
      const detailPart = res.detail ? `: ${res.detail}` : "";
      this.state = {
        ...this.state,
        open: true, // Strictly remain open on failure
        submitting: false,
        errorStatus: res.status,
        errorSeverity: severity,
        errorMessage: `HTTP ${res.status}${codePart}${detailPart}`,
      };
      return false;
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      this.state = {
        ...this.state,
        open: true, // Strictly remain open on network/transport failure
        submitting: false,
        errorStatus: 0,
        errorSeverity: "error",
        errorMessage: `NETWORK_ERROR: ${msg}`,
      };
      return false;
    }
  }
}

/** Helper executing an authenticated JSON POST and extracting real HTTP status + typed detail. */
export async function executeJsonActionRequest(
  url: string,
  payload: Record<string, unknown>,
  headers: Record<string, string> = {},
  fetchImpl: typeof fetch = fetch,
): Promise<ActionModalHttpResult> {
  const resp = await fetchImpl(url, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      ...headers,
    },
    body: JSON.stringify(payload),
  });
  let parsed: Record<string, unknown> | null = null;
  let rawText = "";
  try {
    rawText = await resp.text();
    parsed = rawText ? (JSON.parse(rawText) as Record<string, unknown>) : null;
  } catch {
    parsed = null;
  }
  if (resp.ok) {
    return { ok: true, status: resp.status, body: parsed ?? rawText };
  }
  const errorCode =
    typeof parsed?.error_code === "string"
      ? parsed.error_code
      : typeof parsed?.error === "string"
        ? parsed.error
        : "request_failed";
  const detail =
    typeof parsed?.detail === "string"
      ? parsed.detail
      : typeof parsed?.message === "string"
        ? parsed.message
        : rawText.slice(0, 220) || resp.statusText || "Backend rejected request.";
  return {
    ok: false,
    status: resp.status,
    errorCode,
    detail,
    body: parsed ?? rawText,
  };
}

@customElement("sp-action-modal")
export class SpActionModal extends LitElement {
  static styles = css`
    :host {
      display: contents;
    }
    .backdrop {
      position: fixed;
      inset: 0;
      z-index: 90;
      display: grid;
      place-items: center;
      padding: 16px;
      background: rgba(6, 11, 18, 0.88);
    }
    @supports ((backdrop-filter: blur(1px)) or (-webkit-backdrop-filter: blur(1px))) {
      .backdrop {
        background: rgba(6, 11, 18, 0.72);
        -webkit-backdrop-filter: blur(var(--sp-glass-blur, 12px));
        backdrop-filter: blur(var(--sp-glass-blur, 12px));
      }
    }
    .card {
      width: min(500px, 100%);
      border: 1px solid var(--sp-cyan-hairline, rgba(0, 229, 255, 0.55));
      border-radius: 2px;
      background: var(--sp-slate-glass, #0d1924);
      padding: 20px;
      color: var(--sp-text-primary, #e6f1ff);
      display: grid;
      gap: 12px;
    }
    .title {
      font-family: var(--sp-font-heading, sans-serif);
      font-weight: 600;
      font-size: 16px;
      letter-spacing: 0.08em;
      text-transform: uppercase;
      color: var(--sp-cyan, #00e5ff);
    }
    .desc {
      font-size: 13px;
      color: var(--sp-text-secondary, #9bb2c9);
    }
    textarea {
      width: 100%;
      min-height: 76px;
      padding: 10px;
      border: 1px solid var(--sp-steel-muted, rgba(91, 115, 140, 0.42));
      border-radius: 2px;
      background: var(--sp-obsidian, #060b12);
      color: var(--sp-text-primary, #e6f1ff);
      font-family: var(--sp-font-mono, monospace);
      font-size: 12px;
      resize: vertical;
    }
    .callout {
      padding: 10px 12px;
      border-radius: 2px;
      font-family: var(--sp-font-mono, monospace);
      font-size: 12px;
      border: 1px solid var(--sp-status-error, #ff3b5c);
      background: rgba(255, 59, 92, 0.14);
      color: var(--sp-status-error, #ff3b5c);
    }
    .callout.warn {
      border-color: var(--sp-status-warn, #ffb020);
      background: rgba(255, 176, 32, 0.14);
      color: var(--sp-status-warn, #ffb020);
    }
    .actions {
      display: flex;
      justify-content: flex-end;
      gap: 10px;
    }
    button {
      min-height: 38px;
      padding: 8px 14px;
      border-radius: 2px;
      border: 1px solid var(--sp-steel-muted, rgba(91, 115, 140, 0.42));
      background: var(--sp-obsidian, #060b12);
      color: var(--sp-text-primary, #e6f1ff);
      font-family: var(--sp-font-heading, sans-serif);
      font-weight: 600;
      text-transform: uppercase;
      letter-spacing: 0.06em;
      cursor: pointer;
    }
    button.primary {
      border-color: var(--sp-cyan, #00e5ff);
      background: rgba(0, 229, 255, 0.12);
      color: var(--sp-cyan, #00e5ff);
    }
    button:disabled {
      opacity: 0.55;
      cursor: not-allowed;
    }
  `;

  @property({ type: Boolean }) open = false;
  @property({ type: String }) modalTitle = "Operator Action Confirmation";
  @property({ type: String }) description = "Provide a review note to record with this action.";
  @property({ type: String }) confirmLabel = "Confirm";
  @property({ type: Boolean }) requireNote = true;
  @property({ attribute: false }) onExecute?: (note: string) => Promise<ActionModalHttpResult>;
  @property({ attribute: false }) onSuccess?: (res: ActionModalHttpResult) => Promise<void> | void;

  @state() private ctrl = new ActionModalController(true);

  protected willUpdate(changed: Map<string, unknown>): void {
    if (changed.has("open") && this.open && !this.ctrl.state.open) {
      this.ctrl = new ActionModalController(this.requireNote);
      this.ctrl.openModal();
    }
  }

  private async handleConfirm(): Promise<void> {
    if (!this.onExecute) {
      return;
    }
    const ok = await this.ctrl.confirm(this.onExecute, this.onSuccess);
    this.requestUpdate();
    if (ok) {
      this.open = false;
      this.dispatchEvent(new CustomEvent("modal-closed", { bubbles: true, composed: true }));
    }
  }

  private handleCancel(): void {
    if (this.ctrl.state.submitting) {
      return;
    }
    this.ctrl.closeModal();
    this.open = false;
    this.dispatchEvent(new CustomEvent("modal-closed", { bubbles: true, composed: true }));
  }

  render() {
    if (!this.open) {
      return nothing;
    }
    const st = this.ctrl.state;
    return html`
      <div class="backdrop" role="dialog" aria-modal="true" aria-label=${this.modalTitle}>
        <div class="card">
          <div class="title">${this.modalTitle}</div>
          <div class="desc">${this.description}</div>
          ${
            st.submitting
              ? html`
                  <div class="sp-loading-bar" aria-label="Executing request"></div>
                `
              : nothing
          }
          <textarea
            .value=${st.reviewNote}
            ?disabled=${st.submitting}
            placeholder="Required operator review note..."
            @input=${(e: Event) => {
              this.ctrl.setReviewNote((e.target as HTMLTextAreaElement).value);
              this.requestUpdate();
            }}
          ></textarea>
          ${
            st.errorMessage
              ? html`
                  <div
                    class="callout ${st.errorSeverity === "warn" ? "warn" : ""}"
                    role="alert"
                    data-http-status=${st.errorStatus ?? ""}
                  >
                    ${st.errorMessage}
                  </div>
                `
              : nothing
          }
          <div class="actions">
            <button type="button" ?disabled=${st.submitting} @click=${() => this.handleCancel()}>Cancel</button>
            <button type="button" class="primary" ?disabled=${st.submitting} @click=${() => void this.handleConfirm()}>
              ${st.submitting ? "EXECUTING..." : this.confirmLabel}
            </button>
          </div>
        </div>
      </div>
    `;
  }
}

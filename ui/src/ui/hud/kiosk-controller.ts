import { LitElement, css, html } from "lit";
import { customElement, state } from "lit/decorators.js";

export type KioskProfile = "desktop" | "ips" | "amoled";

export interface KioskDisplayState {
  profile: KioskProfile;
  oledSafe: boolean;
  dimmed: boolean;
  shiftX: number;
  shiftY: number;
}

const OLED_DRIFT_STEPS: ReadonlyArray<readonly [number, number]> = [
  [0, 0],
  [2, 0],
  [4, 2],
  [2, 4],
  [0, 2],
  [-2, 0],
];

const STORAGE_PROFILE_KEY = "sp.kiosk.profile";
const STORAGE_OLED_KEY = "sp.kiosk.oledSafe";

/**
 * Responsive Display & Mobile Kiosk Controller (No TV Targets):
 * - IPS Phone Kiosk Profile (high contrast, >= 44px chamfered hit areas, optional auto-dim).
 * - AMOLED OLED Safe Mode (pure obsidian backdrop, dimmed idle cyan, slow 2px-4px pixel drift).
 * - Honors prefers-reduced-motion (pauses pixel shift) and cleanly disposes timers on unmount.
 */
export class KioskDisplayController {
  state: KioskDisplayState = {
    profile: "desktop",
    oledSafe: false,
    dimmed: false,
    shiftX: 0,
    shiftY: 0,
  };

  private driftIdx = 0;
  private driftTimer: ReturnType<typeof setInterval> | null = null;
  private dimTimer: ReturnType<typeof setTimeout> | null = null;
  private readonly targetEl: HTMLElement | null;
  private readonly reducedMotionFn: () => boolean;
  private readonly driftIntervalMs: number;
  private readonly autoDimMs: number;

  constructor(options?: {
    targetEl?: HTMLElement | null;
    reducedMotionFn?: () => boolean;
    driftIntervalMs?: number;
    autoDimMs?: number;
  }) {
    this.targetEl =
      options?.targetEl !== undefined
        ? options.targetEl
        : typeof document !== "undefined"
          ? document.documentElement
          : null;
    this.reducedMotionFn =
      options?.reducedMotionFn ??
      (() =>
        typeof window !== "undefined" &&
        typeof window.matchMedia === "function" &&
        window.matchMedia("(prefers-reduced-motion: reduce)").matches);
    this.driftIntervalMs = options?.driftIntervalMs ?? 60_000;
    this.autoDimMs = options?.autoDimMs ?? 120_000;
    this.restoreFromStorage();
  }

  private restoreFromStorage(): void {
    if (typeof localStorage === "undefined") {
      return;
    }
    const savedProf = localStorage.getItem(STORAGE_PROFILE_KEY);
    if (savedProf === "desktop" || savedProf === "ips" || savedProf === "amoled") {
      this.state.profile = savedProf;
    }
    this.state.oledSafe =
      localStorage.getItem(STORAGE_OLED_KEY) === "true" || this.state.profile === "amoled";
    this.applyDomAttributes();
  }

  setProfile(profile: KioskProfile): void {
    const oledSafe = profile === "amoled" ? true : this.state.oledSafe;
    this.state = { ...this.state, profile, oledSafe };
    if (typeof localStorage !== "undefined") {
      localStorage.setItem(STORAGE_PROFILE_KEY, profile);
      localStorage.setItem(STORAGE_OLED_KEY, String(oledSafe));
    }
    this.syncTimers();
    this.applyDomAttributes();
  }

  setOledSafe(enabled: boolean): void {
    this.state = {
      ...this.state,
      oledSafe: enabled,
      shiftX: enabled ? this.state.shiftX : 0,
      shiftY: enabled ? this.state.shiftY : 0,
    };
    if (typeof localStorage !== "undefined") {
      localStorage.setItem(STORAGE_OLED_KEY, String(enabled));
    }
    this.syncTimers();
    this.applyDomAttributes();
  }

  stepOledPixelShift(): void {
    if (!this.state.oledSafe || this.reducedMotionFn()) {
      this.state = { ...this.state, shiftX: 0, shiftY: 0 };
      this.applyDomAttributes();
      return;
    }
    this.driftIdx = (this.driftIdx + 1) % OLED_DRIFT_STEPS.length;
    const [dx, dy] = OLED_DRIFT_STEPS[this.driftIdx];
    this.state = { ...this.state, shiftX: dx, shiftY: dy };
    this.applyDomAttributes();
  }

  recordUserActivity(): void {
    if (this.state.dimmed) {
      this.state = { ...this.state, dimmed: false };
      this.applyDomAttributes();
    }
    this.resetAutoDimTimer();
  }

  private syncTimers(): void {
    if (this.driftTimer != null) {
      clearInterval(this.driftTimer);
      this.driftTimer = null;
    }
    if (this.state.oledSafe && !this.reducedMotionFn()) {
      this.driftTimer = setInterval(() => this.stepOledPixelShift(), this.driftIntervalMs);
    }
    this.resetAutoDimTimer();
  }

  private resetAutoDimTimer(): void {
    if (this.dimTimer != null) {
      clearTimeout(this.dimTimer);
      this.dimTimer = null;
    }
    if (this.state.profile === "ips" || this.state.profile === "amoled") {
      this.dimTimer = setTimeout(() => {
        this.state = { ...this.state, dimmed: true };
        this.applyDomAttributes();
      }, this.autoDimMs);
    }
  }

  private applyDomAttributes(): void {
    const el = this.targetEl;
    if (!el) {
      return;
    }
    el.setAttribute("data-kiosk-profile", this.state.profile);
    el.setAttribute("data-oled-safe", this.state.oledSafe ? "true" : "false");
    el.setAttribute("data-kiosk-dim", this.state.dimmed ? "true" : "false");
    el.style.setProperty("--sp-oled-shift-x", `${this.state.shiftX}px`);
    el.style.setProperty("--sp-oled-shift-y", `${this.state.shiftY}px`);
  }

  dispose(): void {
    if (this.driftTimer != null) {
      clearInterval(this.driftTimer);
      this.driftTimer = null;
    }
    if (this.dimTimer != null) {
      clearTimeout(this.dimTimer);
      this.dimTimer = null;
    }
  }
}

@customElement("sp-kiosk-controls")
export class SpKioskControls extends LitElement {
  static styles = css`
    :host {
      display: inline-flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 6px;
    }
    button {
      border: 1px solid var(--sp-steel-muted, rgba(91, 115, 140, 0.42));
      border-radius: 2px;
      background: var(--sp-obsidian, #060b12);
      color: var(--sp-text-secondary, #9bb2c9);
      font-family: var(--sp-font-mono, monospace);
      font-size: 11px;
      padding: 5px 8px;
      cursor: pointer;
    }
    button.active {
      border-color: var(--sp-cyan, #00e5ff);
      background: rgba(0, 229, 255, 0.12);
      color: var(--sp-cyan, #00e5ff);
    }
  `;

  @state() private ctrl = new KioskDisplayController();

  disconnectedCallback(): void {
    this.ctrl.dispose();
    super.disconnectedCallback();
  }

  private selectProfile(p: KioskProfile): void {
    this.ctrl.setProfile(p);
    this.requestUpdate();
  }

  private toggleOled(): void {
    this.ctrl.setOledSafe(!this.ctrl.state.oledSafe);
    this.requestUpdate();
  }

  render() {
    const st = this.ctrl.state;
    return html`
      <button
        type="button"
        class=${st.profile === "desktop" ? "active" : ""}
        @click=${() => this.selectProfile("desktop")}
      >
        DESKTOP
      </button>
      <button
        type="button"
        class=${st.profile === "ips" ? "active" : ""}
        @click=${() => this.selectProfile("ips")}
      >
        IPS KIOSK
      </button>
      <button
        type="button"
        class=${st.oledSafe ? "active" : ""}
        @click=${() => this.toggleOled()}
      >
        OLED SAFE: ${st.oledSafe ? "ON" : "OFF"}
      </button>
    `;
  }
}

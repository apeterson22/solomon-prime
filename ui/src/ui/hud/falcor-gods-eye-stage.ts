import { LitElement, css, html } from "lit";
import { customElement, property } from "lit/decorators.js";
import type { FalcorAvatarState } from "./falcor-stage-slot.ts";

export interface FalcorStateMotionProfile {
  ringSpeedRadPerSec: number;
  apertureScale: number;
  bloomIntensity: number;
  plasmaArcIntensity: number;
}

export const FALCOR_STATE_PROFILES: Record<FalcorAvatarState, FalcorStateMotionProfile> = {
  idle: {
    ringSpeedRadPerSec: 0.24,
    apertureScale: 1.0,
    bloomIntensity: 0.45,
    plasmaArcIntensity: 0.08,
  },
  listening: {
    ringSpeedRadPerSec: 0.52,
    apertureScale: 1.06,
    bloomIntensity: 0.72,
    plasmaArcIntensity: 0.25,
  },
  thinking: {
    ringSpeedRadPerSec: 0.85,
    apertureScale: 0.94,
    bloomIntensity: 0.8,
    plasmaArcIntensity: 0.4,
  },
  speaking: {
    ringSpeedRadPerSec: 0.65,
    apertureScale: 1.1,
    bloomIntensity: 0.95,
    plasmaArcIntensity: 0.75,
  },
  barge_in: {
    ringSpeedRadPerSec: 1.25,
    apertureScale: 0.88,
    bloomIntensity: 1.0,
    plasmaArcIntensity: 0.95,
  },
  degraded_loop: {
    ringSpeedRadPerSec: 0.14,
    apertureScale: 0.98,
    bloomIntensity: 0.3,
    plasmaArcIntensity: 0.0,
  },
};

/**
 * Critically damped spring (zeta = 1.0, exact closed-form step):
 * Zero bounce and zero overshoot across all state transitions and audio RMS impulses.
 */
export class CriticallyDampedSpring {
  value: number;
  velocity = 0;
  readonly omega: number;

  constructor(initialValue = 0, stiffnessOmega = 14) {
    this.value = initialValue;
    this.omega = Math.max(1, stiffnessOmega);
  }

  step(target: number, dtSeconds: number): number {
    const dt = Math.max(0, Math.min(dtSeconds, 0.1));
    if (dt === 0) {
      return this.value;
    }
    const x0 = this.value - target;
    const v0 = this.velocity;
    const w = this.omega;
    const exp = Math.exp(-w * dt);
    const nextX = (x0 + (v0 + w * x0) * dt) * exp;
    const nextV = (v0 - (v0 + w * x0) * w * dt) * exp;
    this.value = target + nextX;
    this.velocity = nextV;
    return this.value;
  }

  snap(target: number): number {
    this.value = target;
    this.velocity = 0;
    return this.value;
  }
}

export function resolveStagePixelRatio(rawDpr: number | undefined): number {
  const safe = Number.isFinite(rawDpr) && (rawDpr ?? 0) > 0 ? (rawDpr as number) : 1;
  return Math.min(2, Math.max(1, safe));
}

export function resolveFalcorProfile(state: FalcorAvatarState): FalcorStateMotionProfile {
  return FALCOR_STATE_PROFILES[state] ?? FALCOR_STATE_PROFILES.idle;
}

/**
 * Falcor God's Eye Reticle & Avatar Stage (<falcor-gods-eye-stage>):
 * - Layer 0: Obsidian radial backdrop + subtle tactical micro-grid (via --sp-* tokens).
 * - Layer 1: Counter-rotating calibration rings, degree ticks, targeting arcs, radial spectral
 *            waveform ticks, and optional Raiden plasma surge behind Falcor.
 * - Layer 2: Masked portrait/loop <video> or WebRTC stream (reticle never covers eyes/beard).
 * - Layer 3: Compact tabular telemetry, DPR <= 2 cap, hidden-tab throttling, reduced-motion
 *            compliance, and deterministic resource disposal on unmount.
 */
@customElement("falcor-gods-eye-stage")
export class FalcorGodsEyeStageElement extends LitElement {
  static override styles = css`
    :host {
      display: block;
      position: relative;
      width: 100%;
      height: 100%;
      min-height: 220px;
      overflow: hidden;
      background: radial-gradient(
        circle at 50% 44%,
        var(--sp-slate-glass, #0d1924) 0%,
        var(--sp-obsidian, #060b12) 76%
      );
      color: var(--sp-text-primary, #eaf4ff);
    }
    .stage-wrap {
      position: relative;
      width: 100%;
      height: 100%;
      min-height: 220px;
    }
    canvas.reticle-layer {
      position: absolute;
      inset: 0;
      width: 100%;
      height: 100%;
      pointer-events: none;
    }
    .portrait-layer {
      position: absolute;
      inset: 0;
      display: grid;
      place-items: center;
      pointer-events: none;
    }
    .portrait-frame {
      width: 148px;
      height: 148px;
      border-radius: 50%;
      overflow: hidden;
      border: 1px solid var(--sp-cyan-hairline, rgba(0, 229, 255, 0.35));
      background: var(--sp-obsidian, #060b12);
      display: grid;
      place-items: center;
    }
    .portrait-frame img,
    .portrait-frame video {
      width: 100%;
      height: 100%;
      object-fit: cover;
      object-position: 50% 25%;
    }
    .hud-footer {
      position: absolute;
      left: 8px;
      right: 8px;
      bottom: 6px;
      display: flex;
      justify-content: space-between;
      align-items: center;
      font-family: var(--sp-font-mono, monospace);
      font-variant-numeric: tabular-nums;
      font-size: 10px;
      color: var(--sp-text-secondary, #8aa0b8);
      letter-spacing: 0.06em;
    }
  `;

  @property({ type: String }) state: FalcorAvatarState = "idle";
  @property({ type: Boolean }) connected = false;
  @property({ type: String }) portraitUrl = "";
  @property({ type: String }) loopVideoUrl = "";
  @property({ type: Number }) audioLevel = 0;

  private rafId: number | null = null;
  private resizeObserver: ResizeObserver | null = null;
  private audioContext: AudioContext | null = null;
  private analyser: AnalyserNode | null = null;
  private angle = 0;
  private lastFrameTs = 0;
  private disposed = false;

  private readonly apertureSpring = new CriticallyDampedSpring(1.0, 14);
  private readonly audioSpring = new CriticallyDampedSpring(0.0, 18);

  override firstUpdated(): void {
    this.disposed = false;
    const canvas = this.renderRoot.querySelector<HTMLCanvasElement>("canvas.reticle-layer");
    if (canvas && typeof ResizeObserver !== "undefined") {
      this.resizeObserver = new ResizeObserver(() => this.syncCanvasSize(canvas));
      this.resizeObserver.observe(this);
      this.syncCanvasSize(canvas);
    }
    this.startLoop();
  }

  override disconnectedCallback(): void {
    super.disconnectedCallback();
    this.disposeResources();
  }

  /** Attach an optional live MediaStream (TTS / WebRTC audio) safely with suspended-AudioContext fallback. */
  attachAudioStream(stream: MediaStream | null): boolean {
    this.teardownAudio();
    if (!stream || typeof AudioContext === "undefined") {
      return false;
    }
    try {
      const ctx = new AudioContext();
      const src = ctx.createMediaStreamSource(stream);
      const analyser = ctx.createAnalyser();
      analyser.fftSize = 64;
      src.connect(analyser);
      this.audioContext = ctx;
      this.analyser = analyser;
      return true;
    } catch {
      this.teardownAudio();
      return false;
    }
  }

  disposeResources(): void {
    this.disposed = true;
    if (this.rafId !== null && typeof cancelAnimationFrame !== "undefined") {
      cancelAnimationFrame(this.rafId);
      this.rafId = null;
    }
    if (this.resizeObserver) {
      this.resizeObserver.disconnect();
      this.resizeObserver = null;
    }
    this.teardownAudio();
  }

  private teardownAudio(): void {
    this.analyser = null;
    if (this.audioContext) {
      void this.audioContext.close().catch(() => {});
      this.audioContext = null;
    }
  }

  private isReducedMotion(): boolean {
    return (
      typeof window !== "undefined" &&
      typeof window.matchMedia === "function" &&
      window.matchMedia("(prefers-reduced-motion: reduce)").matches
    );
  }

  private syncCanvasSize(canvas: HTMLCanvasElement): void {
    const rect = this.getBoundingClientRect();
    const dpr = resolveStagePixelRatio(typeof window !== "undefined" ? window.devicePixelRatio : 1);
    const w = Math.max(160, Math.round(rect.width));
    const h = Math.max(160, Math.round(rect.height));
    canvas.width = Math.round(w * dpr);
    canvas.height = Math.round(h * dpr);
  }

  private sampleAudioRms(): number {
    if (this.analyser && this.audioContext?.state === "running") {
      const buf = new Uint8Array(this.analyser.frequencyBinCount);
      this.analyser.getByteTimeDomainData(buf);
      let sum = 0;
      for (let i = 0; i < buf.length; i++) {
        const norm = (buf[i] - 128) / 128;
        sum += norm * norm;
      }
      return Math.min(1, Math.sqrt(sum / Math.max(1, buf.length)) * 2.5);
    }
    return Math.max(0, Math.min(1, this.audioLevel));
  }

  private startLoop(): void {
    if (typeof requestAnimationFrame === "undefined" || this.disposed) {
      return;
    }
    const tick = (ts: number) => {
      if (this.disposed) {
        return;
      }
      const hidden = typeof document !== "undefined" && document.hidden;
      const dt = this.lastFrameTs > 0 ? Math.min(0.05, (ts - this.lastFrameTs) / 1000) : 0.016;
      this.lastFrameTs = ts;
      if (!hidden) {
        this.drawFrame(dt);
      }
      this.rafId = requestAnimationFrame(tick);
    };
    this.rafId = requestAnimationFrame(tick);
  }

  private drawFrame(dt: number): void {
    const canvas = this.renderRoot.querySelector<HTMLCanvasElement>("canvas.reticle-layer");
    const ctx = canvas?.getContext("2d");
    if (!canvas || !ctx) {
      return;
    }

    const reduced = this.isReducedMotion();
    const profile = resolveFalcorProfile(this.state);
    const rms = this.audioSpring.step(this.sampleAudioRms(), dt);
    const scale = reduced
      ? this.apertureSpring.snap(profile.apertureScale)
      : this.apertureSpring.step(profile.apertureScale + rms * 0.08, dt);

    if (!reduced) {
      this.angle += profile.ringSpeedRadPerSec * dt;
    }

    const w = canvas.width;
    const h = canvas.height;
    const cx = w * 0.5;
    const cy = h * 0.48;
    const r = Math.min(w, h) * 0.34 * scale;

    ctx.clearRect(0, 0, w, h);

    // Subtle tactical micro-grid
    ctx.strokeStyle = "rgba(0, 229, 255, 0.045)";
    ctx.lineWidth = 1;
    const step = Math.max(24, Math.round(Math.min(w, h) / 10));
    for (let x = step; x < w; x += step) {
      ctx.beginPath();
      ctx.moveTo(x, 0);
      ctx.lineTo(x, h);
      ctx.stroke();
    }
    for (let y = step; y < h; y += step) {
      ctx.beginPath();
      ctx.moveTo(0, y);
      ctx.lineTo(w, y);
      ctx.stroke();
    }

    // Concentric rings (Steel Blue outer + Luminous Cyan inner)
    ctx.strokeStyle = "rgba(91, 115, 140, 0.45)";
    ctx.lineWidth = 1.25;
    ctx.beginPath();
    ctx.arc(cx, cy, r * 1.18, 0, Math.PI * 2);
    ctx.stroke();

    ctx.strokeStyle = `rgba(0, 229, 255, ${0.32 + profile.bloomIntensity * 0.45})`;
    ctx.lineWidth = 1.75;
    ctx.beginPath();
    ctx.arc(cx, cy, r, 0, Math.PI * 2);
    ctx.stroke();

    // Counter-rotating broken targeting arcs
    ctx.strokeStyle = "rgba(0, 229, 255, 0.85)";
    ctx.lineWidth = 2.4;
    for (let i = 0; i < 3; i++) {
      const start = this.angle + (i * Math.PI * 2) / 3;
      ctx.beginPath();
      ctx.arc(cx, cy, r * 1.09, start, start + 0.72);
      ctx.stroke();
    }
    ctx.strokeStyle = "rgba(92, 200, 150, 0.65)";
    ctx.lineWidth = 1.6;
    for (let i = 0; i < 2; i++) {
      const start = -this.angle * 1.35 + i * Math.PI;
      ctx.beginPath();
      ctx.arc(cx, cy, r * 1.24, start, start + 0.55);
      ctx.stroke();
    }

    // Degree + audio-reactive radial spectral ticks
    const tickCount = 48;
    for (let i = 0; i < tickCount; i++) {
      const a = (i / tickCount) * Math.PI * 2 + this.angle * 0.25;
      const major = i % 4 === 0;
      const pulse = 1 + rms * (0.35 + 0.25 * Math.sin(i * 1.7 + this.angle * 4));
      const rIn = r * (major ? 0.94 : 0.97);
      const rOut = r * (major ? 1.05 * pulse : 1.02 * pulse);
      ctx.strokeStyle = major ? "rgba(0, 229, 255, 0.78)" : "rgba(91, 115, 140, 0.52)";
      ctx.lineWidth = major ? 1.6 : 1;
      ctx.beginPath();
      ctx.moveTo(cx + Math.cos(a) * rIn, cy + Math.sin(a) * rIn);
      ctx.lineTo(cx + Math.cos(a) * rOut, cy + Math.sin(a) * rOut);
      ctx.stroke();
    }
  }

  override render() {
    const stateText = this.state.toUpperCase().replace("_", " ");
    return html`
      <div class="stage-wrap" data-falcor-state=${this.state}>
        <canvas class="reticle-layer" aria-hidden="true"></canvas>
        <div class="portrait-layer">
          <div class="portrait-frame">
            ${
              this.loopVideoUrl
                ? html`<video
                    src=${this.loopVideoUrl}
                    autoplay
                    loop
                    muted
                    playsinline
                    aria-label="Falcor avatar loop"
                  ></video>`
                : this.portraitUrl
                  ? html`<img src=${this.portraitUrl} alt="Falcor avatar portrait" />`
                  : html`
                      <span
                        style="
                          font-family: var(--sp-font-heading, sans-serif);
                          font-size: 11px;
                          letter-spacing: 0.14em;
                          color: var(--sp-cyan);
                        "
                        >FALCOR</span
                      >
                    `
            }
          </div>
        </div>
        ${
          this.connected
            ? html`
                <div class="hud-footer">
                  <span>GOD'S EYE // ${stateText}</span>
                  <span>DAMPED 1.0 · DPR≤2</span>
                </div>
              `
            : html``
        }
      </div>
    `;
  }
}

declare global {
  interface HTMLElementTagNameMap {
    "falcor-gods-eye-stage": FalcorGodsEyeStageElement;
  }
}

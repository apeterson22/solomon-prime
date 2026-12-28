import { LitElement, css, html } from "lit";
import { customElement, property, state } from "lit/decorators.js";

export interface TelemetryPoint {
  tsMs: number;
  cpuPct: number;
  ramPct: number;
  tempC: number;
  latencyMs: number;
}

/**
 * High-frequency pure Canvas 2D streaming telemetry chart (CPU / RAM / Thermal / Latency).
 * Zero animation lag, dpr <= 2 cap, ResizeObserver cleanup, and interactive tabular crosshair readout.
 */
@customElement("sp-telemetry-stream-chart")
export class SpTelemetryStreamChart extends LitElement {
  static styles = css`
    :host {
      display: block;
    }
    .stream-wrap {
      border: var(--sp-border-hairline, 1px solid rgba(91, 115, 140, 0.34));
      border-top-color: var(--sp-border-top-catch, rgba(0, 229, 255, 0.36));
      border-radius: var(--sp-radius-sharp, 2px);
      background: var(--sp-slate-glass-card, rgba(13, 25, 36, 0.78));
      padding: 14px 16px;
    }
    .stream-head {
      display: flex;
      justify-content: space-between;
      align-items: center;
      gap: 10px;
      margin-bottom: 10px;
    }
    .stream-title {
      font-family: var(--sp-font-heading, sans-serif);
      font-weight: 600;
      font-size: 13px;
      text-transform: uppercase;
      letter-spacing: 0.08em;
      color: var(--sp-cyan, #00e5ff);
    }
    .stream-readout {
      display: flex;
      flex-wrap: wrap;
      gap: 12px;
      font-family: var(--sp-font-mono, monospace);
      font-variant-numeric: tabular-nums;
      font-size: 11px;
      color: var(--sp-text-primary, #e6f1ff);
    }
    canvas {
      display: block;
      width: 100%;
      height: 128px;
      background: var(--sp-obsidian, #060b12);
      border: 1px solid var(--sp-steel-hairline, rgba(91, 115, 140, 0.28));
      border-radius: 2px;
      cursor: crosshair;
    }
  `;

  @property({ type: Array })
  points: TelemetryPoint[] = [];

  @state()
  private hoverIdx: number | null = null;

  private resizeObserver: ResizeObserver | null = null;

  connectedCallback(): void {
    super.connectedCallback();
    if (typeof ResizeObserver !== "undefined") {
      this.resizeObserver = new ResizeObserver(() => this.draw());
    }
  }

  disconnectedCallback(): void {
    this.resizeObserver?.disconnect();
    this.resizeObserver = null;
    super.disconnectedCallback();
  }

  protected updated(): void {
    const canvas = this.renderRoot.querySelector("canvas");
    if (canvas && this.resizeObserver) {
      this.resizeObserver.observe(canvas);
    }
    this.draw();
  }

  private handlePointerMove(e: PointerEvent): void {
    const canvas = e.currentTarget as HTMLCanvasElement;
    if (!this.points.length) {
      this.hoverIdx = null;
      return;
    }
    const rect = canvas.getBoundingClientRect();
    const rel = Math.max(0, Math.min(1, (e.clientX - rect.left) / Math.max(1, rect.width)));
    this.hoverIdx = Math.round(rel * (this.points.length - 1));
  }

  private handlePointerLeave(): void {
    this.hoverIdx = null;
  }

  private draw(): void {
    const canvas = this.renderRoot.querySelector("canvas");
    if (!canvas) {
      return;
    }
    const ctx = canvas.getContext("2d");
    if (!ctx) {
      return;
    }
    const dpr = Math.min(2, typeof window !== "undefined" ? window.devicePixelRatio || 1 : 1);
    const w = Math.max(260, canvas.clientWidth || 520);
    const h = 128;
    if (canvas.width !== Math.round(w * dpr) || canvas.height !== Math.round(h * dpr)) {
      canvas.width = Math.round(w * dpr);
      canvas.height = Math.round(h * dpr);
    }
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.fillStyle = "#060B12";
    ctx.fillRect(0, 0, w, h);

    // Horizontal hairline gridlines
    ctx.strokeStyle = "rgba(91, 115, 140, 0.22)";
    ctx.lineWidth = 1;
    for (let i = 1; i <= 3; i++) {
      const y = Math.round((h / 4) * i) + 0.5;
      ctx.beginPath();
      ctx.moveTo(0, y);
      ctx.lineTo(w, y);
      ctx.stroke();
    }

    if (this.points.length < 2) {
      return;
    }

    const drawSeries = (getter: (p: TelemetryPoint) => number, maxVal: number, color: string) => {
      ctx.beginPath();
      this.points.forEach((pt, idx) => {
        const x = (idx / (this.points.length - 1)) * w;
        const norm = Math.max(0, Math.min(1, getter(pt) / Math.max(1, maxVal)));
        const y = h - 6 - norm * (h - 12);
        if (idx === 0) {
          ctx.moveTo(x, y);
        } else {
          ctx.lineTo(x, y);
        }
      });
      ctx.strokeStyle = color;
      ctx.lineWidth = 1.4;
      ctx.stroke();
    };

    drawSeries((p) => p.cpuPct, 100, "#00E5FF");
    drawSeries((p) => p.ramPct, 100, "#5CC896");
    drawSeries((p) => p.tempC, 100, "#FFB020");

    if (this.hoverIdx != null && this.hoverIdx >= 0 && this.hoverIdx < this.points.length) {
      const cx = (this.hoverIdx / (this.points.length - 1)) * w;
      ctx.strokeStyle = "rgba(0, 229, 255, 0.6)";
      ctx.lineWidth = 1;
      ctx.beginPath();
      ctx.moveTo(cx, 0);
      ctx.lineTo(cx, h);
      ctx.stroke();
    }
  }

  render() {
    const active =
      this.hoverIdx != null && this.points[this.hoverIdx]
        ? this.points[this.hoverIdx]
        : this.points[this.points.length - 1];

    return html`
      <div class="stream-wrap">
        <div class="stream-head">
          <div class="stream-title">STREAMING TELEMETRY // CPU · RAM · THERMAL · LATENCY</div>
          <div class="stream-readout">
            ${
              active
                ? html`
                    <span style="color: var(--sp-cyan);">CPU ${active.cpuPct.toFixed(0)}%</span>
                    <span style="color: var(--sp-status-mint);">RAM ${active.ramPct.toFixed(0)}%</span>
                    <span style="color: var(--sp-status-warn);">TEMP ${active.tempC.toFixed(0)}C</span>
                    <span style="color: var(--sp-text-secondary);">LAT ${active.latencyMs.toFixed(0)}ms</span>
                  `
                : html`
                    <span style="color: var(--sp-text-secondary)">AWAITING STREAM SAMPLES</span>
                  `
            }
          </div>
        </div>
        <canvas
          aria-label="Streaming telemetry chart"
          @pointermove=${(e: PointerEvent) => this.handlePointerMove(e)}
          @pointerleave=${() => this.handlePointerLeave()}
        ></canvas>
      </div>
    `;
  }
}

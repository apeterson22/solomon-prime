import { LitElement, css, html } from "lit";
import { customElement, property } from "lit/decorators.js";

export interface RfSpectrumSample {
  time_utc: string;
  model: string;
  freq_mhz: number | null;
  modulation?: string;
  rssi_db: number | null;
  snr_db?: number | null;
}

export interface RfMonitorStatusModel {
  readinessState: "ready" | "binary_missing" | "hardware_missing" | "permission_denied" | "standby";
  detail: string;
  rtl433Installed: boolean;
  rtlsdrUsbPresent: boolean;
  servicePermissionsOk: boolean;
  centerFreqMhz: number;
  spanMhz: number;
  samples: RfSpectrumSample[];
}

export interface RfSpectrumBin {
  freqMhz: number;
  powerDb: number;
}

/**
 * Pure computation helper: converts ONLY real observed RF samples into spectrum bins.
 * Never fabricates synthetic noise peaks when no capture is active (returns empty array).
 */
export function buildRfSpectrumBins(
  samples: RfSpectrumSample[],
  centerFreqMhz: number,
  spanMhz: number,
  binCount = 48,
): RfSpectrumBin[] {
  const valid = samples.filter((s) => s.freq_mhz != null && s.rssi_db != null);
  if (valid.length === 0) {
    return [];
  }
  const minFreq = centerFreqMhz - spanMhz / 2;
  const step = spanMhz / Math.max(1, binCount);
  const floorDb = -95;
  const bins: RfSpectrumBin[] = Array.from({ length: binCount }, (_, idx) => ({
    freqMhz: Number((minFreq + (idx + 0.5) * step).toFixed(3)),
    powerDb: floorDb,
  }));

  for (const sample of valid) {
    const f = sample.freq_mhz!;
    const rssi = Math.max(floorDb, Math.min(0, sample.rssi_db!));
    const idx = Math.floor(((f - minFreq) / Math.max(0.001, spanMhz)) * binCount);
    if (idx >= 0 && idx < binCount) {
      bins[idx].powerDb = Math.max(bins[idx].powerDb, rssi);
    }
  }
  return bins;
}

/**
 * Crisp 60fps Canvas 2D RF Spectrum + Waterfall panel styled in @tactical_cyan_hud.
 * Shows an honest standby screen ("No RTL-SDR capture active") when zero real samples exist.
 */
@customElement("sp-rf-spectrum-panel")
export class SpRfSpectrumPanel extends LitElement {
  static styles = css`
    :host {
      display: block;
    }
    .rf-wrap {
      border: var(--sp-border-hairline, 1px solid rgba(91, 115, 140, 0.34));
      border-top-color: var(--sp-border-top-catch, rgba(0, 229, 255, 0.36));
      border-radius: var(--sp-radius-sharp, 2px);
      background: var(--sp-slate-glass-card, rgba(13, 25, 36, 0.78));
      padding: 16px;
    }
    .rf-head {
      display: flex;
      justify-content: space-between;
      align-items: center;
      gap: 12px;
      margin-bottom: 12px;
    }
    .rf-title {
      font-family: var(--sp-font-heading, sans-serif);
      font-weight: 600;
      font-size: 14px;
      text-transform: uppercase;
      letter-spacing: 0.08em;
      color: var(--sp-cyan, #00e5ff);
    }
    .rf-meta {
      font-family: var(--sp-font-mono, monospace);
      font-variant-numeric: tabular-nums;
      font-size: 11px;
      color: var(--sp-text-secondary, #9bb2c9);
    }
    .rf-stage {
      position: relative;
      height: 196px;
      border: 1px solid var(--sp-steel-hairline, rgba(91, 115, 140, 0.28));
      border-radius: 2px;
      background: var(--sp-obsidian, #060b12);
      overflow: hidden;
    }
    canvas {
      display: block;
      width: 100%;
      height: 100%;
    }
    .rf-standby {
      position: absolute;
      inset: 0;
      display: grid;
      place-items: center;
      text-align: center;
      padding: 16px;
      pointer-events: none;
    }
    .rf-standby-title {
      font-family: var(--sp-font-heading, sans-serif);
      font-weight: 600;
      font-size: 13px;
      letter-spacing: 0.08em;
      text-transform: uppercase;
      color: var(--sp-text-primary, #e6f1ff);
    }
    .rf-standby-sub {
      font-family: var(--sp-font-mono, monospace);
      font-size: 11px;
      color: var(--sp-text-secondary, #9bb2c9);
      margin-top: 4px;
    }
    .rf-footer {
      display: flex;
      flex-wrap: wrap;
      justify-content: space-between;
      align-items: center;
      gap: 10px;
      margin-top: 10px;
      font-family: var(--sp-font-mono, monospace);
      font-variant-numeric: tabular-nums;
      font-size: 11px;
      color: var(--sp-text-secondary, #9bb2c9);
    }
    .rf-btn {
      border: 1px solid var(--sp-cyan, #00e5ff);
      border-radius: 2px;
      background: var(--sp-cyan-subtle, rgba(0, 229, 255, 0.1));
      color: var(--sp-cyan, #00e5ff);
      font-family: var(--sp-font-heading, sans-serif);
      font-weight: 600;
      text-transform: uppercase;
      letter-spacing: 0.06em;
      padding: 6px 12px;
      cursor: pointer;
    }
  `;

  @property({ type: Object })
  status: RfMonitorStatusModel = {
    readinessState: "standby",
    detail: "No RTL-SDR capture active",
    rtl433Installed: false,
    rtlsdrUsbPresent: false,
    servicePermissionsOk: false,
    centerFreqMhz: 433.92,
    spanMhz: 2.0,
    samples: [],
  };

  private waterfallRows: RfSpectrumBin[][] = [];
  private resizeObserver: ResizeObserver | null = null;

  connectedCallback(): void {
    super.connectedCallback();
    if (typeof ResizeObserver !== "undefined") {
      this.resizeObserver = new ResizeObserver(() => this.drawSpectrum());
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
    this.drawSpectrum();
  }

  private drawSpectrum(): void {
    const canvas = this.renderRoot.querySelector("canvas");
    if (!canvas) {
      return;
    }
    const ctx = canvas.getContext("2d");
    if (!ctx) {
      return;
    }
    const dpr = Math.min(2, typeof window !== "undefined" ? window.devicePixelRatio || 1 : 1);
    const width = Math.max(300, canvas.clientWidth || 600);
    const height = Math.max(160, canvas.clientHeight || 196);
    if (canvas.width !== Math.round(width * dpr) || canvas.height !== Math.round(height * dpr)) {
      canvas.width = Math.round(width * dpr);
      canvas.height = Math.round(height * dpr);
    }
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);

    // Obsidian base + spectrum / waterfall split
    ctx.fillStyle = "#060B12";
    ctx.fillRect(0, 0, width, height);

    const specH = Math.floor(height * 0.58);
    const wfTop = specH + 4;
    const wfH = height - wfTop;

    // Hairline dBm / frequency gridlines (#5B738C muted)
    ctx.strokeStyle = "rgba(91, 115, 140, 0.24)";
    ctx.lineWidth = 1;
    for (let i = 1; i <= 3; i++) {
      const y = Math.round((specH / 4) * i) + 0.5;
      ctx.beginPath();
      ctx.moveTo(0, y);
      ctx.lineTo(width, y);
      ctx.stroke();
    }
    for (let i = 1; i < 6; i++) {
      const x = Math.round((width / 6) * i) + 0.5;
      ctx.beginPath();
      ctx.moveTo(x, 0);
      ctx.lineTo(x, specH);
      ctx.stroke();
    }

    const bins = buildRfSpectrumBins(
      this.status.samples,
      this.status.centerFreqMhz,
      this.status.spanMhz,
    );
    if (bins.length === 0) {
      return;
    }

    // Push real observed snapshot row into waterfall ring buffer
    this.waterfallRows.unshift(bins);
    if (this.waterfallRows.length > 24) {
      this.waterfallRows.pop();
    }

    // Spectrum fill gradient (#00E5FF peak -> #0D1924 floor)
    const grad = ctx.createLinearGradient(0, 0, 0, specH);
    grad.addColorStop(0, "rgba(0, 229, 255, 0.45)");
    grad.addColorStop(1, "rgba(13, 25, 36, 0.15)");

    ctx.beginPath();
    ctx.moveTo(0, specH);
    bins.forEach((bin, idx) => {
      const x = (idx / Math.max(1, bins.length - 1)) * width;
      const norm = Math.max(0, Math.min(1, (bin.powerDb + 95) / 95));
      const y = specH - norm * (specH - 12);
      ctx.lineTo(x, y);
    });
    ctx.lineTo(width, specH);
    ctx.closePath();
    ctx.fillStyle = grad;
    ctx.fill();

    // Crisp luminous cyan hairline peak stroke
    ctx.beginPath();
    bins.forEach((bin, idx) => {
      const x = (idx / Math.max(1, bins.length - 1)) * width;
      const norm = Math.max(0, Math.min(1, (bin.powerDb + 95) / 95));
      const y = specH - norm * (specH - 12);
      if (idx === 0) {
        ctx.moveTo(x, y);
      } else {
        ctx.lineTo(x, y);
      }
    });
    ctx.strokeStyle = "#00E5FF";
    ctx.lineWidth = 1.5;
    ctx.stroke();

    // Waterfall rows (cyan intensity proportional to real observed dBm)
    const rowH = Math.max(2, wfH / 24);
    const colW = width / bins.length;
    this.waterfallRows.forEach((row, rIdx) => {
      const y = wfTop + rIdx * rowH;
      row.forEach((bin, cIdx) => {
        const norm = Math.max(0, Math.min(1, (bin.powerDb + 95) / 95));
        ctx.fillStyle = `rgba(0, 229, 255, ${(0.06 + norm * 0.78).toFixed(2)})`;
        ctx.fillRect(cIdx * colW, y, Math.ceil(colW), Math.ceil(rowH));
      });
    });
  }

  private handleRequestScan(): void {
    this.dispatchEvent(new CustomEvent("rf-request-scan", { bubbles: true, composed: true }));
  }

  render() {
    const hasSamples = this.status.samples.length > 0;
    return html`
      <div class="rf-wrap" data-rf-state=${hasSamples ? "active" : "empty"}>
        <div class="rf-head">
          <div class="rf-title">RF SPECTRUM &amp; WATERFALL // ${this.status.centerFreqMhz.toFixed(2)} MHz</div>
          <div class="rf-meta">
            STATE: ${this.status.readinessState.toUpperCase()} | SAMPLES: ${this.status.samples.length}
          </div>
        </div>
        <div class="rf-stage">
          <canvas aria-label="RF spectrum and waterfall plot"></canvas>
          ${
            hasSamples
              ? ""
              : html`
                  <div class="rf-standby">
                    <div>
                      <div class="rf-standby-title">No RTL-SDR capture active</div>
                      <div class="rf-standby-sub">${this.status.detail}</div>
                    </div>
                  </div>
                `
          }
        </div>
        <div class="rf-footer">
          <span>
            rtl_433: ${this.status.rtl433Installed ? "OK" : "MISSING"} |
            USB: ${this.status.rtlsdrUsbPresent ? "PRESENT" : "NONE"} |
            PERMS: ${this.status.servicePermissionsOk ? "OK" : "DENIED/NA"}
          </span>
          <button class="rf-btn" type="button" @click=${() => this.handleRequestScan()}>
            AUTHORIZED RF SCAN
          </button>
        </div>
      </div>
    `;
  }
}

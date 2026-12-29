import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { describe, expect, it, vi } from "vitest";
import { ActionModalController, executeJsonActionRequest } from "./action-modal.ts";
import { formatCoordinatorReadiness } from "./coordinator-handoff-panel.ts";
import {
  CriticallyDampedSpring,
  resolveFalcorProfile,
  resolveStagePixelRatio,
} from "./falcor-gods-eye-stage.ts";
import { isFalcorStageRegistered } from "./falcor-stage-slot.ts";
import { computeTopologyLayout } from "./fleet-topology-graph.ts";
import { KioskDisplayController } from "./kiosk-controller.ts";
import { buildRfSpectrumBins } from "./rf-spectrum-panel.ts";
import { computeVramPercent, formatNullableMetric } from "./ted-gauges.ts";

const UI_ROOT = resolve(import.meta.dirname, "../../..");

describe("HUD Design System Token & Guardrail Audit", () => {
  const tokensCss = readFileSync(resolve(UI_ROOT, "src/styles/design-tokens.css"), "utf8");
  const baseCss = readFileSync(resolve(UI_ROOT, "src/styles/base.css"), "utf8");
  const chromeCss = readFileSync(resolve(UI_ROOT, "src/styles/hud-chrome.css"), "utf8");

  it("uses @tactical_cyan_hud tokens with zero legacy red/flat-gray hex leftovers or elastic bounce", () => {
    expect(tokensCss).toContain("--sp-obsidian: #060b12");
    expect(tokensCss).toContain("--sp-slate-glass: #0d1924");
    expect(tokensCss).toContain("--sp-cyan: #00e5ff");
    expect(tokensCss).toContain("--sp-steel-blue: #5b738c");
    expect(tokensCss).toContain("--sp-status-mint: #5cc896");
    expect(tokensCss).toContain("--sp-radius-sharp: 2px");
    expect(tokensCss).toContain("--sp-touch-min: 44px");
    expect(tokensCss).toContain("--sp-oled-shift-x:");

    // Eliminate legacy red accent and flat gray in base.css
    expect(baseCss.toLowerCase()).not.toContain("#ff5c5c");
    expect(baseCss.toLowerCase()).not.toContain("#12141a");
    expect(baseCss).not.toContain("9999px");
    expect(baseCss).not.toContain("1.56"); // No elastic bounce cubic-bezier overshoot
    expect(baseCss).toContain("prefers-reduced-motion: reduce");
  });

  it("enforces GPU glassmorphism guardrail: @supports + -webkit-backdrop-filter on <= 3 layers and never animated", () => {
    expect(chromeCss).toContain(
      "@supports ((backdrop-filter: blur(1px)) or (-webkit-backdrop-filter: blur(1px)))",
    );
    expect(chromeCss).toContain("-webkit-backdrop-filter: blur(var(--sp-glass-blur))");
    const blurMatches = chromeCss.match(/(?<!-webkit-)backdrop-filter:\s*blur\(/g) ?? [];
    expect(blurMatches.length).toBeGreaterThanOrEqual(1);
    expect(blurMatches.length).toBeLessThanOrEqual(3);
    expect(chromeCss).not.toMatch(/transition:[^;]*backdrop-filter/);
    expect(chromeCss).toContain(".sp-ticks::before");
    expect(chromeCss).toContain("min-height: var(--sp-touch-min)");
    expect(chromeCss).toContain("@media (max-width: 600px)");
  });

  it("keeps FalcorStageContract decoupled from Copilot shader internals", () => {
    const slotSrc = readFileSync(resolve(UI_ROOT, "src/ui/hud/falcor-stage-slot.ts"), "utf8");
    expect(slotSrc).not.toContain("reticle-shaders");
    expect(slotSrc).not.toContain("spring-physics");
    expect(isFalcorStageRegistered("nonexistent-stage-tag")).toBe(false);
  });
});

describe("Fixed Silent-Close Action Modal Controller", () => {
  it("rejects empty review notes inline without calling backend", async () => {
    const ctrl = new ActionModalController(true);
    ctrl.openModal();
    const executor = vi.fn();
    const ok = await ctrl.confirm(executor);
    expect(ok).toBe(false);
    expect(executor).not.toHaveBeenCalled();
    expect(ctrl.state.open).toBe(true);
    expect(ctrl.state.errorStatus).toBe(400);
    expect(ctrl.state.errorSeverity).toBe("warn");
    expect(ctrl.state.errorMessage).toContain("REVIEW_NOTE_REQUIRED");
  });

  it("keeps modal open and surfaces 4xx/5xx HTTP status + detail on backend error (no silent close)", async () => {
    const ctrl = new ActionModalController(true);
    ctrl.openModal();
    ctrl.setReviewNote("Authorized isolated 433MHz RF check");

    const fakeFetch403 = vi.fn(
      async () =>
        new Response(
          JSON.stringify({
            ok: false,
            error_code: "rf_scope_denied",
            detail: "Missing rf.scan scope",
          }),
          { status: 403, headers: { "Content-Type": "application/json" } },
        ),
    ) as unknown as typeof fetch;

    const ok403 = await ctrl.confirm((note) =>
      executeJsonActionRequest("/v1/rf/scan", { review_note: note }, {}, fakeFetch403),
    );
    expect(ok403).toBe(false);
    expect(ctrl.state.open).toBe(true);
    expect(ctrl.state.submitting).toBe(false);
    expect(ctrl.state.errorStatus).toBe(403);
    expect(ctrl.state.errorSeverity).toBe("warn");
    expect(ctrl.state.errorMessage).toContain("HTTP 403");
    expect(ctrl.state.errorMessage).toContain("rf_scope_denied");

    const fakeFetch503 = vi.fn(
      async () =>
        new Response(
          JSON.stringify({
            ok: false,
            error_code: "rtlsdr_hardware_missing",
            detail: "No USB dongle",
          }),
          { status: 503, headers: { "Content-Type": "application/json" } },
        ),
    ) as unknown as typeof fetch;

    const ok503 = await ctrl.confirm((note) =>
      executeJsonActionRequest("/v1/rf/scan", { review_note: note }, {}, fakeFetch503),
    );
    expect(ok503).toBe(false);
    expect(ctrl.state.open).toBe(true);
    expect(ctrl.state.errorStatus).toBe(503);
    expect(ctrl.state.errorSeverity).toBe("error");
    expect(ctrl.state.errorMessage).toContain("HTTP 503");
  });

  it("prevents double-submit, awaits 2xx response, refreshes backing data, and then closes cleanly", async () => {
    const ctrl = new ActionModalController(true);
    ctrl.openModal();
    ctrl.setReviewNote("Verified scan request");

    let resolveReq!: (v: { ok: boolean; status: number }) => void;
    const executor = vi.fn(
      () =>
        new Promise<{ ok: boolean; status: number }>((res) => {
          resolveReq = res;
        }),
    );
    const refresh = vi.fn();

    const first = ctrl.confirm(executor, refresh);
    expect(ctrl.state.submitting).toBe(true);
    // Second click while in-flight is ignored
    const second = await ctrl.confirm(executor, refresh);
    expect(second).toBe(false);
    expect(executor).toHaveBeenCalledTimes(1);

    resolveReq({ ok: true, status: 200 });
    expect(await first).toBe(true);
    expect(refresh).toHaveBeenCalledTimes(1);
    expect(ctrl.state.open).toBe(false);
    expect(ctrl.state.submitting).toBe(false);
  });
});

describe("RF Spectrum, T.E.D. Gauges, Fleet Topology & OLED Kiosk Controller", () => {
  it("renders empty RF standby with zero fabricated peaks and maps real RF samples accurately", () => {
    expect(buildRfSpectrumBins([], 433.92, 2.0)).toEqual([]);

    const bins = buildRfSpectrumBins(
      [{ time_utc: "2026-12-28T23:00:00Z", model: "Weather-1", freq_mhz: 433.92, rssi_db: -18.5 }],
      433.92,
      2.0,
      20,
    );
    expect(bins.length).toBe(20);
    const maxPower = Math.max(...bins.map((b) => b.powerDb));
    expect(maxPower).toBeCloseTo(-18.5, 1);
  });

  it("separates unknown T.E.D. metrics from zero and computes bounded VRAM percentages", () => {
    expect(formatNullableMetric(null, "Wh")).toBe("UNKNOWN");
    expect(formatNullableMetric(0, "Wh", 3)).toBe("0.000 Wh");
    expect(computeVramPercent(null, 8192)).toBeNull();
    expect(computeVramPercent(4096, 8192)).toBe(50);
  });

  it("computes deterministic layered Fleet/Agent topology coordinates", () => {
    const layout = computeTopologyLayout([
      { id: "c1", label: "Controller", kind: "controller", state: "online" },
      { id: "w1", label: "Worker 1", kind: "worker", state: "online" },
      { id: "e1", label: "Edge S6", kind: "edge", state: "degraded" },
      { id: "a1", label: "Agent", kind: "agent", state: "online" },
    ]);
    expect(layout).toHaveLength(4);
    const ctrl = layout.find((n) => n.id === "c1")!;
    const agent = layout.find((n) => n.id === "a1")!;
    expect(ctrl.y).toBeLessThan(agent.y);
  });

  it("toggles OLED Safe Mode pixel-shift, respects prefers-reduced-motion, and cleans up timers", () => {
    const attrs = new Map<string, string>();
    const vars = new Map<string, string>();
    const mockEl = {
      setAttribute: (k: string, v: string) => attrs.set(k, v),
      style: { setProperty: (k: string, v: string) => vars.set(k, v) },
    } as unknown as HTMLElement;

    const ctrl = new KioskDisplayController({
      targetEl: mockEl,
      reducedMotionFn: () => false,
      driftIntervalMs: 60_000,
    });
    ctrl.setProfile("amoled");
    expect(attrs.get("data-oled-safe")).toBe("true");
    expect(attrs.get("data-kiosk-profile")).toBe("amoled");
    ctrl.stepOledPixelShift();
    expect(vars.get("--sp-oled-shift-x")).toBe("2px");
    ctrl.stepOledPixelShift();
    expect(vars.get("--sp-oled-shift-x")).toBe("4px");
    expect(vars.get("--sp-oled-shift-y")).toBe("2px");
    ctrl.dispose();

    // Under prefers-reduced-motion, pixel shift stays cleanly pinned at 0px
    const reduced = new KioskDisplayController({
      targetEl: mockEl,
      reducedMotionFn: () => true,
    });
    reduced.setOledSafe(true);
    reduced.stepOledPixelShift();
    expect(vars.get("--sp-oled-shift-x")).toBe("0px");
    expect(vars.get("--sp-oled-shift-y")).toBe("0px");
    reduced.dispose();
  });
});

describe("Falcor God's Eye Stage Physics & Coordinator Handoff HUD", () => {
  it("converges critically damped spring monotonically with zero overshoot and caps DPR <= 2", () => {
    const spring = new CriticallyDampedSpring(0, 14);
    let prev = 0;
    for (let i = 0; i < 60; i++) {
      const next = spring.step(1.0, 0.016);
      expect(next).toBeGreaterThanOrEqual(prev - 1e-6);
      expect(next).toBeLessThanOrEqual(1.0001); // Zero elastic overshoot
      prev = next;
    }
    expect(spring.value).toBeGreaterThan(0.99);

    expect(resolveStagePixelRatio(3.5)).toBe(2);
    expect(resolveStagePixelRatio(1.5)).toBe(1.5);
    expect(resolveStagePixelRatio(0)).toBe(1);
    expect(resolveStagePixelRatio(undefined)).toBe(1);

    expect(resolveFalcorProfile("barge_in").ringSpeedRadPerSec).toBeGreaterThan(
      resolveFalcorProfile("idle").ringSpeedRadPerSec,
    );
    expect(resolveFalcorProfile("degraded_loop").plasmaArcIntensity).toBe(0);
  });

  it("formats coordinator readiness accurately and enforces token-only styling in coordinator panel", () => {
    const label = formatCoordinatorReadiness({
      mode: "SHADOW",
      authorityOwner: "external-lead",
      readyForTransfer: false,
      gatesPassed: 5,
      gatesTotal: 7,
      missingGates: ["T01_signed_in_chat", "reverse_transfer_rehearsed"],
      leases: [],
      providers: {
        localReady: true,
        localModels: ["qwen2.5-coder:14b"],
        freeCloudHealthyCount: 15,
        freeCloudSample: ["openrouter/free"],
        degradedModels: [],
        paidDispatchEnabled: false,
      },
    });
    expect(label).toBe("5/7 GATES (71%)");

    const panelSrc = readFileSync(
      resolve(UI_ROOT, "src/ui/hud/coordinator-handoff-panel.ts"),
      "utf8",
    );
    expect(panelSrc).toContain("PAID FALLBACK:");
    expect(panelSrc).toContain("var(--sp-cyan)");
    expect(panelSrc).not.toMatch(/#[0-9a-fA-F]{6}/); // Zero raw hex colors in panel markup
  });
});

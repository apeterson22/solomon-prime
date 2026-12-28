import { html, type TemplateResult } from "lit";

export type TopologyNodeKind = "controller" | "worker" | "edge" | "agent";
export type TopologyNodeState = "online" | "degraded" | "offline";

export interface TopologyNode {
  id: string;
  label: string;
  kind: TopologyNodeKind;
  state: TopologyNodeState;
  meta?: string;
}

export interface TopologyLink {
  from: string;
  to: string;
  active: boolean;
  label?: string;
}

export interface TopologyLayoutNode extends TopologyNode {
  x: number;
  y: number;
}

/** Deterministic layered layout: Controller top-center, Workers middle-left, Edge middle-right, Agents bottom. */
export function computeTopologyLayout(
  nodes: TopologyNode[],
  width = 640,
  height = 220,
): TopologyLayoutNode[] {
  const byKind: Record<TopologyNodeKind, TopologyNode[]> = {
    controller: [],
    worker: [],
    edge: [],
    agent: [],
  };
  for (const n of nodes) {
    byKind[n.kind].push(n);
  }
  const positioned: TopologyLayoutNode[] = [];

  const placeRow = (items: TopologyNode[], y: number, xStart: number, xEnd: number) => {
    items.forEach((item, idx) => {
      const frac = items.length === 1 ? 0.5 : idx / (items.length - 1);
      positioned.push({
        ...item,
        x: Math.round(xStart + frac * (xEnd - xStart)),
        y,
      });
    });
  };

  placeRow(byKind.controller, 42, width * 0.25, width * 0.75);
  placeRow(byKind.worker, 114, 72, width * 0.45);
  placeRow(byKind.edge, 114, width * 0.55, width - 72);
  placeRow(byKind.agent, height - 36, 90, width - 90);
  return positioned;
}

function colorForState(state: TopologyNodeState): string {
  if (state === "online") {
    return "var(--sp-status-mint)";
  }
  if (state === "degraded") {
    return "var(--sp-status-warn)";
  }
  return "var(--sp-steel-blue)";
}

export function renderFleetTopologyGraph(
  nodes: TopologyNode[],
  links: TopologyLink[],
): TemplateResult {
  const width = 640;
  const height = 220;
  const layout = computeTopologyLayout(nodes, width, height);
  const byId = new Map(layout.map((n) => [n.id, n]));

  return html`
    <section class="card sp-ticks" data-hud-module="fleet-topology">
      <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 10px;">
        <div class="card-title">FLEET &amp; AGENT TOPOLOGY // NODE-LINK ROUTING</div>
        <span class="mono" style="font-size: 11px; color: var(--sp-text-secondary);">
          NODES: ${nodes.length} | LINKS: ${links.length}
        </span>
      </div>
      <div
        style="border: 1px solid var(--sp-steel-hairline); border-radius: 2px; background: var(--sp-obsidian); overflow-x: auto;"
      >
        <svg
          viewBox="0 0 ${width} ${height}"
          style="display: block; width: 100%; min-width: 460px; height: 220px;"
          role="img"
          aria-label="Fleet and agent routing topology map"
        >
          ${links.map((link) => {
            const src = byId.get(link.from);
            const dst = byId.get(link.to);
            if (!src || !dst) {
              return "";
            }
            return html`
              <line
                x1=${src.x}
                y1=${src.y}
                x2=${dst.x}
                y2=${dst.y}
                stroke=${link.active ? "var(--sp-cyan)" : "var(--sp-steel-muted)"}
                stroke-width=${link.active ? "1.4" : "1"}
                class=${link.active ? "sp-topo-link--active" : ""}
              />
            `;
          })}
          ${layout.map((node) => {
            const stroke = colorForState(node.state);
            return html`
              <g transform="translate(${node.x}, ${node.y})">
                <rect
                  x="-54"
                  y="-16"
                  width="108"
                  height="32"
                  rx="2"
                  fill="var(--sp-slate-glass)"
                  stroke=${stroke}
                  stroke-width="1.25"
                />
                <circle cx="-42" cy="0" r="3" fill=${stroke} />
                <text
                  x="-33"
                  y="-1"
                  fill="var(--sp-text-primary)"
                  style="font-family: var(--sp-font-heading); font-size: 10px; font-weight: 600; letter-spacing: 0.06em;"
                >
                  ${node.label.toUpperCase().slice(0, 14)}
                </text>
                <text
                  x="-33"
                  y="10"
                  fill="var(--sp-text-secondary)"
                  style="font-family: var(--sp-font-mono); font-size: 9px;"
                >
                  ${(node.meta ?? node.kind).toUpperCase().slice(0, 14)}
                </text>
              </g>
            `;
          })}
        </svg>
      </div>
    </section>
  `;
}

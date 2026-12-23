(() => {
  const state = {
    view: "overview",
    snapshot: null,
    nav: [],
    projects: [],
    conversations: [],
    prefs: {
      theme: "command",
      panel_order: ["fleet-health", "gpu-workstation", "broker-jobs", "voice-quick", "media-cad"],
      hidden_panels: [],
      voice_preset: "solomon-default",
      hands_free_default: false,
    },
    filters: { agent: "", model: "", project_id: "", q: "" },
    voice: { muted: false, handsFree: false, active: false },
    kgNeighborsOnly: false,
    kgSelected: 0,
    camStream: null,
    geo: { angle: -0.54, tilt: 0.54, zoom: 1.0 },
    rover: { walls: [2,12,22,32,42,54,55,56,57,47,37,27,25,35,45,64,65,66,67,69,63], Q: [], cycles: 0, pos: 0, path: [0], timer: null },
  };

  const bc = typeof BroadcastChannel !== "undefined" ? new BroadcastChannel("solomon-command-deck") : null;
  const params = new URLSearchParams(window.location.search);
  const isMonitor2 = params.get("monitor") === "2";
  const $ = (id) => document.getElementById(id);
  const esc = (s) => String(s ?? "").replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));

  async function api(path, opts = {}) {
    const res = await fetch(path, { headers: { "Content-Type": "application/json", ...(opts.headers || {}) }, ...opts });
    if (!res.ok) throw new Error(`HTTP ${res.status}`);
    return res.json();
  }

  let cameraGeneration = 0, edge = null, cameraTimer, previewURL;
  function cameraBadges() {
    const cam = state.snapshot?.cameras || {};
    const names = (edge?.hosts || []).filter(h => h.cameras).map(h => h.host + " × " + h.cameras);
    const text = state.camStream ? "Browser preview active" : cam.capture_active ? "Controller capture active" :
      names.length ? names.join(" · ") : cam.available ? "Controller video nodes detected" : "No confirmed feed";
    for (const id of ["pill-camera","cam-indicator-pill","sp-cam"]) {
      const b = $(id); if (!b) continue;
      b.className = "pill " + (state.camStream || cam.capture_active ? "danger" : names.length || cam.available ? "ok" : "warn");
      b.textContent = "Camera · " + text;
    }
  }
  async function refreshEdge() {
    try {
      edge = await api("api/deck/edge", {cache:"no-store",signal:AbortSignal.timeout(5000)});
      if (!Number.isFinite(edge.at) || Math.abs(Date.now()/1000-edge.at) > 30 || !Array.isArray(edge.rows)) edge=null;
    } catch { edge=null; }
    cameraBadges();
    const counts = $("edge-counts");
    if (counts) counts.textContent = (edge?.hosts || []).map(h=>h.host+" · "+h.cameras+(h.limited?" (partial)":"")).join("  /  ") || "Awaiting scoped node reports";
    const rows = edge?.rows || [];
    $("radio-count").textContent = edge ? rows.length+" recent" : "Feed unavailable";
    $("radio-list").innerHTML = rows.map(r => {
      const level = Number.isFinite(r.rssi) ? Math.max(0, Math.min(100, (r.rssi+100)*1.5)) : null;
      return '<article><strong>'+esc(r.label)+'</strong><small>'+[r.source,r.vendor,r.ap,r.area,r.assigned?"Assigned to "+r.assigned:"",level==null?"":r.rssi+" dBm"].filter(Boolean).map(esc).join(" · ")+'</small>'+(level==null?"":'<meter min="0" max="100" value="'+level+'"></meter>')+'</article>';
    }).join("") || (edge ? "No fresh observations" : "Connect the authorized site reader");
    setTimeout(refreshEdge, 10000);
  }
  function stopLocalCamera() {
    cameraGeneration++;
    clearTimeout(cameraTimer);
    if (state.camStream) {
      state.camStream.getTracks().forEach((t) => t.stop());
      state.camStream = null;
    }
    const vid = $("local-cam-video");
    if (vid) vid.srcObject = null;
    cameraBadges();
    const status = $("camera-status-body");
    if (status) status.textContent = "Camera off. Switching pages or hiding the tab ends capture immediately.";
  }

  function applyTheme(theme, persist = true) {
    document.documentElement.setAttribute("data-theme", theme);
    state.prefs.theme = theme;
    document.querySelectorAll("[data-set-theme]").forEach((b) => b.classList.toggle("active", b.dataset.setTheme === theme));
    if (bc) bc.postMessage({ type: "theme", theme });
    if (persist) api("api/deck/preferences", { method: "PUT", body: JSON.stringify({ theme }) }).catch(() => {});
  }

  function switchView(viewId) {
    if (viewId !== "vision") stopLocalCamera();
    state.view = viewId;
    document.querySelectorAll(".view").forEach((v) => v.classList.toggle("active", v.id === `view-${viewId}`));
    document.querySelectorAll("[data-nav-view]").forEach((b) => b.classList.toggle("active", b.dataset.navView === viewId));
    $("sidebar").classList.remove("open");
    if (viewId === "knowledge") renderKnowledgeGraph();
    if (viewId === "spatial") drawGodsEye();
    if (viewId === "robotics") drawRover();
  }

  function renderNavDirectory(query = "") {
    const q = query.trim().toLowerCase();
    const groups = {};
    for (const item of state.nav) {
      const hay = `${item.title} ${item.category} ${item.description} ${(item.keywords || []).join(" ")}`.toLowerCase();
      if (q && !hay.includes(q)) continue;
      (groups[item.category] ||= []).push(item);
    }
    const container = $("nav-directory");
    container.innerHTML = "";
    for (const [cat, items] of Object.entries(groups)) {
      const label = document.createElement("div");
      label.className = "nav-group-label";
      label.textContent = cat;
      container.appendChild(label);
      const ul = document.createElement("ul");
      ul.className = "nav-list";
      for (const item of items) {
        const li = document.createElement("li");
        if (item.external) {
          li.innerHTML = `<a class="nav-btn" href="${esc(item.target)}" target="_blank" rel="noopener"><span>${esc(item.title)}</span><span class="nav-badge">↗</span></a>`;
        } else {
          const viewId = item.target.replace("#", "");
          li.innerHTML = `<button class="nav-btn ${viewId === state.view ? "active" : ""}" data-nav-view="${esc(viewId)}"><span>${esc(item.title)}</span><span class="nav-badge">deck</span></button>`;
        }
        ul.appendChild(li);
      }
      container.appendChild(ul);
    }
    container.querySelectorAll("[data-nav-view]").forEach((btn) => btn.addEventListener("click", () => switchView(btn.dataset.navView)));
  }

  function renderTopPills() {
    const snap = state.snapshot;
    if (!snap) return;
    const wdStatus = snap.watchdog?.status || "unknown";
    const wdPill = $("pill-watchdog");
    wdPill.className = `pill ${wdStatus === "ready" ? "ok" : wdStatus === "incident" ? "danger" : "warn"}`;
    wdPill.innerHTML = `<span class="dot"></span> Watchdog: ${esc(wdStatus)}`;

    const cam = snap.cameras || {};
    cameraBadges();

    const wk = snap.gpu_attribution?.workstation_reservation || snap.cad?.workstation_gpu || {};
    const gpuPill = $("pill-gtx970");
    if (wk.verified && wk.reserved_for_visualization) {
      gpuPill.className = "pill ok";
      gpuPill.innerHTML = `<span class="dot"></span> ${esc(wk.node_name)} · ${esc(wk.name)}: ${esc(wk.vram_used_mb)}/${esc(wk.vram_total_mb)} MiB · Viz Reserved (${esc(wk.freshness)}, ${esc(wk.heartbeat_age_s ?? "?")}s)`;
    } else {
      const st = wk.status || wk.freshness || "unverified";
      gpuPill.className = `pill ${st === "conflict" ? "danger" : "warn"}`;
      gpuPill.innerHTML = `<span class="dot"></span> Workstation GPU (${esc(wk.node_name || "workstation-node")}): ${esc(String(st).toUpperCase())} · Unverified`;
    }
  }

  const PANEL_META = {
    "fleet-health": "Live Multi-Host Fleet & Watchdog",
    "gpu-workstation": "Dual-GPU Inference + GTX 970 Visualization",
    "broker-jobs": "ControllerNode Single-Authority Broker Queue",
    "voice-quick": "Offline Voice & Spoken Status",
    "media-cad": "Vision, Cameras & 3D CAD Readiness",
  };

  function renderSparkline(trend, label) {
    const pts = Array.isArray(trend) ? trend : [];
    if (pts.length < 2) {
      return `<div class="retro-meta">Measured trend: ${pts.length} sample(s) collected (accumulates live samples).</div>`;
    }
    const w = 220, h = 34;
    const coords = pts.map((p, i) => {
      const x = Math.round((i / Math.max(pts.length - 1, 1)) * (w - 8) + 4);
      const y = Math.round(h - 4 - (Math.max(0, Math.min(100, Number(p.vram_pct || 0))) / 100) * (h - 8));
      return `${x},${y}`;
    }).join(" ");
    return `<svg class="retro-spark" viewBox="0 0 ${w} ${h}" role="img" aria-label="${esc(label)} VRAM trend (${pts.length} measured samples)"><polyline fill="none" stroke="var(--accent)" stroke-width="2" points="${coords}" /></svg>`;
  }

  function renderGpuCards() {
    const snap = state.snapshot;
    if (!snap) return "";
    const attr = snap.gpu_attribution || {};
    const wk = attr.workstation_reservation || {};
    const devices = attr.devices || [];
    const rows = [];
    if (!wk.verified) {
      rows.push(`<div class="kpi retro-gauge"><div class="kpi-label">workstation-node · Bound Workstation Reservation</div><div class="kpi-val" style="font-size:15px; color:var(--warn);">${esc(String(wk.status || "UNVERIFIED").toUpperCase())}</div><div class="retro-meta">${esc(wk.reason || "Workstation GPU not verified in fresh authenticated node telemetry.")} · Inference GPUs are NEVER substituted.</div></div>`);
    }
    for (const d of devices) {
      const pct = d.vram_used_pct != null ? Math.round(d.vram_used_pct) : 0;
      const roleTag = d.reserved_for_visualization
        ? `${d.node_name} · Reserved Workstation Visualization (LLM Blocked)`
        : `${d.node_name} · ${d.workload_class === "inference_serving" ? "Split-Vulkan Inference" : "Compute"}`;
      const freshBadge = d.verified ? `<span class="pill ok">${esc(d.freshness)} · ${esc(d.heartbeat_age_s ?? "?")}s</span>` : `<span class="pill danger">${esc(d.freshness)} · EXCLUDED</span>`;
      rows.push(`<div class="kpi retro-gauge"><div style="display:flex; justify-content:space-between; align-items:center; gap:6px;"><div class="kpi-label">${esc(roleTag)}</div>${freshBadge}</div><div class="kpi-val" style="font-size:15px;">${esc(d.name)}</div><div class="retro-meta">Node: ${esc(d.node_id)} · PCI: ${esc(d.pci || "unknown")}${d.uuid ? ` · UUID: ${esc(d.uuid.slice(0, 18))}…` : ""}<br/>VRAM: ${esc(d.vram_used_mb ?? "?")} / ${esc(d.vram_total_mb ?? "?")} MiB (${pct}%) · Temp: ${esc(d.temp_c ?? "?")}°C · Util: ${esc(d.util_pct ?? "?")}%<br/>Source: ${esc(d.source)} · Collected: ${esc(String(d.collected_at || 0))}${d.issues?.length ? `<br/>Flags: ${esc(d.issues.join(", "))}` : ""}</div><div class="bar-wrap" style="margin-top:6px;"><div class="bar-fill" style="width:${pct}%"></div></div>${renderSparkline(d.trend, d.name)}</div>`);
    }
    return `<div class="kpi-row">${rows.join("") || '<div class="kpi"><div class="kpi-meta">No verified live GPU observations available.</div></div>'}</div>`;
  }

  function renderPanelBody(id) {
    const snap = state.snapshot;
    if (!snap) return "";
    if (id === "fleet-health") {
      const nodes = snap.fleet?.nodes || [];
      if (!nodes.length) return `<div class="honesty-banner">Live fleet telemetry unavailable. Simulated nodes are never displayed as live.</div>`;
      return `<div class="kpi-row">${nodes.map((n) => `<div class="kpi"><div class="kpi-label">${esc(n.role)} · ${esc(n.trust)}</div><div class="kpi-val">${esc(n.name)}</div><div class="kpi-meta">Heartbeat ${esc(n.heartbeat_age_s)}s ago · RAM ${esc(n.ram?.used_pct ?? "?")}%</div></div>`).join("")}</div>`;
    }
    if (id === "gpu-workstation") return renderGpuCards();
    if (id === "broker-jobs") {
      const jobs = snap.broker?.jobs || [];
      if (!jobs.length) return `<div class="mono" style="color:var(--text-muted)">No recent broker jobs (${esc(snap.broker?.source || "unavailable")}).</div>`;
      return `<table class="table"><thead><tr><th>ID</th><th>Agent</th><th>Task</th><th>State</th></tr></thead><tbody>${jobs.slice(0, 5).map((j) => `<tr><td class="mono">${esc(String(j.id).slice(0, 18))}</td><td>${esc(j.agent)}</td><td>${esc(j.task)}</td><td><span class="nav-badge">${esc(j.state)}</span></td></tr>`).join("")}</tbody></table>`;
    }
    if (id === "voice-quick") {
      const v = snap.voice || {};
      return `<div class="kpi-row"><div class="kpi"><div class="kpi-label">Speech Recognition</div><div class="kpi-meta">${esc(v.stt_engine)}</div></div><div class="kpi"><div class="kpi-label">Speech Synthesis</div><div class="kpi-meta">${esc(v.tts_engine)}</div></div></div>`;
    }
    if (id === "media-cad") {
      const cam = snap.cameras || {};
      const cad = snap.cad || {};
      const bSt = cad.blender?.ready ? "Ready" : (cad.blender?.failure_class || "Absent");
      const oSt = cad.openscad?.ready ? "Ready" : (cad.openscad?.failure_class || "Absent");
      return `<div class="kpi-row"><div class="kpi"><div class="kpi-label">Fleet video capture</div><div class="kpi-meta" id="edge-counts">${esc((edge?.hosts||[]).map(h=>h.host+" · "+h.cameras+(h.limited?" (partial)":"")).join(" / ")||"Awaiting scoped node reports")}</div><div class="kpi-label">Controller video nodes</div><div class="kpi-val">${cam.device_count ?? 0}</div><div class="kpi-meta">Controller only</div></div><div class="kpi"><div class="kpi-label">Controller Blender</div><div class="kpi-val" style="font-size:15px;">${esc(bSt)}</div><div class="kpi-meta">${esc(cad.blender?.ready ? (cad.blender?.version || "") : (cad.blender?.error || "Not installed"))}</div></div><div class="kpi"><div class="kpi-label">Controller OpenSCAD</div><div class="kpi-val" style="font-size:15px;">${esc(oSt)}</div><div class="kpi-meta">${esc(cad.openscad?.ready ? (cad.openscad?.version || "") : (cad.openscad?.error || "Probe failed"))}</div></div></div>`;
    }
    return "";
  }

  function renderOverviewPanels() {
    const bar = $("panel-visibility-bar"), grid = $("overview-panel-grid");
    const hidden = new Set(state.prefs.hidden_panels || []);
    bar.innerHTML = Object.entries(PANEL_META).map(([id, title]) => `<button class="chip ${hidden.has(id) ? "" : "active"}" data-toggle-panel="${id}">${hidden.has(id) ? "+ Show" : "✓"} ${esc(title)}</button>`).join("");
    bar.querySelectorAll("[data-toggle-panel]").forEach((b) => b.addEventListener("click", () => {
      if (hidden.has(b.dataset.togglePanel)) hidden.delete(b.dataset.togglePanel); else hidden.add(b.dataset.togglePanel);
      state.prefs.hidden_panels = [...hidden];
      api("api/deck/preferences", { method: "PUT", body: JSON.stringify({ hidden_panels: state.prefs.hidden_panels }) }).catch(() => {});
      renderOverviewPanels();
    }));
    grid.innerHTML = "";
    for (const id of (state.prefs.panel_order || Object.keys(PANEL_META))) {
      if (hidden.has(id)) continue;
      const card = document.createElement("div");
      card.className = "card span-6";
      card.innerHTML = `<div class="card-head"><div class="card-title">${esc(PANEL_META[id])}</div><div class="card-controls"><button class="btn sm" data-up="${id}">↑</button><button class="btn sm" data-down="${id}">↓</button></div></div><div>${renderPanelBody(id)}</div>`;
      grid.appendChild(card);
    }
    const move = (id, d) => {
      const o = [...state.prefs.panel_order], i = o.indexOf(id), j = i + d;
      if (i < 0 || j < 0 || j >= o.length) return;
      [o[i], o[j]] = [o[j], o[i]];
      state.prefs.panel_order = o;
      api("api/deck/preferences", { method: "PUT", body: JSON.stringify({ panel_order: o }) }).catch(() => {});
      renderOverviewPanels();
    };
    grid.querySelectorAll("[data-up]").forEach((b) => b.addEventListener("click", () => move(b.dataset.up, -1)));
    grid.querySelectorAll("[data-down]").forEach((b) => b.addEventListener("click", () => move(b.dataset.down, 1)));
  }

  function renderSpacesAndConversations() {
    $("project-count").textContent = `${state.projects.length} spaces`;
    $("project-list").innerHTML = state.projects.map((p) => `<div class="kpi"><div class="kpi-label">${esc(p.default_agent)} · ${esc(p.default_model)}</div><div class="kpi-val" style="font-size:15px;">${esc(p.name)}</div><div class="kpi-meta">${esc(p.description)}</div></div>`).join("");

    const agents = ["", ...Array.from(new Set(state.conversations.map((c) => c.agent).filter(Boolean))).sort()];
    const models = ["", ...Array.from(new Set(state.conversations.map((c) => c.model).filter(Boolean))).sort()];
    if (state.filters.agent && !agents.includes(state.filters.agent)) state.filters.agent = "";
    if (state.filters.model && !models.includes(state.filters.model)) state.filters.model = "";
    $("agent-filter-chips").innerHTML = agents.map((a) => `<button class="chip ${state.filters.agent === a ? "active" : ""}" data-agent="${esc(a)}">Agent: ${esc(a || "All")}</button>`).join("");
    $("model-filter-chips").innerHTML = models.map((m) => `<button class="chip ${state.filters.model === m ? "active" : ""}" data-model="${esc(m)}">Model: ${esc(m || "All")}</button>`).join("");
    $("agent-filter-chips").querySelectorAll("[data-agent]").forEach((b) => b.addEventListener("click", () => { state.filters.agent = b.dataset.agent; renderSpacesAndConversations(); }));
    $("model-filter-chips").querySelectorAll("[data-model]").forEach((b) => b.addEventListener("click", () => { state.filters.model = b.dataset.model; renderSpacesAndConversations(); }));

    const q = state.filters.q.toLowerCase();
    const filtered = state.conversations.filter((c) => {
      if (state.filters.agent && c.agent.toLowerCase() !== state.filters.agent.toLowerCase()) return false;
      if (state.filters.model && c.model.toLowerCase() !== state.filters.model.toLowerCase()) return false;
      if (q && !`${c.title} ${c.folder} ${(c.tags || []).join(" ")} ${c.agent} ${c.model}`.toLowerCase().includes(q)) return false;
      return true;
    });
    const projMap = Object.fromEntries(state.projects.map((p) => [p.id, p.name]));
    $("conversation-tbody").innerHTML = filtered.map((c) => `<tr><td>${c.pinned ? "📌 " : ""}${esc(c.title)}</td><td>${esc(projMap[c.project_id] || "General")}</td><td class="mono">${esc(c.agent || "unknown")} · ${esc(c.model || "unknown")}</td><td><span class="nav-badge">${esc(c.folder)}</span> ${(c.tags || []).map((t) => `<span class="nav-badge">#${esc(t)}</span>`).join(" ")}</td><td class="mono">${esc(c.chat_id || "unverified")}</td></tr>`).join("") || `<tr><td colspan="5">No owner-indexed conversations found.</td></tr>`;
  }

  function renderModelsAgentsTedConfigVision() {
    const snap = state.snapshot || {};
    $("models-tbody").innerHTML = (snap.models || []).map((m) => `<tr><td><strong>${esc(m.name)}</strong><div class="kpi-meta">${esc(m.description)}</div></td><td class="mono">${esc(m.base_model_id)}</td><td class="mono">${esc(m.num_ctx)} / ${esc(m.temperature)}</td><td>${(m.skills || []).map((s) => `<span class="nav-badge">${esc(s)}</span>`).join(" ") || '<span class="kpi-meta">strict local</span>'}</td><td><span class="pill ${m.is_active ? "ok" : "warn"}">${m.is_active ? "ACTIVE" : "DISABLED"}</span></td></tr>`).join("");

    $("agents-tbody").innerHTML = (snap.broker?.jobs || []).map((j) => `<tr><td class="mono">${esc(j.id)}</td><td>${esc(j.agent)}</td><td>${esc(j.task)}</td><td><span class="nav-badge">${esc(j.state)}</span></td><td>${j.verified ? "Verified" : "Unverified"}</td></tr>`).join("") || `<tr><td colspan="5">Broker offline or empty.</td></tr>`;

    $("gpu-detail-body").innerHTML = renderGpuCards();

    const ted = snap.ted || {};
    $("ted-detail-body").innerHTML = `<div class="kpi-row"><div class="kpi"><div class="kpi-label">Warm TTFT</div><div class="kpi-val">${esc(ted.warm_ttft_s)} s</div><div class="kpi-meta">Measured on ControllerNode</div></div><div class="kpi"><div class="kpi-label">Generation Speed</div><div class="kpi-val">${esc(ted.warm_tok_s)} tok/s</div><div class="kpi-meta">Qwen3.5-27B Split Vulkan</div></div><div class="kpi"><div class="kpi-label">Paid Cloud Dispatch</div><div class="kpi-val">${ted.paid_dispatch_enabled ? "ON" : "OFF"}</div><div class="kpi-meta">$${esc(ted.estimated_cloud_spend_usd)} cloud spend</div></div></div>`;

    const co = snap.config_optimization || {};
    $("config-opt-body").innerHTML = `<div class="kpi-row"><div class="kpi"><div class="kpi-label">Active Champion</div><div class="kpi-meta">${esc(co.active_champion)}</div></div><div class="kpi"><div class="kpi-label">Paired Trial Gate</div><div class="kpi-val">${esc(co.required_paired_trials)} pairs</div><div class="kpi-meta">Auto-deploy disabled</div></div></div><ul>${(co.pending_recommendations || []).map((r) => `<li>${esc(r)}</li>`).join("")}</ul>`;

    const vr = snap.vision_readiness || {};
    const cam = snap.cameras || {};
    cameraBadges();
    $("vision-vlm-body").innerHTML = `
      <div class="kpi"><div class="kpi-label">Conversational Model Preserved</div><div class="kpi-meta">${esc(vr.conversational_model_preserved)}</div></div>
      <div class="kpi-label" style="margin-top:8px;">Installed Local Vision Models (No Download Required)</div>
      <div class="kpi-row">${[...(vr["controller-node_installed_vlms"] || []), ...(vr["workstation-node_installed_vlms"] || [])].map((v) => `<div class="kpi"><div class="kpi-label">${esc(v.model || v.backend)}</div><div class="kpi-meta">${esc(v.placement || v.note || "")}</div></div>`).join("")}</div>`;

    const cad = snap.cad || {};
    $("cad-engine-info").innerHTML = `<div class="kpi"><div class="kpi-label">Controller Blender</div><div class="kpi-val" style="font-size:15px;">${cad.blender?.ready ? "Ready" : esc(cad.blender?.failure_class || "Unavailable")}</div><div class="kpi-meta">${esc(cad.blender?.ready ? (cad.blender?.version || "") : (cad.blender?.error || cad.blender?.remediation || ""))}</div></div><div class="kpi"><div class="kpi-label">Controller OpenSCAD</div><div class="kpi-val" style="font-size:15px;">${cad.openscad?.ready ? "Ready" : esc(cad.openscad?.failure_class || "Unavailable")}</div><div class="kpi-meta">${esc(cad.openscad?.ready ? (cad.openscad?.version || "") : (cad.openscad?.error || cad.openscad?.remediation || ""))}</div></div>`;

    const rob = snap.robotics?.heldout_eval || {};
    $("rover-backend-eval").innerHTML = `<div class="kpi"><div class="kpi-label">Held-Out World</div><div class="kpi-val">${esc(Math.round((rob.success_rate || 0) * 100))}%</div><div class="kpi-meta">${esc(rob.episodes || 0)} episodes · ${esc(rob.collision_count || 0)} collisions</div></div><div class="kpi"><div class="kpi-label">Physical Actuation</div><div class="kpi-val">DISABLED</div><div class="kpi-meta">Simulation only</div></div>`;

    const usb = snap.spatial?.["controller-node_usb_devices"] || [];
    $("spatial-legend").innerHTML = (snap.fleet?.nodes || []).map((n) => `<div class="kpi"><div class="kpi-label">${esc(n.role)}</div><div class="kpi-val" style="font-size:15px;">${esc(n.name)}</div><div class="kpi-meta">Heartbeat ${esc(n.heartbeat_age_s)}s · LIVE</div></div>`).join("") + usb.map((u) => `<div class="kpi"><div class="kpi-label">ControllerNode USB (${esc(u.mode)})</div><div class="kpi-meta mono">${esc(u.id)} · ${esc(u.label)}</div></div>`).join("");
  }

  function renderVoiceControls() {
    $("voice-preset-chips").innerHTML = ["solomon-default", "solomon-calm", "solomon-brief"].map((p) => `<button class="chip ${state.prefs.voice_preset === p ? "active" : ""}" data-preset="${p}">${esc(p)}</button>`).join("");
    $("voice-preset-chips").querySelectorAll("[data-preset]").forEach((b) => b.addEventListener("click", () => {
      state.prefs.voice_preset = b.dataset.preset;
      api("api/deck/preferences", { method: "PUT", body: JSON.stringify({ voice_preset: b.dataset.preset }) }).catch(() => {});
      renderVoiceControls();
    }));
    const snap = state.snapshot, jobs = snap?.broker?.jobs || [];
    $("spoken-status-box").textContent = `Controller node watchdog is ${snap?.watchdog?.status || "unknown"}. ${jobs.length ? `Latest broker job is ${jobs[0].task} for ${jobs[0].agent} (${jobs[0].state}).` : "No recent broker jobs."} Active Piper voice: ${state.prefs.voice_preset}. Zero cloud audio.`;
  }

  function renderKnowledgeGraph() {
    const svg = $("knowledge-svg");
    const q = ($("kg-filter").value || "").trim().toLowerCase();
    const kg = state.snapshot?.knowledge || {};
    const cov = kg.indexing_coverage || {};
    const liveNodes = (kg.nodes || []).map((n, i) => ({
      id: `kg-${i}`,
      label: n.path || n.title || `doc-${i}`,
      group: "StorageNode Knowledge",
      acl: "Authorized ACL",
      provenance: kg.provenance || "StorageNode HTTPS",
    }));
    const projNodes = state.projects.map((p) => ({
      id: p.id,
      label: p.name,
      group: "Project Space (Local SQLite)",
      acl: "Owner-Private",
      provenance: "command-deck.db",
    }));
    // Issue #25: ZERO hardcoded fixture fallback nodes! Render only verified live graph or owner-private DB spaces.
    const allNodes = [...liveNodes, ...projNodes].filter((n) => !q || `${n.label} ${n.group}`.toLowerCase().includes(q));
    if (!allNodes.length) {
      svg.innerHTML = `<text x="410" y="190" text-anchor="middle" fill="var(--text-muted)" font-size="13" font-family="var(--font-mono)">No verified knowledge graph nodes (${esc(kg.error || kg.source || "unavailable")}).</text>`;
      $("kg-inspector").textContent = JSON.stringify({ available: false, source: kg.source, provenance: kg.provenance, error: kg.error || "unavailable", acl_enforced: true, indexing_coverage: cov }, null, 2);
      return;
    }
    const cx = 410, cy = 190, r = 135;
    const placed = allNodes.map((n, idx) => ({ ...n, x: Math.round(cx + Math.cos((idx / Math.max(allNodes.length, 1)) * Math.PI * 2) * r * 1.45), y: Math.round(cy + Math.sin((idx / Math.max(allNodes.length, 1)) * Math.PI * 2) * r) }));
    const show = (idx) => !state.kgNeighborsOnly || idx === state.kgSelected;
    svg.innerHTML = placed.map((n, idx) => show(idx) ? `<g class="kg-node" data-idx="${idx}" style="cursor:pointer;"><circle cx="${n.x}" cy="${n.y}" r="14" fill="${n.group.startsWith("StorageNode") ? "var(--accent)" : "var(--accent-2)"}" stroke="var(--accent)" stroke-width="2" /><text x="${n.x}" y="${n.y + 28}" text-anchor="middle" fill="var(--text)" font-size="11" font-family="var(--font-mono)">${esc(n.label.slice(0, 26))}</text></g>` : "").join("");
    $("kg-inspector").textContent = JSON.stringify({ live_graph_available: Boolean(kg.available), source: kg.source, provenance: kg.provenance, error: kg.error || "", acl_enforced: true, indexing_coverage: cov }, null, 2);
    svg.querySelectorAll(".kg-node").forEach((g) => g.addEventListener("click", () => {
      state.kgSelected = Number(g.dataset.idx);
      const node = placed[state.kgSelected];
      $("kg-inspector").textContent = JSON.stringify({ label: node.label, category: node.group, acl_boundary: node.acl, provenance: node.provenance, indexing_coverage: cov }, null, 2);
      if (state.kgNeighborsOnly) renderKnowledgeGraph();
    }));
  }

  // Reconciled PrimeDeck.html rotatable 3D wireframe floorplan canvas
  function drawGodsEye() {
    const cv = $("godseye-canvas");
    if (!cv || !cv.clientWidth) return;
    const g = cv.getContext("2d"), d = Math.min(devicePixelRatio || 1, 2);
    const w = cv.clientWidth, h = cv.clientHeight;
    cv.width = w * d; cv.height = h * d; g.scale(d, d);
    const s = Math.min(w / 16, h / 11) * state.geo.zoom, c = Math.cos(state.geo.angle), b = Math.sin(state.geo.angle), t = state.geo.tilt, z = Math.sqrt(Math.max(0.01, 1 - t * t));
    const P = ([x, y, v = 0]) => [w / 2 + s * (x * c - y * b), h * 0.54 + s * ((x * b + y * c) * t - v * z)];
    const poly = (pts, stroke, fill) => { g.beginPath(); pts.forEach((p, i) => i ? g.lineTo(...P(p)) : g.moveTo(...P(p))); if (fill) { g.closePath(); g.fillStyle = fill; g.fill(); } if (stroke) { g.strokeStyle = stroke; g.stroke(); } };
    const box = (x, y, a, k, ht, col = "#38bdf8") => { const r = [[x, y], [x + a, y], [x + a, y + k], [x, y + k]], top = r.map((p) => [...p, ht]); r.forEach((p, i) => { const j = (i + 1) % 4; poly([[...p, 0], [...r[j], 0], top[j], top[i]], col + "66", col + "18"); }); poly(top, col, col + "2b"); };
    for (let i = -12; i <= 12; i++) { poly([[i, -12], [i, 12]], "#1e335855"); poly([[-12, i], [12, i]], "#1e335855"); }
    box(-6, -4, 12, 8, 0.08, "#38bdf8");
    for (const r of [[-6, -4, 12, 0.14], [-6, -4, 0.14, 8], [5.86, -4, 0.14, 8], [-6, 3.86, 12, 0.14], [0, -4, 0.14, 4]]) box(...r, 0.75, "#7dd3fc");
    for (const [name, x, y, col] of [["Studio (workstation-node)", -3.5, -2, "#34d399"], ["Workshop (controller-node)", 3, -2, "#fbbf24"], ["Server (storage-node)", 3, 2, "#38bdf8"]]) {
      const [u, v] = P([x, y, 0.4]);
      g.fillStyle = col; g.beginPath(); g.arc(u, v, 5, 0, Math.PI * 2); g.fill();
      g.font = "bold 11px monospace"; g.textAlign = "center"; g.fillText(name, u, v - 12);
    }
  }

  // Reconciled PrimeDeck.html interactive Rover Q-learning grid
  function resetRover() { state.rover.Q = Array.from({ length: 80 }, () => [0, 0, 0, 0]); state.rover.cycles = 0; state.rover.pos = 0; state.rover.path = [0]; }
  function moveRover(n, a) { const j = n + [-10, 1, 10, -1][a]; return j < 0 || j > 79 || state.rover.walls.includes(j) || Math.abs((n % 10) - (j % 10)) > 1 ? n : j; }
  function drawRover() {
    const cv = $("rover-canvas");
    if (!cv || !cv.clientWidth) return;
    const g = cv.getContext("2d"), w = (cv.width = cv.clientWidth * 2), h = (cv.height = cv.clientHeight * 2);
    const u = Math.min(w / 11, h / 9), ox = (w - 10 * u) / 2, oy = (h - 8 * u) / 2;
    for (let i = 0; i < 80; i++) {
      const a = ox + (i % 10) * u, b = oy + Math.floor(i / 10) * u;
      g.fillStyle = i === 79 ? "#fbbf24" : state.rover.walls.includes(i) ? "#475569" : state.rover.path.includes(i) ? "#0f766e" : "#0f172a";
      g.fillRect(a + 2, b + 2, u - 4, u - 4);
      if (state.rover.pos === i) { g.fillStyle = "#38bdf8"; g.beginPath(); g.arc(a + u / 2, b + u / 2, u * 0.28, 0, Math.PI * 2); g.fill(); }
    }
    $("rover-info").textContent = `${state.rover.cycles} episodes · ${state.rover.path.length - 1} steps · ${state.rover.pos === 79 ? "Dock reached (sim)" : "Simulation only"}`;
  }

  function renderAdminHub() {
    const adminRoutes = state.nav.filter((n) => n.category === "Open WebUI Admin" || n.category === "Open WebUI");
    const sa = state.snapshot?.service_access || {};
    const caps = sa.capabilities || [];
    const saRows = caps.map((c) => `<tr><td class="mono">${esc(c.label)}</td><td><span class="pill ${c.ready ? "ok" : (c.status === "absent_hardware" ? "warn" : "danger")}">${esc(c.status)}</span></td><td>${esc(c.detail)}</td><td class="kpi-meta">${esc(c.corrective_action || "—")}</td></tr>`).join("") || `<tr><td colspan="4">Service access audit pending.</td></tr>`;
    $("admin-cards").innerHTML = `<div class="card span-8"><div class="card-head"><div class="card-title">Verified Open WebUI v0.14.3 Routes</div><span class="pill ok">HTTP 200 Verified</span></div><div class="kpi-row">${adminRoutes.map((r) => `<a class="kpi" href="${esc(r.target)}" target="_blank" rel="noopener" style="display:block;"><div class="kpi-label">${esc(r.category)}</div><div style="font-weight:700;margin:4px 0;">${esc(r.title)} ↗</div><div class="kpi-meta">${esc(r.description)}</div></a>`).join("")}</div></div><div class="card span-4"><div class="card-head"><div class="card-title">Security &amp; Monitoring</div></div><div class="kpi"><div class="kpi-label">Permanent URL</div><div class="mono">https://solomon.example.invalid</div></div><div class="kpi"><div class="kpi-label">Watchdog</div><div class="kpi-val">${esc(state.snapshot?.watchdog?.status || "unknown")}</div></div><div class="kpi"><div class="kpi-label">Service Access Summary</div><div class="kpi-meta">${esc(String(sa.summary?.ready ?? 0))} ready · ${esc(String(sa.summary?.degraded ?? 0))} degraded</div></div></div><div class="card span-12"><div class="card-head"><div class="card-title">Per-Capability Service Access &amp; Corrective Actions (Issue #26)</div><span class="nav-badge">host: ${esc(sa.host || "controller-node")} (uid=${esc(String(sa.service_uid ?? "?"))})</span></div><table class="table"><thead><tr><th>Capability</th><th>Status</th><th>Observed Under Service Identity</th><th>Corrective Action</th></tr></thead><tbody>${saRows}</tbody></table></div>`;
  }

  async function refreshAll() {
    const [snap, navResp, projResp, convResp, prefsResp] = await Promise.all([
      api("api/deck/snapshot"), api("api/deck/navigation"), api("api/deck/projects"), api("api/deck/conversations"), api("api/deck/preferences"),
    ]);
    state.snapshot = snap; state.nav = navResp.items || []; state.projects = projResp.projects || []; state.conversations = convResp.conversations || []; state.prefs = { ...state.prefs, ...prefsResp };
    applyTheme(state.prefs.theme || "command", false);
    renderTopPills(); renderNavDirectory($("nav-search").value); renderOverviewPanels(); renderSpacesAndConversations(); renderModelsAgentsTedConfigVision(); renderVoiceControls(); renderKnowledgeGraph(); renderAdminHub();
  }

  function wireEvents() {
    resetRover();
    if (isMonitor2) { $("app-shell").classList.add("monitor-2"); $("sidebar").style.display = "none"; switchView("spatial"); }
    $("menu-toggle").addEventListener("click", () => $("sidebar").classList.toggle("open"));
    $("nav-search").addEventListener("input", (e) => renderNavDirectory(e.target.value));
    document.addEventListener("keydown", (e) => { if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "k") { e.preventDefault(); $("nav-search").focus(); } });
    document.querySelectorAll("[data-set-theme]").forEach((b) => b.addEventListener("click", () => applyTheme(b.dataset.setTheme, true)));
    $("btn-refresh").addEventListener("click", () => refreshAll());
    $("btn-reset-panels").addEventListener("click", async () => { await api("api/deck/preferences", { method: "PUT", body: JSON.stringify({ panel_order: Object.keys(PANEL_META), hidden_panels: [] }) }); refreshAll(); });
    $("btn-monitor2").addEventListener("click", () => window.open(`${window.location.pathname}?monitor=2`, "solomon-monitor-2", "width=1280,height=800"));
    $("chat-filter-q").addEventListener("input", (e) => { state.filters.q = e.target.value; renderSpacesAndConversations(); });
    $("kg-filter").addEventListener("input", () => renderKnowledgeGraph());
    $("kg-neighbors-btn").addEventListener("click", () => { state.kgNeighborsOnly = !state.kgNeighborsOnly; $("kg-neighbors-btn").textContent = `Neighbors Only: ${state.kgNeighborsOnly ? "On" : "Off"}`; renderKnowledgeGraph(); });
    $("new-project-form").addEventListener("submit", async (e) => { e.preventDefault(); const name = $("new-project-name").value.trim(); if (!name) return; await api("api/deck/projects", { method: "POST", body: JSON.stringify({ name }) }); $("new-project-name").value = ""; refreshAll(); });
    $("draft-agent-form").addEventListener("submit", async (e) => {
      e.preventDefault();
      try {
        const res = await api("api/deck/agents/draft", { method: "POST", body: JSON.stringify({ agent: $("draft-agent").value, task: $("draft-task").value }) });
        $("draft-agent-result").textContent = `Recorded proposal ${res.id} (${res.agent}/${res.task}, state=${res.state}, no execution).`;
        refreshAll();
      } catch (err) { $("draft-agent-result").textContent = `Broker proposal failed: ${err.message}`; }
    });
    $("vector-search-form").addEventListener("submit", async (e) => {
      e.preventDefault();
      const res = await api(`api/deck/search?q=${encodeURIComponent($("vector-search-q").value)}`);
      $("vector-search-results").innerHTML = (res.results || []).map((r) => `<div class="kpi"><div class="kpi-label">${esc(r.kind)} · ${esc(r.scope)}</div><div style="font-weight:700">${esc(r.title)}</div><div class="kpi-meta">${esc(r.detail)}</div></div>`).join("") || `<div class="kpi"><div class="kpi-meta">No authorized matches found.</div></div>`;
    });
    $("btn-cam-start").addEventListener("click", async () => {
      stopLocalCamera();
      const generation = cameraGeneration;
      try {
        const st = await navigator.mediaDevices.getUserMedia({ video: true, audio: false });
        if (generation !== cameraGeneration || state.view !== "vision" || document.hidden) { st.getTracks().forEach((t) => t.stop()); return; }
        state.camStream = st; $("local-cam-video").srcObject = st;
        st.getVideoTracks()[0].onended = () => { if (generation === cameraGeneration) stopLocalCamera(); };
        cameraTimer=setTimeout(stopLocalCamera,90000);
        cameraBadges();
        $("camera-status-body").textContent = "CAPTURE ACTIVE · local browser preview only (zero upload/recording).";
      } catch { $("camera-status-body").textContent = "No camera available or permission denied."; }
    });
    $("btn-cam-stop").addEventListener("click", stopLocalCamera);
    document.addEventListener("visibilitychange", () => { if (document.hidden) stopLocalCamera(); });
    window.addEventListener("pagehide", stopLocalCamera);
    $("btn-render-cad").addEventListener("click", async () => {
      const button = $("btn-render-cad"), img = $("cad-preview-img"), msg = $("cad-render-meta");
      button.disabled=true; img.hidden=true;
      if (previewURL) URL.revokeObjectURL(previewURL);
      msg.textContent="Waiting for authorized workstation render…";
      try {
        const res=await fetch("api/deck/cad/render",{method:"POST",headers:{"Content-Type":"application/json"},body:"{}",redirect:"error"});
        if(!res.ok || res.headers.get("Content-Type")!=="image/png")throw Error("Workstation preview unavailable · HTTP "+res.status);
        const blob=await res.blob();
        img.src=previewURL=URL.createObjectURL(blob);
        await img.decode(); img.hidden=false;
        msg.textContent="Workstation preview · "+blob.size+" bytes";
      } catch (e) { msg.textContent=e.message; }
      finally { button.disabled=false; }
    });
    $("btn-geo-top").addEventListener("click", () => { state.geo.tilt = 1; state.geo.angle = 0; drawGodsEye(); });
    $("btn-geo-reset").addEventListener("click", () => { state.geo = { angle: -0.54, tilt: 0.54, zoom: 1.0 }; drawGodsEye(); });
    let dragGeo = null;
    $("godseye-canvas").addEventListener("pointerdown", (e) => { dragGeo = [e.clientX, e.clientY]; });
    window.addEventListener("pointermove", (e) => { if (!dragGeo) return; state.geo.angle += (e.clientX - dragGeo[0]) * 0.008; state.geo.tilt = Math.min(1, Math.max(0.15, state.geo.tilt + (e.clientY - dragGeo[1]) * 0.005)); dragGeo = [e.clientX, e.clientY]; drawGodsEye(); });
    window.addEventListener("pointerup", () => { dragGeo = null; });
    $("btn-rover-train").addEventListener("click", () => {
      for (let k = 0; k < 500; k++) {
        let n = 0;
        for (let i = 0; i < 250 && n !== 79; i++) {
          const best = state.rover.Q[n].indexOf(Math.max(...state.rover.Q[n]));
          const a = Math.random() < 0.28 ? Math.floor(Math.random() * 4) : best;
          const j = moveRover(n, a);
          state.rover.Q[n][a] += 0.45 * ((j === 79 ? 100 : n === j ? -8 : -1) + 0.94 * Math.max(...state.rover.Q[j]) - state.rover.Q[n][a]);
          n = j;
        }
        state.rover.cycles++;
      }
      state.rover.pos = 0; state.rover.path = [0]; drawRover();
    });
    $("btn-rover-replay").addEventListener("click", () => {
      clearInterval(state.rover.timer); state.rover.pos = 0; state.rover.path = [0]; drawRover();
      state.rover.timer = setInterval(() => {
        const best = state.rover.Q[state.rover.pos].indexOf(Math.max(...state.rover.Q[state.rover.pos]));
        const j = moveRover(state.rover.pos, best);
        if (state.rover.path.includes(j) || j === 79) clearInterval(state.rover.timer);
        state.rover.pos = j; state.rover.path.push(j); drawRover();
      }, 120);
    });
    $("btn-rover-reset").addEventListener("click", () => { clearInterval(state.rover.timer); resetRover(); drawRover(); });
    $("btn-ptt").addEventListener("click", () => { state.voice.active = !state.voice.active; $("voice-mode-badge").textContent = state.voice.active ? "LISTENING (LOCAL)" : "PUSH-TO-TALK"; });
    $("btn-handsfree").addEventListener("click", () => { state.voice.handsFree = !state.voice.handsFree; $("voice-mode-badge").textContent = state.voice.handsFree ? "HANDS-FREE READY" : "PUSH-TO-TALK"; });
    $("btn-mute").addEventListener("click", () => { state.voice.muted = !state.voice.muted; $("btn-mute").textContent = state.voice.muted ? "🔊 Unmute Mic" : "🔇 Mute Mic"; });
    $("btn-interrupt").addEventListener("click", () => { state.voice.active = false; $("voice-mode-badge").textContent = "STOPPED / INTERRUPTED"; });
    $("btn-speak-status").addEventListener("click", renderVoiceControls);
    async function refreshMemoryContext(query = "") {
      try {
        const [ov, caps, items] = await Promise.all([
          api("api/deck/memory/overview"),
          api("api/deck/capabilities"),
          api(`api/deck/memory/items${query ? `?q=${encodeURIComponent(query)}` : ""}`),
        ]);
        const mh = ov.memory_health || {};
        const ct = ov.context_telemetry || {};
        const guard = ov.idle_optimization_guard || {};
        $("mem-idle-guard").textContent = guard.allowed ? "IDLE OK" : `PAUSED (${(guard.pause_reasons || []).join(", ")})`;
        $("mem-overview-kpis").innerHTML = [
          ["Memories", String(mh.total_memories ?? 0), `Integrity: ${mh.pragma_integrity_check || "unknown"}`],
          ["Graph Edges", String(mh.total_edges ?? 0), `Contradictions: ${mh.contradictions ?? 0}`],
          ["Index Version", String(mh.index_version || "10c.1"), `${mh.embedding_model || "local"} (${mh.embedding_dims || 64}d)`],
          ["Context Reject Rate", `${((ct.context_rejection_rate || 0) * 100).toFixed(1)}%`, `Cache hit: ${((ct.cache_hit_rate || 0) * 100).toFixed(1)}%`],
        ].map(([l, v, m]) => `<div class="kpi"><div class="kpi-label">${esc(l)}</div><div class="kpi-val">${esc(v)}</div><div class="kpi-meta">${esc(m)}</div></div>`).join("");
        const cats = ct.tokens_by_category || {};
        $("mem-token-bars").innerHTML = Object.keys(cats).length
          ? Object.entries(cats).map(([k, v]) => `<div class="kpi"><div class="kpi-label">${esc(k)}</div><div class="kpi-val">${esc(String(v))}</div><div class="kpi-meta">tokens</div></div>`).join("")
          : `<div class="kpi"><div class="kpi-label">Context Telemetry</div><div class="kpi-meta">No sanitized context events recorded yet on this instance.</div></div>`;
        const csum = caps.summary || {};
        $("cap-summary-badge").textContent = `${csum.by_status?.verified_enabled ?? 0} enabled / ${csum.total_registered ?? 0} total`;
        $("cap-catalog-tbody").innerHTML = (caps.items || []).slice(0, 12).map((c) => `<tr><td class="mono">${esc(c.capability_id)}</td><td>${esc(c.category)}</td><td><span class="pill ${c.operational_status === "verified_enabled" ? "ok" : "warn"}">${esc(c.operational_status)}</span></td><td class="mono">${esc(String(c.estimated_token_cost))}</td></tr>`).join("");
        const rows = items.results || items.items || [];
        $("mem-items-tbody").innerHTML = rows.length
          ? rows.map((m) => `<tr><td class="mono">${esc(m.layer)}</td><td><strong>${esc(m.title || m.memory_id)}</strong><div class="kpi-meta">${esc(m.excerpt || "")}</div></td><td class="mono">${esc(m.source || "")} v${esc(String(m.version || 1))}</td><td>${m.pinned ? "📌 " : ""}${m.outdated ? "⏳ outdated" : "active"}</td><td><button class="btn sm" data-mem-act="pin" data-mem-id="${esc(m.memory_id)}">Pin</button> <button class="btn sm" data-mem-act="mark_outdated" data-mem-id="${esc(m.memory_id)}">Outdated</button></td></tr>`).join("")
          : `<tr><td colspan="5" style="color:var(--text-muted);">No matching memories in owner scope.</td></tr>`;
      } catch (err) {
        if ($("mem-action-status")) $("mem-action-status").textContent = `Memory center refresh error: ${err.message}`;
      }
    }
    if ($("btn-mem-refresh")) $("btn-mem-refresh").addEventListener("click", () => refreshMemoryContext());
    if ($("mem-search-form")) $("mem-search-form").addEventListener("submit", (e) => { e.preventDefault(); refreshMemoryContext($("mem-search-q").value); });
    if ($("btn-mem-rebuild")) $("btn-mem-rebuild").addEventListener("click", async () => {
      if (!window.confirm("Rebuild FTS5 & vector memory indexes now?")) return;
      const r = await api("api/deck/memory/rebuild-index", { method: "POST", body: JSON.stringify({ confirm: true }) });
      $("mem-action-status").textContent = `Rebuilt ${r.rebuilt_rows} indexed memory rows (${r.index_version}).`;
      refreshMemoryContext();
    });
    if ($("mem-items-tbody")) $("mem-items-tbody").addEventListener("click", async (e) => {
      const btn = e.target.closest("button[data-mem-act]");
      if (!btn) return;
      const act = btn.dataset.memAct;
      const mid = btn.dataset.memId;
      if (act === "mark_outdated" && !window.confirm(`Mark memory ${mid} as outdated?`)) return;
      await api(`api/deck/memory/items/${encodeURIComponent(mid)}/action`, { method: "POST", body: JSON.stringify({ action: act, confirm: true }) });
      $("mem-action-status").textContent = `Applied ${act} to ${mid}.`;
      refreshMemoryContext($("mem-search-q")?.value || "");
    });
    if (bc) bc.onmessage = (ev) => { if (ev.data?.type === "theme") applyTheme(ev.data.theme, false); };
    async function refreshOrchestration() {
      try {
        const ov = await api("api/deck/orchestration/overview");
        const issues = ov.issues || [];
        const agents = ov.agents || [];
        const leases = ov.active_leases || [];
        const approvals = ov.approval_requests || [];
        $("orch-kpis").innerHTML = [
          ["Coordinator", String(ov.coordinator || "controller-node-orchestrator"), ov.single_writer ? "single-writer enforced" : "multi"],
          ["Approved Issues", String(issues.length), `Project #${ov.project_number || 3} (${ov.repo || ""})`],
          ["Active Leases", String(leases.length), `${(ov.checkpoints || []).length} checkpoints`],
          ["Pending Approvals", String(ov.pending_approvals_count ?? 0), "Destructive/prod gated"],
        ].map(([l, v, m]) => `<div class="kpi"><div class="kpi-label">${esc(l)}</div><div class="kpi-val">${esc(v)}</div><div class="kpi-meta">${esc(m)}</div></div>`).join("");
        $("orch-issues-tbody").innerHTML = issues.map((it) => `<tr><td class="mono">#${esc(String(it.issue_number))} ${esc(it.title)}</td><td>${esc(it.owner_agent)}</td><td><span class="pill ${it.state === "done" ? "ok" : "warn"}">${esc(it.state)}</span></td><td class="mono">${(it.depends_on || []).length ? `deps:${esc((it.depends_on || []).join(","))}` : "none"}${it.pr_number ? ` · PR#${esc(String(it.pr_number))}` : ""}</td></tr>`).join("");
        $("orch-agents-tbody").innerHTML = agents.map((a) => `<tr><td class="mono">${esc(a.agent)}</td><td>${esc(a.status)}</td><td class="mono">${esc(String(a.utilization_pct ?? 0))}%</td><td class="mono">reset:${esc(String(a.reset_at || 0))} · $${esc(Number(a.cost_usd || 0).toFixed(2))}</td></tr>`).join("");
        const shadows = ov.shadow_runs || [];
        $("orch-shadow-list").innerHTML = shadows.length
          ? shadows.slice(0, 6).map((s) => `<div class="kpi"><div class="kpi-label">${esc(s.queue_name)} · #${esc(String(s.issue_number))}</div><div class="kpi-val">${esc(String(Math.round((s.parity_score || 0) * 100)))}%</div><div class="kpi-meta">${esc(s.local_model)} · ${s.passed ? "PASS" : "FAIL"}</div></div>`).join("")
          : `<div class="kpi"><div class="kpi-meta">No shadow comparisons recorded yet.</div></div>`;
        $("orch-approvals-list").innerHTML = approvals.length
          ? approvals.slice(0, 6).map((a) => `<div class="kpi"><div class="kpi-label">${esc(a.action_kind)} · ${esc(a.state)}</div><div class="kpi-meta">${esc(a.summary)}</div></div>`).join("")
          : `<div class="kpi"><div class="kpi-meta">No pending operator approvals.</div></div>`;
      } catch (err) {
        if ($("orch-kpis")) $("orch-kpis").innerHTML = `<div class="kpi"><div class="kpi-meta">Orchestrator unavailable: ${esc(err.message)}</div></div>`;
      }
    }
    if ($("btn-orch-refresh")) $("btn-orch-refresh").addEventListener("click", refreshOrchestration);
    async function refreshDreamMode() {
      try {
        const ov = await api("api/deck/dream/overview");
        const pre = ov.preflight || {};
        const aud = pre.audit_rotation || {};
        $("dream-kpis").innerHTML = [
          ["Learning State", String(ov.state || "AWAKE"), ov.enabled ? (ov.pause_reason || "enabled") : "DISABLED"],
          ["Idle Duration", `${Math.round(ov.idle_duration_seconds || 0)}s`, `Required: ${ov.min_idle_seconds || 1200}s`],
          ["Current Model", String(ov.current_model || "unknown"), `Candidates: ${(ov.candidate_models || []).length}`],
          ["Daily Budget / Energy", `${Math.round(ov.daily_runtime_seconds || 0)}s / ${ov.max_daily_seconds || 1800}s`, `${Number(ov.energy_wh_total || 0).toFixed(3)} Wh · Preempt: ${ov.last_preemption_ms || 0} ms`],
        ].map(([l, v, m]) => `<div class="kpi"><div class="kpi-label">${esc(l)}</div><div class="kpi-val">${esc(v)}</div><div class="kpi-meta">${esc(m)}</div></div>`).join("");
        $("dream-lease-badge").textContent = `${(ov.active_leases || []).length} lease(s)`;
        $("dream-audit-badge").textContent = aud.rotation_needed ? "AUDIT ROTATION NEEDED" : "AUDIT BOUNDED OK";
        const jobs = ov.recent_jobs || [];
        $("dream-jobs-tbody").innerHTML = jobs.length
          ? jobs.slice(0, 8).map((j) => `<tr><td class="mono">${esc(j.specialist)}<div class="kpi-meta">${esc(j.candidate_model)} · ${esc(j.device_mode)}</div></td><td>${esc(j.state)} (${esc(String(j.progress_pct ?? 0))}%)</td><td class="mono">L:${esc(String(j.train_loss ?? "-"))} / V:${esc(String(j.val_score ?? "-"))}</td><td class="mono">ETA:${esc(String(j.eta_seconds ?? "-"))}s · ${esc(String(j.energy_wh ?? 0))}Wh · CPU:${esc(String(j.cpu_pct ?? 0))}% GPU:${esc(String(j.gpu_pct ?? 0))}%</td></tr>`).join("")
          : `<tr><td colspan="4" style="color:var(--text-muted);">No verified Dream Mode training jobs recorded yet.</td></tr>`;
        const hw = ov.hardware || {};
        const blockers = pre.blockers || [];
        $("dream-hw-gates").innerHTML = [
          ["Serving Host", String(hw.serving_host || "controller-node")],
          ["Workstation GPU", String(hw.workstation_gpu || "workstation-node GTX 970 reserved")],
          ["Pilot Resource Caps", `${pre.resource_limits?.cpu_cores || 1} CPU core · ${pre.resource_limits?.max_ram_mib || 512} MiB RAM · ${pre.resource_limits?.max_run_seconds || 600}s/run`],
          ["Preflight Blockers", blockers.length ? blockers.join("; ") : "Ready when idle & scheduled"],
        ].map(([l, m]) => `<div class="kpi"><div class="kpi-label">${esc(l)}</div><div class="kpi-meta">${esc(m)}</div></div>`).join("");
        const exps = ov.improvement_history || [];
        $("dream-exps-tbody").innerHTML = exps.length
          ? exps.slice(0, 8).map((e) => `<tr><td class="mono">${esc(e.specialist)}</td><td class="mono">${esc(String(e.baseline_score))} → ${esc(String(e.candidate_score))}</td><td class="mono">${Number(e.delta_pct || 0) >= 0 ? "+" : ""}${esc(String(e.delta_pct))}%</td><td>${e.promoted ? "yes" : "no (approval-gated)"}</td></tr>`).join("")
          : `<tr><td colspan="4" style="color:var(--text-muted);">No completed evaluation experiments yet.</td></tr>`;
        const ckpts = ov.checkpoints || [];
        $("dream-ckpts-tbody").innerHTML = ckpts.length
          ? ckpts.slice(0, 8).map((c) => `<tr><td class="mono">${esc(c.checkpoint_id)}</td><td class="mono">${esc(String(c.step))}</td><td class="mono">${esc(String(c.train_loss ?? "-"))} / ${esc(String(c.val_score ?? "-"))}</td><td>${esc(c.reason)}</td></tr>`).join("")
          : `<tr><td colspan="4" style="color:var(--text-muted);">No checkpoints saved yet.</td></tr>`;
      } catch (err) {
        if ($("dream-control-msg")) $("dream-control-msg").textContent = `Dream Mode refresh error: ${err.message}`;
      }
    }
    async function sendDreamControl(action, needConfirm = false) {
      if (needConfirm && !window.confirm(`Confirm Dream Mode action: ${action}?`)) return;
      try {
        const res = await api("api/deck/dream/control", { method: "POST", body: JSON.stringify({ action, confirm: true }) });
        $("dream-control-msg").textContent = `Dream Mode ${res.action} applied -> state=${res.state} (enabled=${res.enabled}).`;
        refreshDreamMode();
      } catch (err) {
        $("dream-control-msg").textContent = `Dream Mode ${action} failed: ${err.message}`;
      }
    }
    if ($("btn-dream-refresh")) $("btn-dream-refresh").addEventListener("click", refreshDreamMode);
    if ($("btn-dream-pause")) $("btn-dream-pause").addEventListener("click", () => sendDreamControl("pause", false));
    if ($("btn-dream-resume")) $("btn-dream-resume").addEventListener("click", () => sendDreamControl("resume", false));
    if ($("btn-dream-disable")) $("btn-dream-disable").addEventListener("click", () => sendDreamControl("disable", true));

    // --- Phase 14A: Native Agent Workforce & Free-Only OpenRouter Provider UI ---
    let activeWfCategory = "all";
    async function refreshWorkforce() {
      if (!$("workforce-cards-grid")) return;
      try {
        const q = $("workforce-search")?.value || "";
        const wf = await api(`api/deck/agents/workforce?q=${encodeURIComponent(q)}&category=${encodeURIComponent(activeWfCategory)}`);
        const c = wf.counts || {};
        $("workforce-kpis").innerHTML = [
          ["Native Local Agents", String(c.native_local ?? 0), `${wf.total_native_agents ?? 0} registered profiles`],
          ["External Adapters", String(c.external_adapter ?? 0), "Single ControllerNode orchestrator"],
          ["Cloud Free Providers", String(c.cloud_provider ?? 0), "Local default · Paid blocked"],
          ["Disabled / Unavailable", String(c.disabled_unavailable ?? 0), "Honest fail-closed state"],
        ].map(([l, v, m]) => `<div class="kpi"><div class="kpi-label">${esc(l)}</div><div class="kpi-val">${esc(v)}</div><div class="kpi-meta">${esc(m)}</div></div>`).join("");
        const cards = wf.cards || [];
        $("workforce-cards-grid").innerHTML = cards.length
          ? cards.map((a) => {
              const badgeCls = a.category === "native_local" ? "ok" : (a.category === "disabled_unavailable" ? "warn" : "");
              const ev = a.last_run_id ? `${a.last_run_id} (${a.last_verified ? "verified" : "unverified"})` : "no runs yet";
              return `<div class="card span-4"><div class="card-head"><div class="card-title">${esc(a.name)}</div><span class="pill ${badgeCls}">${esc(a.operating_mode)} · ${esc(a.status)}</span></div><div style="font-size:12px; color:var(--text-muted); margin-bottom:6px;">${esc(a.role)}</div><div class="mono" style="font-size:11px; line-height:1.5;">Node: ${esc(a.node)} · Queue: ${esc(String(a.queue_depth ?? 0))}<br/>Model: ${esc(a.running_model)}<br/>Hardware: ${esc(a.hardware)}<br/>Task: ${esc(a.current_task)} · Avail: ${esc(a.availability)}<br/>Evidence: ${esc(ev)} · Cost: $${esc(Number(a.cost_usd || 0).toFixed(4))}${a.disabled_reason ? `<br/>Reason: ${esc(a.disabled_reason)}` : ""}</div></div>`;
            }).join("")
          : `<div class="card span-12" style="color:var(--text-muted);">No agents or capabilities match current search/filter.</div>`;
        const runs = wf.recent_runs || [];
        $("native-runs-tbody").innerHTML = runs.length
          ? runs.slice(0, 8).map((r) => `<tr><td class="mono">${esc(r.run_id)}</td><td>${esc(r.slug)} · ${esc(r.task_kind)}</td><td class="mono">${esc(r.model_used)}</td><td class="mono">${r.verified ? "VERIFIED" : "UNVERIFIED"} · $${esc(Number(r.cost_usd || 0).toFixed(4))} (${esc(String(r.latency_ms))}ms)</td></tr>`).join("")
          : `<tr><td colspan="4" style="color:var(--text-muted);">No local native runs recorded yet. Dispatch a low-risk local task to verify.</td></tr>`;
      } catch (err) {
        if ($("workforce-kpis")) $("workforce-kpis").innerHTML = `<div class="kpi"><div class="kpi-meta">Workforce unavailable: ${esc(err.message)}</div></div>`;
      }
    }
    async function refreshProviders() {
      if (!$("provider-catalog-tbody")) return;
      try {
        const mod = $("provider-modality-filter")?.value || "";
        const pv = await api(`api/deck/providers/overview?modality=${encodeURIComponent(mod)}`);
        const cat = pv.openrouter_free_catalog || {};
        const ted = pv.ted_usage || {};
        const orItem = (pv.providers || []).find((p) => p.kind === "openrouter") || {};
        $("provider-summary-kpis").innerHTML = [
          ["OpenRouter State", String(orItem.connection_state || "unknown"), orItem.credential_present ? `key present (${orItem.credential_source})` : "no key"],
          ["Dynamic Free Catalog", String(cat.total_free_models ?? 0), `Modalities: ${(cat.supported_modalities || []).join(", ") || "refresh needed"}`],
          ["Observed Free Model", String(orItem.observed_model_id || "none"), "Remote catalog ≠ local GGUF"],
          ["TED Free Usage", `${ted.requests_today ?? 0}/${ted.daily_limit ?? 40} today`, `$${Number(ted.total_cost_usd || 0).toFixed(4)} spent · paid blocked`],
        ].map(([l, v, m]) => `<div class="kpi"><div class="kpi-label">${esc(l)}</div><div class="kpi-val">${esc(v)}</div><div class="kpi-meta">${esc(m)}</div></div>`).join("");
        const models = cat.models || [];
        $("provider-catalog-tbody").innerHTML = models.length
          ? models.slice(0, 20).map((m) => `<tr><td class="mono">${esc(m.id)}</td><td class="mono">${esc(String(m.context_length || 0))}</td><td class="mono">${esc((m.input_modalities || []).join(","))}</td><td>${m.supports_tools ? "tools " : ""}${m.supports_reasoning ? "reasoning" : "text"}</td><td><span class="pill ok">$0.00 verified</span></td></tr>`).join("")
          : `<tr><td colspan="5" style="color:var(--text-muted);">Catalog not yet refreshed. Click "Refresh Free Catalog" to query verified zero-price OpenRouter models.</td></tr>`;
      } catch (err) {
        if ($("provider-status-msg")) $("provider-status-msg").textContent = `Provider overview unavailable: ${err.message}`;
      }
    }
    if ($("workforce-search")) $("workforce-search").addEventListener("input", refreshWorkforce);
    document.querySelectorAll("[data-wf-cat]").forEach((btn) => {
      btn.addEventListener("click", () => {
        activeWfCategory = btn.getAttribute("data-wf-cat") || "all";
        document.querySelectorAll("[data-wf-cat]").forEach((b) => b.classList.toggle("primary", b === btn));
        refreshWorkforce();
      });
    });
    if ($("btn-workforce-refresh")) $("btn-workforce-refresh").addEventListener("click", refreshWorkforce);
    if ($("provider-modality-filter")) $("provider-modality-filter").addEventListener("change", refreshProviders);
    if ($("btn-provider-refresh")) $("btn-provider-refresh").addEventListener("click", async () => {
      $("provider-status-msg").textContent = "Refreshing OpenRouter free-only catalog...";
      try {
        const res = await api("api/deck/providers/refresh", { method: "POST", body: JSON.stringify({}) });
        $("provider-status-msg").textContent = res.ok ? `Refreshed ${res.free_models_count} verified zero-price models (openrouter/free=${res.has_openrouter_free_router}).` : `Catalog refresh failed (${res.error}); staying local.`;
        refreshProviders();
        refreshWorkforce();
      } catch (err) { $("provider-status-msg").textContent = `Refresh failed: ${err.message}`; }
    });
    if ($("btn-provider-test")) $("btn-provider-test").addEventListener("click", async () => {
      $("provider-status-msg").textContent = "Sending authorized synthetic zero-charge prompt to openrouter/free...";
      try {
        const res = await api("api/deck/providers/test-synthetic", { method: "POST", body: JSON.stringify({ model: "openrouter/free" }) });
        $("provider-status-msg").textContent = res.ok ? `VERIFIED $0.00 · observed_model=${res.observed_model} · latency=${res.latency_ms}ms · reply=${res.reply}` : `Fallback to local (${res.reason || res.fallback_action}) · charge=$${res.charge_usd ?? 0}`;
        refreshProviders();
      } catch (err) { $("provider-status-msg").textContent = `Synthetic test blocked/failed: ${err.message}`; }
    });
    if ($("local-agent-exec-form")) $("local-agent-exec-form").addEventListener("submit", async (e) => {
      e.preventDefault();
      const kind = $("local-exec-task").value;
      const val = ($("local-exec-input").value || "").trim();
      const payload = kind === "test_selection" ? { changed_files: [val || "candidate/solomonprime/agent_registry.py"] }
        : (kind === "document_retrieval" ? { query: val || "Solomon Prime", limit: 5 }
        : (kind === "scoped_planning" ? { goal: val || "Verify local fleet health" } : {}));
      $("local-exec-result").textContent = `Executing ${kind} locally (cloud disabled)...`;
      try {
        const res = await api("api/deck/agents/execute", { method: "POST", body: JSON.stringify({ task_kind: kind, payload, allow_cloud: false }) });
        $("local-exec-result").textContent = `run_id=${res.run_id} · agent=${res.slug} · verified=${res.verified} (${res.verifier}) · cloud_used=${res.cloud_used} · cost=$${res.cost_usd} · sha256=${String(res.evidence_digest || "").slice(0, 16)}...`;
        refreshWorkforce();
      } catch (err) { $("local-exec-result").textContent = `Local execution failed: ${err.message}`; }
    });

    async function refreshWorkerSessions() {
      if (!$("worker-sessions-grid")) return;
      try {
        const res = await api("api/deck/sessions");
        const list = res.sessions || [];
        if (!list.length) {
          $("worker-sessions-grid").innerHTML = `<div class="card span-12" style="color:var(--text-muted);">No authorized live worker sessions registered for owner '${esc(res.owner || "unknown")}'. (Sample/fabricated sessions disabled.)</div>`;
          return;
        }
        $("worker-sessions-grid").innerHTML = list.map((s) => {
          const acts = new Set(s.supported_actions || []);
          const valBadge = s.validation_result ? `${s.validation_result.decision} (${s.validation_result.reviewer_agent})` : "unverified";
          const pendCount = (s.pending_approvals || []).length;
          const lineage = `${s.parent_session_id ? "parent:" + s.parent_session_id : "root"}${(s.child_session_ids || []).length ? " · children:" + s.child_session_ids.join(",") : ""}`;
          const btns = [
            acts.has("followup") ? `<button class="btn sm" data-ses-act="followup" data-ses-id="${esc(s.session_id)}">Instruct</button>` : "",
            acts.has("pause") ? `<button class="btn sm" data-ses-act="pause" data-ses-id="${esc(s.session_id)}">Pause</button>` : "",
            acts.has("resume") ? `<button class="btn sm" data-ses-act="resume" data-ses-id="${esc(s.session_id)}">Resume</button>` : "",
            acts.has("checkpoint") ? `<button class="btn sm" data-ses-act="checkpoint" data-ses-id="${esc(s.session_id)}">Checkpoint</button>` : "",
            acts.has("cancel") ? `<button class="btn sm" data-ses-act="cancel" data-ses-id="${esc(s.session_id)}">Cancel</button>` : "",
          ].filter(Boolean).join(" ");
          return `<div class="card span-6">
            <div class="card-head"><div class="card-title">${esc(s.agent_name)} (${esc(s.agent_role)})</div><span class="pill ${s.lease_active ? "ok" : "warn"}">${esc(s.capability_mode)} · ${esc(s.state)}</span></div>
            <div class="mono" style="font-size:11px; line-height:1.55;">
              Session: ${esc(s.session_id)} · Provider/Model: ${esc(s.provider)} / ${esc(s.model)}<br/>
              Active Task: ${esc(s.active_task)} · Lineage: ${esc(lineage)}<br/>
              Instructions: ${esc(s.current_instructions || "none")}<br/>
              Resources: ${esc(typeof s.resource_utilization === "object" ? JSON.stringify(s.resource_utilization) : String(s.resource_utilization))} · Tokens: ${esc(String(s.tokens_used))} · Cost: ${esc(String(s.cost_usd))}<br/>
              Validation: ${esc(valBadge)} · Pending Approvals: ${esc(String(pendCount))} · Checkpoint: ${esc(s.checkpoint_ref || "none")}<br/>
              Last Activity: ${esc(s.last_meaningful_activity)}${s.blocker ? `<br/>Blocker: ${esc(s.blocker)}` : ""}
            </div>
            <div class="chips" style="margin-top:8px;">${btns || '<span class="kpi-meta">Observe-only adapter (no mutation controls supported)</span>'}</div>
          </div>`;
        }).join("");
        $("worker-sessions-grid").querySelectorAll("[data-ses-act]").forEach((btn) => {
          btn.addEventListener("click", async () => {
            const act = btn.getAttribute("data-ses-act");
            const sid = btn.getAttribute("data-ses-id");
            let msg = "";
            if (act === "followup") {
              msg = window.prompt(`Additional instruction for ${sid}:`) || "";
              if (!msg.trim()) return;
            }
            try {
              const r = await api(`api/deck/sessions/${encodeURIComponent(sid)}/action`, {
                method: "POST",
                body: JSON.stringify({ action: act, message: msg }),
              });
              $("worker-session-action-msg").textContent = `Session ${sid} action '${act}' -> ok=${r.ok} state=${r.session?.state || "unknown"}`;
              refreshWorkerSessions();
            } catch (err) {
              $("worker-session-action-msg").textContent = `Action '${act}' rejected: ${err.message}`;
            }
          });
        });
      } catch (err) {
        $("worker-sessions-grid").innerHTML = `<div class="card span-12" style="color:var(--text-muted);">Worker sessions unavailable: ${esc(err.message)}</div>`;
      }
    }

    async function refreshGovernance() {
      if (!$("governance-validations-tbody")) return;
      try {
        const g = await api("api/deck/governance");
        const vals = g.validations || [];
        $("governance-validations-tbody").innerHTML = vals.length
          ? vals.slice(0, 8).map((v) => `<tr><td class="mono">${esc(v.validation_id)}<div class="kpi-meta">${esc(v.scope)}</div></td><td class="mono">#${esc(String(v.issue_number))} · ${esc(v.candidate_revision)}</td><td class="mono">${esc(v.reviewer_agent)} ${v.independent_reviewer_verified ? "(indep)" : "(self!)"}</td><td><span class="pill ${v.decision === "PASS" ? "ok" : "warn"}">${esc(v.decision)}</span></td></tr>`).join("")
          : `<tr><td colspan="4" style="color:var(--text-muted);">No independent validation runs recorded yet.</td></tr>`;
        const apprs = g.owner_approvals || [];
        $("governance-approvals-tbody").innerHTML = apprs.length
          ? apprs.slice(0, 8).map((a) => {
              const acts = a.state === "pending"
                ? `<button class="btn sm primary" data-gov-act="approve" data-aid="${esc(a.approval_id)}" data-dig="${esc(a.action_digest)}" data-sid="${esc(a.session_id)}">Approve</button> <button class="btn sm" data-gov-act="reject" data-aid="${esc(a.approval_id)}">Reject</button>`
                : `<span class="kpi-meta">${esc(a.outcome || a.state)}</span>`;
              return `<tr><td class="mono">${esc(a.approval_id)}</td><td>${esc(a.target)}<div class="kpi-meta">$${esc(Number(a.max_cost_usd || 0).toFixed(2))} · ${esc(a.revision)}</div></td><td><span class="nav-badge">${esc(a.state)}</span></td><td>${acts}</td></tr>`;
            }).join("")
          : `<tr><td colspan="4" style="color:var(--text-muted);">No owner approval requests recorded.</td></tr>`;
        $("governance-approvals-tbody").querySelectorAll("[data-gov-act]").forEach((btn) => {
          btn.addEventListener("click", async () => {
            const dec = btn.getAttribute("data-gov-act");
            const aid = btn.getAttribute("data-aid");
            let conf = "";
            if (dec === "approve") {
              conf = window.prompt(`Type exact confirmation phrase: APPROVE ${aid}`) || "";
              if (!conf.trim()) return;
            }
            try {
              const r = await api("api/deck/governance/owner-decision", {
                method: "POST",
                body: JSON.stringify({
                  decision: dec,
                  approval_id: aid,
                  confirmation_text: conf,
                  action_digest: btn.getAttribute("data-dig") || "",
                  session_id: btn.getAttribute("data-sid") || "",
                }),
              });
              $("governance-action-msg").textContent = `Approval ${aid} -> ${JSON.stringify(r)}`;
              refreshGovernance();
            } catch (err) {
              $("governance-action-msg").textContent = `Owner decision rejected: ${err.message}`;
            }
          });
        });
      } catch (err) {
        if ($("governance-action-msg")) $("governance-action-msg").textContent = `Governance unavailable: ${err.message}`;
      }
    }

    if ($("btn-sessions-refresh")) $("btn-sessions-refresh").addEventListener("click", refreshWorkerSessions);
    if ($("btn-governance-refresh")) $("btn-governance-refresh").addEventListener("click", refreshGovernance);

    refreshMemoryContext();
    refreshOrchestration();
    refreshDreamMode();
    refreshWorkforce();
    refreshProviders();
    refreshWorkerSessions();
    refreshGovernance();
  }

  const initialView = params.get("view") || (window.location.hash ? window.location.hash.slice(1) : "overview");
  const initialTheme = params.get("theme");
  wireEvents();
  refreshEdge();
  refreshAll().then(() => {
    if (initialTheme && ["command", "dark", "light"].includes(initialTheme)) applyTheme(initialTheme, false);
    if (initialView && document.getElementById(`view-${initialView}`)) switchView(initialView);
  });
})();

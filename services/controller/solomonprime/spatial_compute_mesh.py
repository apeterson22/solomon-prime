"""Distributed Spatial Compute Mesh & Scaled Knowledge Brain Replication.

Spreads spatial 3D/4D wall fusion, sonic deconvolution, RF/Wi-Fi wavelength tomography,
and Knowledge Brain vector/replica scaling cleanly across SolomonPrime cluster nodes:
  - primary_brain   (authoritative local-SSD SQLite WAL + mobile/tablet sync)
  - secondary_brain (read-scaling replica + failover controller)
  - spatial_compute (GPU/CPU worker for heavy multi-node wall fusion & vector reindexing)
  - edge_collector  (phones & barn tablets collecting sonic/Wi-Fi/GPS/depth observations)

Phase 10B/10C rules enforced strictly:
  - Active SQLite WAL on local SSD only (never SMB/CIFS/NFS).
  - Strict provenance honesty: every wall segment records its sensor source & confidence.
  - Zero hardcoded hostnames, LAN IPs, serials, or credentials.
"""

from __future__ import annotations

import hashlib
import json
import math
import sqlite3
import statistics
import time
import uuid
from dataclasses import dataclass
from pathlib import Path
from typing import Any

CLUSTER_NODE_TIERS = frozenset(
    {"primary_brain", "secondary_brain", "spatial_compute", "edge_collector"}
)

WALL_PROVENANCE_WEIGHTS: dict[str, float] = {
    "depth_lidar": 1.00,
    "manual_trace": 0.95,
    "sonic_echo": 0.72,
    "wifi_attenuation": 0.48,
    "property_gps_boundary": 0.85,
}

JOB_TIER_PREFERENCE: dict[str, tuple[str, ...]] = {
    "wall_fusion_solver": ("spatial_compute", "secondary_brain", "primary_brain"),
    "rf_tomography": ("spatial_compute", "secondary_brain", "primary_brain"),
    "sonic_deconvolution": ("spatial_compute", "secondary_brain", "primary_brain"),
    "vector_reindex": ("spatial_compute", "secondary_brain", "primary_brain"),
    "knowledge_read_shard": ("secondary_brain", "primary_brain"),
    "replica_sync": ("secondary_brain", "primary_brain"),
    "authoritative_write": ("primary_brain",),
    "sensor_capture": ("edge_collector",),
}


def _assert_local_ssd_path(path: Path) -> None:
    low = str(path).lower()
    if any(tok in low for tok in ("//", "/mnt/smb", "/mnt/cifs", "smb://", "cifs://")):
        raise ValueError(f"SQLite WAL must reside on local SSD only (rejected: {path})")


@dataclass(frozen=True)
class ComputeNodeDescriptor:
    node_id: str
    tier: str
    cpu_cores: int = 4
    gpu_vram_mb: int = 0
    gpu_busy_pct: float = 0.0
    healthy: bool = True
    endpoint_ref: str = ""
    last_heartbeat_s: float = 0.0


class DistributedSpatialBrainMesh:
    """Manages 4D wireframe wall fusion, distributed compute sharding, and secondary brain deltas."""

    def __init__(self, db_path: Path | str) -> None:
        self.db_path = Path(db_path)
        _assert_local_ssd_path(self.db_path)
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self._init_db()

    def _connect(self) -> sqlite3.Connection:
        conn = sqlite3.connect(str(self.db_path), timeout=10.0)
        conn.row_factory = sqlite3.Row
        conn.execute("PRAGMA journal_mode=WAL;")
        conn.execute("PRAGMA synchronous=NORMAL;")
        return conn

    def _init_db(self) -> None:
        with self._connect() as conn:
            conn.executescript(
                """
                CREATE TABLE IF NOT EXISTS compute_nodes (
                    node_id TEXT PRIMARY KEY,
                    tier TEXT NOT NULL,
                    cpu_cores INTEGER NOT NULL,
                    gpu_vram_mb INTEGER NOT NULL,
                    gpu_busy_pct REAL NOT NULL,
                    healthy INTEGER NOT NULL,
                    endpoint_ref TEXT NOT NULL,
                    last_heartbeat_s REAL NOT NULL
                );
                CREATE TABLE IF NOT EXISTS wireframe_walls_4d (
                    seq INTEGER PRIMARY KEY AUTOINCREMENT,
                    wall_id TEXT UNIQUE NOT NULL,
                    label TEXT NOT NULL,
                    zone TEXT NOT NULL,
                    x1 REAL NOT NULL,
                    y1 REAL NOT NULL,
                    x2 REAL NOT NULL,
                    y2 REAL NOT NULL,
                    base_z REAL NOT NULL,
                    height_z REAL NOT NULL,
                    provenance TEXT NOT NULL,
                    confidence REAL NOT NULL,
                    material_hint TEXT NOT NULL,
                    source_node TEXT NOT NULL,
                    gps_lat REAL,
                    gps_lon REAL,
                    detail_note TEXT NOT NULL,
                    observed_at_s REAL NOT NULL,
                    fused INTEGER NOT NULL DEFAULT 0
                );
                CREATE INDEX IF NOT EXISTS idx_walls_zone_time
                    ON wireframe_walls_4d(zone, observed_at_s);
                CREATE TABLE IF NOT EXISTS signal_motion_samples (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    node_id TEXT NOT NULL,
                    target_key TEXT NOT NULL,
                    zone TEXT NOT NULL,
                    rssi_dbm REAL,
                    emf_ut REAL,
                    acoustic_db REAL,
                    vibration_g REAL,
                    x_m REAL,
                    y_m REAL,
                    z_m REAL,
                    observed_at_s REAL NOT NULL
                );
                CREATE INDEX IF NOT EXISTS idx_motion_time
                    ON signal_motion_samples(observed_at_s);
                """
            )

    def register_compute_node(
        self,
        *,
        node_id: str,
        tier: str,
        cpu_cores: int = 4,
        gpu_vram_mb: int = 0,
        gpu_busy_pct: float = 0.0,
        healthy: bool = True,
        endpoint_ref: str = "",
        now: float | None = None,
    ) -> dict[str, Any]:
        clean_tier = tier.strip().lower()
        if clean_tier not in CLUSTER_NODE_TIERS:
            raise ValueError(f"Unsupported cluster tier '{tier}'; expected one of {sorted(CLUSTER_NODE_TIERS)}")
        ts = float(now if now is not None else time.time())
        with self._connect() as conn:
            conn.execute(
                """
                INSERT INTO compute_nodes (node_id, tier, cpu_cores, gpu_vram_mb, gpu_busy_pct, healthy, endpoint_ref, last_heartbeat_s)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(node_id) DO UPDATE SET
                    tier=excluded.tier,
                    cpu_cores=excluded.cpu_cores,
                    gpu_vram_mb=excluded.gpu_vram_mb,
                    gpu_busy_pct=excluded.gpu_busy_pct,
                    healthy=excluded.healthy,
                    endpoint_ref=excluded.endpoint_ref,
                    last_heartbeat_s=excluded.last_heartbeat_s
                """,
                (
                    node_id.strip(),
                    clean_tier,
                    max(1, int(cpu_cores)),
                    max(0, int(gpu_vram_mb)),
                    max(0.0, min(100.0, float(gpu_busy_pct))),
                    1 if healthy else 0,
                    endpoint_ref.strip(),
                    ts,
                ),
            )
        return self.list_compute_nodes_map()[node_id.strip()]

    def list_compute_nodes(self) -> list[dict[str, Any]]:
        with self._connect() as conn:
            rows = conn.execute("SELECT * FROM compute_nodes ORDER BY tier, node_id").fetchall()
        return [
            {
                "node_id": r["node_id"],
                "tier": r["tier"],
                "cpu_cores": int(r["cpu_cores"]),
                "gpu_vram_mb": int(r["gpu_vram_mb"]),
                "gpu_busy_pct": float(r["gpu_busy_pct"]),
                "healthy": bool(r["healthy"]),
                "endpoint_ref": r["endpoint_ref"],
                "last_heartbeat_s": float(r["last_heartbeat_s"]),
            }
            for r in rows
        ]

    def list_compute_nodes_map(self) -> dict[str, dict[str, Any]]:
        return {n["node_id"]: n for n in self.list_compute_nodes()}

    def plan_compute_dispatch(
        self,
        job_kind: str,
        *,
        max_stale_seconds: float = 180.0,
        now: float | None = None,
    ) -> dict[str, Any]:
        """Selects the optimal healthy cluster node for a spatial/knowledge job.

        Protects primary_brain VRAM when a dedicated spatial_compute GPU/CPU node is available,
        and routes read/replica workloads to secondary_brain nodes for horizontal scaling.
        """
        tiers = JOB_TIER_PREFERENCE.get(job_kind)
        if not tiers:
            raise ValueError(f"Unknown spatial compute job_kind '{job_kind}'")
        ts = float(now if now is not None else time.time())
        nodes = [
            n
            for n in self.list_compute_nodes()
            if n["healthy"] and (ts - n["last_heartbeat_s"]) <= max_stale_seconds
        ]
        for preferred_tier in tiers:
            candidates = [n for n in nodes if n["tier"] == preferred_tier]
            if not candidates:
                continue
            # Prefer highest available headroom (free GPU VRAM + CPU cores - GPU busy penalty)
            best = max(
                candidates,
                key=lambda n: (
                    (n["gpu_vram_mb"] * (1.0 - n["gpu_busy_pct"] / 100.0)) + n["cpu_cores"] * 256.0
                ),
            )
            return {
                "ok": True,
                "job_kind": job_kind,
                "assigned_node_id": best["node_id"],
                "assigned_tier": best["tier"],
                "fallback_used": preferred_tier != tiers[0],
                "candidate_count": len(candidates),
            }
        return {
            "ok": False,
            "job_kind": job_kind,
            "assigned_node_id": None,
            "assigned_tier": None,
            "reason": "NO_HEALTHY_COMPUTE_NODE",
        }

    def upsert_wall_segment(
        self,
        *,
        label: str,
        zone: str,
        x1: float,
        y1: float,
        x2: float,
        y2: float,
        provenance: str,
        confidence: float,
        source_node: str,
        base_z: float = 0.0,
        height_z: float = 2.6,
        material_hint: str = "UNKNOWN",
        gps_lat: float | None = None,
        gps_lon: float | None = None,
        detail_note: str = "",
        wall_id: str | None = None,
        observed_at_s: float | None = None,
        fused: bool = False,
    ) -> dict[str, Any]:
        prov = provenance.strip().lower()
        if prov not in WALL_PROVENANCE_WEIGHTS:
            raise ValueError(f"Unsupported wall provenance '{provenance}'")
        wid = (wall_id or f"wall-{uuid.uuid4().hex[:10]}").strip()
        ts = float(observed_at_s if observed_at_s is not None else time.time())
        conf = max(0.05, min(1.0, float(confidence)))
        with self._connect() as conn:
            conn.execute(
                """
                INSERT INTO wireframe_walls_4d
                    (wall_id, label, zone, x1, y1, x2, y2, base_z, height_z, provenance, confidence,
                     material_hint, source_node, gps_lat, gps_lon, detail_note, observed_at_s, fused)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(wall_id) DO UPDATE SET
                    label=excluded.label,
                    zone=excluded.zone,
                    x1=excluded.x1, y1=excluded.y1, x2=excluded.x2, y2=excluded.y2,
                    base_z=excluded.base_z, height_z=excluded.height_z,
                    provenance=excluded.provenance, confidence=excluded.confidence,
                    material_hint=excluded.material_hint, source_node=excluded.source_node,
                    gps_lat=excluded.gps_lat, gps_lon=excluded.gps_lon,
                    detail_note=excluded.detail_note, observed_at_s=excluded.observed_at_s,
                    fused=excluded.fused
                """,
                (
                    wid,
                    label.strip(),
                    zone.strip() or "House",
                    float(x1),
                    float(y1),
                    float(x2),
                    float(y2),
                    float(base_z),
                    max(0.2, float(height_z)),
                    prov,
                    conf,
                    material_hint.strip() or "UNKNOWN",
                    source_node.strip() or "edge-node",
                    gps_lat,
                    gps_lon,
                    detail_note.strip(),
                    ts,
                    1 if fused else 0,
                ),
            )
            row = conn.execute("SELECT * FROM wireframe_walls_4d WHERE wall_id = ?", (wid,)).fetchone()
        return self._row_to_wall(row)

    @staticmethod
    def _row_to_wall(r: sqlite3.Row) -> dict[str, Any]:
        return {
            "seq": int(r["seq"]),
            "wall_id": r["wall_id"],
            "label": r["label"],
            "zone": r["zone"],
            "x1": float(r["x1"]),
            "y1": float(r["y1"]),
            "x2": float(r["x2"]),
            "y2": float(r["y2"]),
            "base_z": float(r["base_z"]),
            "height_z": float(r["height_z"]),
            "provenance": r["provenance"],
            "confidence": float(r["confidence"]),
            "material_hint": r["material_hint"],
            "source_node": r["source_node"],
            "gps_lat": r["gps_lat"],
            "gps_lon": r["gps_lon"],
            "detail_note": r["detail_note"],
            "observed_at_s": float(r["observed_at_s"]),
            "fused": bool(r["fused"]),
        }

    def query_4d_snapshot(
        self,
        *,
        at_timestamp_s: float | None = None,
        zone: str | None = None,
    ) -> dict[str, Any]:
        """Returns the exact 4D wireframe map state up to `at_timestamp_s`."""
        clauses: list[str] = []
        params: list[Any] = []
        if at_timestamp_s is not None:
            clauses.append("observed_at_s <= ?")
            params.append(float(at_timestamp_s))
        if zone:
            clauses.append("LOWER(zone) = LOWER(?)")
            params.append(zone.strip())
        where = f"WHERE {' AND '.join(clauses)}" if clauses else ""
        with self._connect() as conn:
            rows = conn.execute(
                f"SELECT * FROM wireframe_walls_4d {where} ORDER BY observed_at_s ASC, seq ASC",
                params,
            ).fetchall()
        walls = [self._row_to_wall(r) for r in rows]
        return {
            "at_timestamp_s": at_timestamp_s,
            "zone": zone,
            "wall_count": len(walls),
            "walls": walls,
        }

    def fuse_multi_node_walls(
        self,
        *,
        zone: str,
        merge_distance_m: float = 0.65,
        now: float | None = None,
    ) -> dict[str, Any]:
        """Merges overlapping/co-located wall observations from multiple phones/barns into fused wireframes."""
        snap = self.query_4d_snapshot(zone=zone)
        raw_walls = [w for w in snap["walls"] if not w["fused"]]
        if len(raw_walls) < 2:
            return {"ok": True, "zone": zone, "fused_created": 0, "raw_count": len(raw_walls)}

        clusters: list[list[dict[str, Any]]] = []
        for w in raw_walls:
            mx = (w["x1"] + w["x2"]) / 2.0
            my = (w["y1"] + w["y2"]) / 2.0
            placed = False
            for cl in clusters:
                cx = sum((item["x1"] + item["x2"]) / 2.0 for item in cl) / len(cl)
                cy = sum((item["y1"] + item["y2"]) / 2.0 for item in cl) / len(cl)
                if math.hypot(mx - cx, my - cy) <= merge_distance_m:
                    cl.append(w)
                    placed = True
                    break
            if not placed:
                clusters.append([w])

        fused_walls: list[dict[str, Any]] = []
        for idx, cl in enumerate(clusters):
            if len(cl) < 2:
                continue
            weights = [
                WALL_PROVENANCE_WEIGHTS.get(item["provenance"], 0.5) * item["confidence"]
                for item in cl
            ]
            w_sum = sum(weights) or 1.0
            fx1 = sum(item["x1"] * wt for item, wt in zip(cl, weights)) / w_sum
            fy1 = sum(item["y1"] * wt for item, wt in zip(cl, weights)) / w_sum
            fx2 = sum(item["x2"] * wt for item, wt in zip(cl, weights)) / w_sum
            fy2 = sum(item["y2"] * wt for item, wt in zip(cl, weights)) / w_sum
            f_height = sum(item["height_z"] * wt for item, wt in zip(cl, weights)) / w_sum
            # Highest-authority provenance wins
            best_prov = max(cl, key=lambda item: WALL_PROVENANCE_WEIGHTS.get(item["provenance"], 0.0))["provenance"]
            combined_conf = min(0.99, 1.0 - math.prod(1.0 - item["confidence"] for item in cl))
            nodes = sorted({item["source_node"] for item in cl})
            fused = self.upsert_wall_segment(
                wall_id=f"fused-{hashlib.sha256(f'{zone}:{idx}:{round(fx1,1)}:{round(fy1,1)}'.encode()).hexdigest()[:10]}",
                label=f"{zone} Fused Wall #{idx + 1}",
                zone=zone,
                x1=fx1,
                y1=fy1,
                x2=fx2,
                y2=fy2,
                height_z=f_height,
                provenance=best_prov,
                confidence=combined_conf,
                material_hint="FUSED_STRUCTURE",
                source_node=",".join(nodes),
                detail_note=f"Fused {len(cl)} observations from {len(nodes)} node(s)",
                observed_at_s=now,
                fused=True,
            )
            fused_walls.append(fused)

        return {
            "ok": True,
            "zone": zone,
            "raw_count": len(raw_walls),
            "fused_created": len(fused_walls),
            "fused_walls": fused_walls,
        }

    def export_replica_delta(self, *, since_seq: int = 0, limit: int = 200) -> dict[str, Any]:
        """Exports deterministic checksummed WAL delta for secondary Knowledge Brain replication."""
        with self._connect() as conn:
            rows = conn.execute(
                "SELECT * FROM wireframe_walls_4d WHERE seq > ? ORDER BY seq ASC LIMIT ?",
                (int(since_seq), max(1, int(limit))),
            ).fetchall()
        walls = [self._row_to_wall(r) for r in rows]
        canonical = json.dumps(walls, sort_keys=True, separators=(",", ":")).encode("utf-8")
        digest = hashlib.sha256(canonical).hexdigest()
        last_seq = walls[-1]["seq"] if walls else int(since_seq)
        return {
            "since_seq": int(since_seq),
            "last_seq": last_seq,
            "count": len(walls),
            "sha256": digest,
            "walls": walls,
        }

    def apply_replica_delta(self, delta: dict[str, Any]) -> dict[str, Any]:
        """Verifies SHA-256 delta integrity and applies idempotently onto a secondary Knowledge Brain."""
        walls = delta.get("walls") or []
        canonical = json.dumps(walls, sort_keys=True, separators=(",", ":")).encode("utf-8")
        computed = hashlib.sha256(canonical).hexdigest()
        expected = str(delta.get("sha256") or "")
        if expected != computed:
            raise ValueError(f"Replica delta SHA-256 mismatch: expected={expected} computed={computed}")
        applied = 0
        for w in walls:
            self.upsert_wall_segment(
                wall_id=w["wall_id"],
                label=w["label"],
                zone=w["zone"],
                x1=w["x1"],
                y1=w["y1"],
                x2=w["x2"],
                y2=w["y2"],
                base_z=w.get("base_z", 0.0),
                height_z=w.get("height_z", 2.6),
                provenance=w["provenance"],
                confidence=w["confidence"],
                material_hint=w.get("material_hint", "UNKNOWN"),
                source_node=w["source_node"],
                gps_lat=w.get("gps_lat"),
                gps_lon=w.get("gps_lon"),
                detail_note=w.get("detail_note", ""),
                observed_at_s=w["observed_at_s"],
                fused=bool(w.get("fused", False)),
            )
            applied += 1
        return {"ok": True, "applied": applied, "sha256": computed}

    # --- Object Reconstruction from Edge/Phone Knowledge Brain Data Points ---

    @staticmethod
    def reconstruct_objects_from_devices(
        devices: list[dict[str, Any]],
        *,
        zone: str | None = None,
    ) -> list[dict[str, Any]]:
        """Reconstructs 3D wireframe object bounding boxes from Knowledge Brain device/object data points."""
        dims_by_type: dict[str, tuple[float, float, float]] = {
            "TV_DISPLAY": (1.20, 0.12, 0.72),
            "WIFI_ROUTER": (0.28, 0.22, 0.14),
            "CONTROLLER_SERVER": (0.45, 0.55, 0.22),
            "AUDIO_SPEAKER": (0.32, 0.28, 0.42),
            "PHONE_NODE": (0.08, 0.16, 0.02),
            "BIOMETRIC_RING": (0.03, 0.03, 0.02),
            "IOT_BEACON": (0.12, 0.12, 0.08),
            "MANUAL_ANCHOR": (0.15, 0.15, 0.15),
        }
        reconstructed: list[dict[str, Any]] = []
        for d in devices:
            dtype = str(d.get("device_type") or "UNKNOWN").upper()
            if dtype == "WIREFRAME_WALL":
                continue
            loc = str(d.get("location_label") or d.get("floor_or_zone") or "House").strip()
            if zone and zone.strip().lower() not in loc.lower():
                continue
            w, dep, h = dims_by_type.get(dtype, (0.35, 0.35, 0.35))
            rf = d.get("rf_metadata") if isinstance(d.get("rf_metadata"), dict) else {}
            x = d.get("x_meters")
            y = d.get("y_meters")
            z = d.get("z_meters")
            has_xyz = x is not None and y is not None
            reconstructed.append(
                {
                    "object_id": str(d.get("device_id") or d.get("display_name") or "obj"),
                    "label": str(d.get("display_name") or "Unnamed Object"),
                    "object_type": dtype,
                    "zone": loc or "House",
                    "position": {
                        "x_m": float(x) if has_xyz else None,
                        "y_m": float(y) if has_xyz else None,
                        "z_m": float(z) if z is not None else (0.8 if has_xyz else None),
                        "calibrated": has_xyz,
                        "provenance": str(d.get("position_provenance") or ("calibrated" if has_xyz else "unlocated_signal")),
                    },
                    "gps": {
                        "lat": rf.get("gps_lat"),
                        "lon": rf.get("gps_lon"),
                        "accuracy_m": rf.get("gps_accuracy_m"),
                    },
                    "wireframe_box_m": {"width": w, "depth": dep, "height": h},
                    "discovered_by": str(d.get("discovered_by") or "edge-node"),
                    "tagged_by": str(d.get("tagged_by") or "edge-node"),
                    "last_seen_at": d.get("last_seen_at"),
                }
            )
        return reconstructed

    # --- Live RF / Sonic / Vibration Signal Motion Tracking ---

    def ingest_signal_sample(
        self,
        *,
        node_id: str,
        target_key: str,
        zone: str = "House",
        rssi_dbm: float | None = None,
        emf_ut: float | None = None,
        acoustic_db: float | None = None,
        vibration_g: float | None = None,
        x_m: float | None = None,
        y_m: float | None = None,
        z_m: float | None = None,
        observed_at_s: float | None = None,
    ) -> dict[str, Any]:
        """Stores a live edge signal observation for 4D RF/acoustic/vibration motion tracking."""
        ts = float(observed_at_s if observed_at_s is not None else time.time())
        with self._connect() as conn:
            conn.execute(
                """
                INSERT INTO signal_motion_samples
                    (node_id, target_key, zone, rssi_dbm, emf_ut, acoustic_db, vibration_g, x_m, y_m, z_m, observed_at_s)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    node_id.strip(),
                    target_key.strip(),
                    zone.strip() or "House",
                    rssi_dbm,
                    emf_ut,
                    acoustic_db,
                    vibration_g,
                    x_m,
                    y_m,
                    z_m,
                    ts,
                ),
            )
            # Prune samples older than 1 hour so WAL stays lean on local SSD
            conn.execute("DELETE FROM signal_motion_samples WHERE observed_at_s < ?", (ts - 3600.0,))
        return {"ok": True, "node_id": node_id.strip(), "target_key": target_key.strip(), "observed_at_s": ts}

    def detect_live_motion_tracks(
        self,
        *,
        window_seconds: float = 120.0,
        rssi_delta_threshold_db: float = 4.5,
        vibration_threshold_g: float = 0.25,
        acoustic_delta_threshold_db: float = 10.0,
        zone: str | None = None,
        now: float | None = None,
    ) -> list[dict[str, Any]]:
        """Detects genuine live motion disturbances from multi-node RF/Wi-Fi RSSI, acoustic, and vibration signals.

        Returns an empty list when signals are steady (never fabricates motion).
        """
        ts = float(now if now is not None else time.time())
        since = ts - max(5.0, float(window_seconds))
        clauses = ["observed_at_s >= ?"]
        params: list[Any] = [since]
        if zone:
            clauses.append("LOWER(zone) = LOWER(?)")
            params.append(zone.strip())
        with self._connect() as conn:
            rows = conn.execute(
                f"SELECT * FROM signal_motion_samples WHERE {' AND '.join(clauses)} ORDER BY observed_at_s ASC",
                params,
            ).fetchall()
        if not rows:
            return []

        # Group by (node_id, target_key) to compute per-link median baselines
        by_link: dict[tuple[str, str], list[sqlite3.Row]] = {}
        for r in rows:
            by_link.setdefault((r["node_id"], r["target_key"]), []).append(r)

        events_by_zone: dict[str, list[dict[str, Any]]] = {}
        for (node_id, target_key), samples in by_link.items():
            rssi_vals = [float(s["rssi_dbm"]) for s in samples if s["rssi_dbm"] is not None]
            ac_vals = [float(s["acoustic_db"]) for s in samples if s["acoustic_db"] is not None]
            rssi_base = statistics.median(rssi_vals) if len(rssi_vals) >= 2 else None
            ac_base = statistics.median(ac_vals) if len(ac_vals) >= 2 else None

            for s in samples:
                triggers: list[str] = []
                score = 0.0
                if rssi_base is not None and s["rssi_dbm"] is not None:
                    delta = abs(float(s["rssi_dbm"]) - rssi_base)
                    if delta >= rssi_delta_threshold_db:
                        triggers.append(f"rf_rssi_delta:{delta:.1f}dB")
                        score = max(score, min(0.95, 0.45 + (delta - rssi_delta_threshold_db) * 0.08))
                if s["vibration_g"] is not None and float(s["vibration_g"]) >= vibration_threshold_g:
                    vg = float(s["vibration_g"])
                    triggers.append(f"vibration:{vg:.2f}g")
                    score = max(score, min(0.98, 0.60 + vg * 0.35))
                if ac_base is not None and s["acoustic_db"] is not None:
                    ad = float(s["acoustic_db"]) - ac_base
                    if ad >= acoustic_delta_threshold_db:
                        triggers.append(f"acoustic_spike:+{ad:.1f}dB")
                        score = max(score, min(0.90, 0.45 + ad * 0.03))
                if triggers:
                    z_name = str(s["zone"])
                    events_by_zone.setdefault(z_name, []).append(
                        {
                            "node_id": node_id,
                            "target_key": target_key,
                            "x_m": float(s["x_m"]) if s["x_m"] is not None else 0.0,
                            "y_m": float(s["y_m"]) if s["y_m"] is not None else 0.0,
                            "z_m": float(s["z_m"]) if s["z_m"] is not None else 1.0,
                            "t_s": float(s["observed_at_s"]),
                            "triggers": triggers,
                            "confidence": round(score, 3),
                        }
                    )

        tracks: list[dict[str, Any]] = []
        for z_name, evs in events_by_zone.items():
            evs.sort(key=lambda e: e["t_s"])
            waypoints = [{"x_m": e["x_m"], "y_m": e["y_m"], "z_m": e["z_m"], "t_s": e["t_s"]} for e in evs]
            dist_total = 0.0
            for a, b in zip(waypoints, waypoints[1:]):
                dist_total += math.hypot(b["x_m"] - a["x_m"], b["y_m"] - a["y_m"])
            dt = max(0.0, waypoints[-1]["t_s"] - waypoints[0]["t_s"])
            speed_mps = round(dist_total / dt, 2) if dt > 0.25 and dist_total > 0.05 else 0.0
            modalities = sorted({t.split(":")[0] for e in evs for t in e["triggers"]})
            nodes = sorted({e["node_id"] for e in evs})
            first_t = waypoints[0]["t_s"]
            track_hash = hashlib.sha256(f"{z_name}:{first_t:.0f}".encode()).hexdigest()[:8]
            tracks.append(
                {
                    "track_id": f"motion-{track_hash}",
                    "zone": z_name,
                    "event_count": len(evs),
                    "contributing_nodes": nodes,
                    "modalities": modalities,
                    "confidence": round(max(e["confidence"] for e in evs), 3),
                    "estimated_speed_mps": speed_mps,
                    "first_seen_s": waypoints[0]["t_s"],
                    "last_seen_s": waypoints[-1]["t_s"],
                    "waypoints": waypoints[-24:],
                }
            )
        return tracks

    def build_4d_house_scene(
        self,
        *,
        brain_devices: list[dict[str, Any]],
        at_timestamp_s: float | None = None,
        zone: str | None = None,
        motion_window_seconds: float = 120.0,
        now: float | None = None,
    ) -> dict[str, Any]:
        """Builds the complete 3D/4D House & Property wireframe scene: walls + objects + live motion + cluster compute."""
        snap = self.query_4d_snapshot(at_timestamp_s=at_timestamp_s, zone=zone)
        walls = snap["walls"]
        objects = self.reconstruct_objects_from_devices(brain_devices, zone=zone)
        motion_tracks = self.detect_live_motion_tracks(
            window_seconds=motion_window_seconds,
            zone=zone,
            now=now,
        )
        t_vals = [w["observed_at_s"] for w in walls] + [m["last_seen_s"] for m in motion_tracks]
        return {
            "zone": zone or "ALL",
            "at_timestamp_s": at_timestamp_s,
            "walls": walls,
            "objects": objects,
            "motion_tracks": motion_tracks,
            "compute_cluster": {
                "nodes": self.list_compute_nodes(),
                "wall_fusion_route": self.plan_compute_dispatch("wall_fusion_solver", now=now),
                "rf_tomography_route": self.plan_compute_dispatch("rf_tomography", now=now),
                "read_shard_route": self.plan_compute_dispatch("knowledge_read_shard", now=now),
            },
            "stats": {
                "walls_total": len(walls),
                "walls_fused": sum(1 for w in walls if w["fused"]),
                "objects_total": len(objects),
                "active_motion_tracks": len(motion_tracks),
                "t_min_s": min(t_vals) if t_vals else None,
                "t_max_s": max(t_vals) if t_vals else None,
            },
        }

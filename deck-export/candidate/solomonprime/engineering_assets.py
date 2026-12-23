"""Non-executing, bounded engineering asset inspection."""
from __future__ import annotations

import json
import struct
from pathlib import Path
from urllib.parse import urlparse

MAX_ASSET_BYTES = 256 * 1024 * 1024
MAX_VERTICES = 5_000_000
SUPPORTED = {".stl", ".obj", ".glb", ".gltf", ".ply", ".blend", ".scad"}


def inspect_asset(path: str | Path) -> dict:
    p = Path(path)
    if p.suffix.lower() not in SUPPORTED or not p.is_file() or p.is_symlink():
        raise ValueError("unsupported, missing or symlinked asset")
    size = p.stat().st_size
    if size <= 0 or size > MAX_ASSET_BYTES:
        raise ValueError("asset size outside configured bounds")
    suffix, result = p.suffix.lower(), {"format": p.suffix.lower()[1:], "bytes": size, "inspection": "metadata_only", "renderable": False}
    with p.open("rb") as f:
        head = f.read(min(size, 2 * 1024 * 1024))
    if suffix == ".glb":
        if len(head) < 20:
            raise ValueError("truncated GLB")
        magic, version, declared = struct.unpack_from("<4sII", head)
        if magic != b"glTF" or version != 2 or declared != size:
            raise ValueError("invalid GLB header")
        chunk_size, chunk_type = struct.unpack_from("<II", head, 12)
        if chunk_type != 0x4E4F534A or chunk_size < 2 or 20 + chunk_size > size:
            raise ValueError("invalid GLB JSON chunk")
        document = json.loads(head[20:20 + chunk_size].decode("utf-8").rstrip(" \0"))
        if not isinstance(document, dict) or not isinstance(document.get("asset"), dict):
            raise ValueError("invalid GLB asset document")
        result.update(version=version, gltf_version=document["asset"].get("version"),
                      mesh_count=len(document.get("meshes", [])), renderable=True)
    elif suffix == ".gltf":
        doc = json.loads(head.decode("utf-8"))
        for entry in doc.get("buffers", []):
            uri = entry.get("uri", "")
            if uri and (urlparse(uri).scheme or uri.startswith(("/", "\\")) or ".." in Path(uri).parts):
                raise ValueError("external or traversing glTF resource is disallowed")
        result.update(version=doc.get("asset", {}).get("version"), renderable=True,
                      mesh_count=len(doc.get("meshes", [])))
    elif suffix == ".obj":
        lines = head.decode("utf-8", "replace").splitlines()
        count = sum(1 for line in lines if line.startswith("v "))
        if count > MAX_VERTICES: raise ValueError("vertex count exceeds bound")
        result.update(vertices=count, renderable=True)
    elif suffix == ".ply":
        if not head.startswith(b"ply\n") or b"end_header" not in head:
            raise ValueError("invalid or incomplete PLY header")
        header = head.split(b"end_header", 1)[0].decode("ascii", "replace")
        result.update(vertices=_ply_vertices(header), renderable=True)
    elif suffix == ".stl":
        if size >= 84:
            tri = struct.unpack_from("<I", head, 80)[0]
            binary_size = 84 + tri * 50
            if binary_size == size:
                result.update(triangles=tri, renderable=True)
            else:
                text = head.decode("ascii", "replace")
                result.update(triangles=text.count("vertex ") // 3, renderable="solid" in text[:256])
        else:
            raise ValueError("truncated STL")
    elif suffix == ".scad":
        result["renderable"] = True  # executable geometry; rendering remains separately sandboxed/reviewed
    return result


def _ply_vertices(header: str) -> int:
    for line in header.splitlines():
        parts = line.split()
        if len(parts) == 3 and parts[:2] == ["element", "vertex"]:
            count = int(parts[2])
            if not 0 <= count <= MAX_VERTICES: raise ValueError("PLY vertex count exceeds bound")
            return count
    return 0

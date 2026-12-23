"""Public-safe SolomonPrime model profile metadata for Command Deck UI display."""

from __future__ import annotations

from typing import Any

MODEL_PROFILES: tuple[dict[str, Any], ...] = (
    {
        "id": "solomonprime-primary",
        "name": "SolomonPrime",
        "base_model_id": "solomonprime-local",
        "description": "Primary local-first coordinating intelligence.",
        "is_active": True,
        "params": {"num_ctx": 16384, "temperature": 0.4},
        "skills": ["health", "gpu", "cost", "knowledge", "hardware", "improvement"],
    },
    {
        "id": "solomon-fast",
        "name": "Solomon Fast",
        "base_model_id": "solomonprime-local",
        "description": "Low-latency local conversational profile.",
        "is_active": True,
        "params": {"num_ctx": 8192, "temperature": 0.3},
        "skills": ["health", "gpu"],
    },
    {
        "id": "solomon-spatial",
        "name": "Solomon Spatial",
        "base_model_id": "solomonprime-local",
        "description": "Spatial topology, passive sensor inventory, and CAD/rover inspection.",
        "is_active": True,
        "params": {"num_ctx": 12288, "temperature": 0.2},
        "skills": ["hardware", "health"],
    },
)

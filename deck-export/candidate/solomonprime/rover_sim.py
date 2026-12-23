"""Deterministic rover navigation benchmark; simulation only, no hardware output."""
from __future__ import annotations

import math
import random


def run_episode(*, seed: int, world: str = "train", steps: int = 240, noise_m: float = 0.03):
    if world not in {"train", "heldout"} or steps < 1 or steps > 5000 or not 0 <= noise_m <= 0.5:
        raise ValueError("invalid rover scenario")
    rng = random.Random(seed)
    obstacles = [(3.0, 1.0)] if world == "train" else [(2.0, -0.8), (4.0, 1.3)]
    x, y, heading, collisions = 0.0, 0.0, 0.0, 0
    goal = (5.0, 0.0)
    path = []
    for _ in range(steps):
        distance = math.hypot(goal[0]-x, goal[1]-y)
        if distance < 0.2: break
        # Synthetic range observation is explicitly noisy; obstacle avoidance chooses a side.
        observed = [(ox-x+rng.gauss(0, noise_m), oy-y+rng.gauss(0, noise_m)) for ox, oy in obstacles]
        target_heading = math.atan2(goal[1]-y, goal[0]-x)
        if any(0 < ox < 1.0 and abs(oy) < 0.75 for ox, oy in observed):
            target_heading += 0.7 if y <= 0 else -0.7
        delta = (target_heading-heading+math.pi) % (2*math.pi)-math.pi
        heading += max(-0.15, min(0.15, delta))
        x += 0.05*math.cos(heading); y += 0.05*math.sin(heading)
        if any(math.hypot(x-ox,y-oy) < 0.4 for ox,oy in obstacles): collisions += 1
        path.append((round(x,4),round(y,4)))
    return {"source":"simulated", "world":world, "seed":seed, "steps":len(path),
        "goal_distance_m":round(math.hypot(goal[0]-x,goal[1]-y),4), "collisions":collisions,
        "success":math.hypot(goal[0]-x,goal[1]-y)<0.25 and collisions==0, "path":path,
        "physical_actuation":False, "sensor_noise_m":noise_m}


def evaluate_policy(seeds=range(10), *, world="heldout"):
    episodes=[run_episode(seed=int(seed),world=world) for seed in seeds]
    return {"world":world,"source":"simulated","episodes":len(episodes),
        "success_rate":sum(e["success"] for e in episodes)/len(episodes) if episodes else 0.0,
        "collision_count":sum(e["collisions"] for e in episodes),
        "mean_goal_distance_m":sum(e["goal_distance_m"] for e in episodes)/len(episodes) if episodes else 0.0,
        "physical_actuation":False}

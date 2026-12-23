import json
import struct

import pytest

from solomonprime.engineering_assets import inspect_asset
from solomonprime.rover_sim import evaluate_policy, run_episode
from solomonprime.spatial_engine import SpatialSample, transform_point, KinectDepthAdapter


def test_spatial_samples_transform_and_read_only_adapter():
    matrix=((1,0,0,2),(0,1,0,-1),(0,0,1,0),(0,0,0,1))
    assert transform_point((1,2,3),matrix)==(3.0,1.0,3.0)
    with pytest.raises(ValueError):
        SpatialSample("cam", "usb_camera", 1.0, "room", "simulated", 1.1, {})
    adapter=KinectDepthAdapter(lambda:{"observed_at":10,"source":"measured","confidence":0.9,
                                      "payload":{"points":[(0,0,1)]}})
    assert adapter.capabilities()["actuation"] is False
    with pytest.raises(RuntimeError): adapter.read(device_id="depth-1")
    adapter.connect()
    sample=adapter.read(device_id="depth-1")
    assert sample.source=="measured" and sample.payload["points"]==[(0,0,1)]
    adapter.disconnect()


def test_asset_metadata_inspection_and_external_gltf_rejected(tmp_path):
    obj=tmp_path/"mesh.obj"
    obj.write_text("v 0 0 0\nv 1 0 0\nf 1 2 1\n")
    assert inspect_asset(obj)["vertices"]==2
    glb=tmp_path/"minimal.glb"
    chunk=b'{"asset":{"version":"2.0"}}'
    chunk+=b" "*((4-len(chunk)%4)%4)
    glb.write_bytes(struct.pack("<4sII",b"glTF",2,20+len(chunk))+
                    struct.pack("<II",len(chunk),0x4E4F534A)+chunk)
    assert inspect_asset(glb)["renderable"] is True
    gltf=tmp_path/"external.gltf"
    gltf.write_text(json.dumps({"asset":{"version":"2.0"},"buffers":[{"uri":"https://example.invalid/a.bin"}]}))
    with pytest.raises(ValueError): inspect_asset(gltf)
    with pytest.raises(ValueError): inspect_asset(tmp_path/"missing.ply")


def test_rover_sim_is_deterministic_and_heldout_is_explicit():
    one=run_episode(seed=41,world="heldout")
    assert one==run_episode(seed=41,world="heldout")
    score=evaluate_policy(range(5),world="heldout")
    assert score["source"]=="simulated" and score["episodes"]==5
    assert score["physical_actuation"] is False
    with pytest.raises(ValueError): run_episode(seed=1,world="production")

"""Fixed, disposable OpenSCAD -> STL -> Blender -> PNG proof, as local user."""

import os
import subprocess
import tempfile
from pathlib import Path

SHAPE = """
$fn = 48;
difference(){
    minkowski(){cube([38,24,4],center=true);cylinder(h=2,r=4,center=true);}
    for(i=[-17,17], j=[-9,9]) translate([i,j,0]) cylinder(h=12,r=2.25,center=true);
    for(i=[-8:4:8]) translate([i,0,0]) rotate([0,0,25]) cube([2,16,12],center=true);
}
"""
BLEND = """
import bpy
from mathutils import Vector
bpy.ops.object.select_all(action='SELECT')
bpy.ops.object.delete(use_global=False)
if bpy.app.version >= (4,0,0): bpy.ops.wm.stl_import(filepath='plate.stl')
else: bpy.ops.import_mesh.stl(filepath='plate.stl')
o=bpy.context.object
assert o.type=='MESH' and len(o.data.vertices)>60
m=bpy.data.materials.new('Anodized')
m.diffuse_color=(0.07,0.54,0.68,1)
o.data.materials.append(m)
s=bpy.context.scene
s.render.engine='CYCLES'
import os
if os.environ['SP_BACKEND']=='CUDA':
    prefs=bpy.context.preferences.addons['cycles'].preferences
    prefs.compute_device_type='CUDA'
    prefs.get_devices()
    hits=[d for d in prefs.devices if d.type=='CUDA' and d.name == os.environ.get('SOLOMON_CUDA_DEVICE')]
    if len(hits)!=1:raise RuntimeError('Expected the configured CUDA device')
    for d in prefs.devices:d.use=(d.id==hits[0].id and d.type=='CUDA')
    s.cycles.device='GPU'
else:s.cycles.device='CPU'
s.cycles.samples=12
s.cycles.use_denoising=False
s.world.color=(.20,.28,.38)
for pos,power in [((12,-25,50),30000),((-30,25,35),25000)]:
    bpy.ops.object.light_add(type='AREA',location=pos)
    l=bpy.context.object
    l.data.energy=power
    l.data.size=26
    l.rotation_euler=(-Vector(pos)).to_track_quat('-Z','Y').to_euler()
bpy.ops.object.camera_add(location=(35,-74,68))
s.camera=bpy.context.object
s.camera.data.type='ORTHO'
s.camera.data.ortho_scale=78
s.camera.rotation_euler=(-s.camera.location).to_track_quat('-Z','Y').to_euler()
s.render.film_transparent=True
s.render.resolution_x=640
s.render.resolution_y=400
s.render.resolution_percentage=100
s.render.image_settings.file_format='PNG'
import os
s.render.filepath=os.path.abspath('part.png')
if 'FINISHED' not in bpy.ops.render.render(write_still=True):raise RuntimeError('No render')
"""


def render(backend="CUDA"):
    if backend not in ("CPU", "CUDA"):
        raise ValueError("Unsupported backend")
    with tempfile.TemporaryDirectory() as loc:
        tmp = Path(loc)
        (tmp / "plate.scad").write_text(SHAPE)
        (tmp / "draw.py").write_text(BLEND)
        for cmd in (
            ["/usr/bin/openscad", "-o", "plate.stl", "plate.scad"],
            [
                "/usr/bin/blender",
                "-b",
                "--factory-startup",
                "-noaudio",
                "--disable-autoexec",
                "-t",
                "2",
                "--python-exit-code",
                "1",
                "-P",
                str(tmp / "draw.py"),
            ],
        ):
            try:
                subprocess.run(
                    cmd,
                    check=True,
                    timeout=75,
                    cwd=tmp,
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.PIPE,
                    env=dict(
                        os.environ,
                        SP_BACKEND=backend,
                        HOME=loc,
                        PWD=loc,
                        OMP_NUM_THREADS="2",
                    ),
                )
            except (OSError, subprocess.SubprocessError) as e:
                raise RuntimeError(cmd[0] + " · " + type(e).__name__) from e
        png = (tmp / "part.png").read_bytes()
        if not png.startswith(b"\x89PNG\r\n\x1a\n") or len(png) < 1000:
            raise ValueError("invalid PNG")
        return png


def preview(require_gpu=True):
    try:
        return render("CUDA"), "CUDA · configured device selected · render passed"
    except (RuntimeError, OSError, ValueError) as e:
        if require_gpu:
            raise
        return render("CPU"), "CPU fallback · GPU path failed · " + str(e)[:90]

"""The surface the camera pictures are laid on for the 3D view: flat ground around the car that curves up into
a wall further out (a bowl), so that things standing at a distance are not smeared flat along the ground.

The surface is a net of points around the car: `SECTORS` directions, `RINGS` steps outwards from the edge of the
car's box. For every point and every camera: where the point is in the four-camera picture, and that camera's
share there (the same shares as the bird view's soft joins). Drawn once per camera, the shares adding up.
"""
import numpy as np
import car
from blend import Blender

SECTORS = 240
RINGS = 52
FLAT = 2500.0            # flat ground this far out from the car's box, mm
REACH = 8700.0           # where the net ends
HEIGHT = 3000.0          # how high the wall is there
BODY = (car.LENGTH / 2 + 40, -car.LENGTH / 2 - 40, car.WIDTH / 2 + 40)


def net():
    """Points (RINGS, SECTORS, 3) in the car's frame and the triangles between them (indices into the flat list)."""
    th = np.arange(SECTORS) * 2 * np.pi / SECTORS
    u = np.stack([np.cos(th), np.sin(th)], 1)                       # direction on the ground: x forward, z right
    a, b = BODY[0], BODY[2]
    edge = np.minimum(a / np.maximum(np.abs(u[:, 0]), 1e-9), b / np.maximum(np.abs(u[:, 1]), 1e-9))   # box edge along each direction
    j = np.arange(RINGS)
    d = 30.0 * (1.062 ** j - 1) / 0.062
    d = d * REACH / d[-1]
    y = np.where(d > FLAT, HEIGHT * ((d - FLAT) / (REACH - FLAT)) ** 2, 0.0)
    r = edge[None, :] + d[:, None]
    pts = np.stack([r * u[None, :, 0], np.broadcast_to(y[:, None], r.shape), r * u[None, :, 1]], -1)
    tri = []
    for jj in range(RINGS - 1):
        for s in range(SECTORS):
            s2 = (s + 1) % SECTORS
            p00, p01, p10, p11 = jj * SECTORS + s, jj * SECTORS + s2, (jj + 1) * SECTORS + s, (jj + 1) * SECTORS + s2
            tri += [(p00, p10, p11), (p00, p11, p01)]
    return pts, np.array(tri, np.uint32)


def build(rig):
    """Returns points (n, 3), picture positions (n, 4, 2) as 0..1 across and down the four-camera picture,
    shares (n, 4), and for each camera the triangles it is drawn on."""
    pts, tri = net()
    b = Blender(rig, pts, BODY, 1.0, 1.0)
    half = np.array([0.5 / rig.tile[0], 0.5 / rig.tile[1]])
    uv = np.stack([np.stack([mx, my], -1) + half for mx, my in b.maps], 2).reshape(-1, 4, 2)
    w = b.w.reshape(-1, 4)
    fine = np.isfinite(uv).all(-1)
    uv = np.where(fine[..., None], uv, 0.0)
    w = np.where(fine, w, 0.0)
    lists = []
    for k in range(4):
        used = (w[tri, k] > 0).any(1) & fine[tri, k].all(1)
        lists.append(tri[used])
    return pts.reshape(-1, 3).astype(np.float32), uv.astype(np.float32), w.astype(np.float32), lists

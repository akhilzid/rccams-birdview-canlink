"""Our own camera model: cameras at their measured places on the car, lens and tilt fitted.

World: millimetres, origin on the ground under the car's centre, x forward, y up, z right.
Lens: distance from the picture's centre, in calibration pixels (1920x1080 per camera), is
f * (a + k1 a^3 + k2 a^5 + k3 a^7) for a ray at angle a from the optical axis (k3 shapes the outer rim).
"""
import json
import numpy as np
import car
from camera import Rig, NAMES

OFFSETS = {'front': (0, 0), 'right': (0.5, 0.5), 'rear': (0.5, 0), 'left': (0, 0.5)}
MAX_ANGLE = np.radians(100)


def rodrigues(v):
    a = np.linalg.norm(v)
    if a < 1e-12:
        return np.eye(3)
    k = v / a
    K = np.array([[0, -k[2], k[1]], [k[2], 0, -k[0]], [-k[1], k[0], 0]])
    return np.eye(3) + np.sin(a) * K + (1 - np.cos(a)) * K @ K


class OwnCamera:
    size = np.array([1920, 1080])

    def __init__(self, name, pos, basis, f, k1, k2, center, k3=0.0):
        self.name, self.pos = name, np.array(pos, float)
        self.basis = np.array(basis, float)                    # columns: right, up, forward (world)
        self.f, self.k1, self.k2, self.k3 = f, k1, k2, k3
        self.center = np.array(center, float)
        self.offset = np.array(OFFSETS[name])

    def radius(self, a):
        return self.f * (a + self.k1 * a ** 3 + self.k2 * a ** 5 + self.k3 * a ** 7)

    def angle(self, r):
        a = np.clip(r / self.f, 0, MAX_ANGLE)
        for _ in range(8):                                     # Newton steps
            a = a - (self.radius(a) - r) / (self.f * (1 + 3 * self.k1 * a ** 2 + 5 * self.k2 * a ** 4 + 7 * self.k3 * a ** 6))
            a = np.clip(a, 0, MAX_ANGLE)
        return a

    def ray(self, px, py):
        sx, sy = px - self.center[0], self.center[1] - py
        r = np.maximum(np.hypot(sx, sy), 1e-9)
        a = self.angle(r)
        d = np.stack([np.sin(a) * sx / r, np.sin(a) * sy / r, np.cos(a)], -1)
        return d @ self.basis.T

    def ground(self, px, py):
        """Where a pixel's ray meets the ground: (x forward, z right), and whether it does."""
        d = self.ray(px, py)
        down = d[..., 1] < -0.02
        t = -self.pos[1] / np.where(down, d[..., 1], -0.02)
        return np.stack([self.pos[0] + t * d[..., 0], self.pos[2] + t * d[..., 2]], -1), down

    def project(self, pts):
        v = (pts - self.pos) @ self.basis                      # right, up, forward
        dist = np.linalg.norm(v, axis=-1)
        a = np.arccos(np.clip(v[..., 2] / np.maximum(dist, 1e-9), -1, 1))
        r = self.radius(np.minimum(a, MAX_ANGLE))
        rad = np.maximum(np.hypot(v[..., 0], v[..., 1]), 1e-9)
        px = self.center[0] + r * v[..., 0] / rad
        py = self.center[1] - r * v[..., 1] / rad
        seen = (a < MAX_ANGLE) & (px >= 0) & (px < self.size[0]) & (py >= 0) & (py < self.size[1])
        return np.stack([px, py], -1), seen

    def to_dict(self):
        return dict(pos=self.pos.tolist(), basis=self.basis.tolist(), f=self.f, k1=self.k1, k2=self.k2, k3=self.k3,
                    center=self.center.tolist())


class OwnRig:
    tile = np.array([3840, 2160])

    def __init__(self, cams):
        self.cams = cams

    def tile_pixel(self, cam, px, frame_w, frame_h):
        fx, fy = frame_w / self.tile[0], frame_h / self.tile[1]
        return (px[..., 0] + cam.offset[0] * self.tile[0]) * fx, (px[..., 1] + cam.offset[1] * self.tile[1]) * fy

    def save(self, path, note=''):
        with open(path, 'w') as fh:
            json.dump(dict(note=note, cameras={n: c.to_dict() for n, c in self.cams.items()}), fh, indent=1)

    @classmethod
    def load(cls, path):
        with open(path) as fh:
            d = json.load(fh)
        rig = cls({n: OwnCamera(n, **d['cameras'][n]) for n in NAMES})
        rig.blocked = d.get('blocked')                         # mirrors folded: see blend.Blender
        return rig

    @classmethod
    def first_guess(cls):
        """Measured positions; the stock calibration's viewing directions and lens table as the start."""
        stock = Rig()
        cams = {}
        for n in NAMES:
            s = stock.cams[n]
            a = s.tab_angle[1:900]
            r = s.tab_um[1:900] / s.um_per_px[0]
            A = np.stack([a, a ** 3, a ** 5], 1)
            c, *_ = np.linalg.lstsq(A, r, rcond=None)
            p = car.CAMERA_POSITIONS[n]
            cams[n] = OwnCamera(n, [p['x'], p['y'], p['z']], np.stack([s.right, s.up, s.fwd], 1),
                                c[0], c[1] / c[0], c[2] / c[0], s.center)
        return cls(cams)

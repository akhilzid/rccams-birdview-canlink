"""Single-camera views: what one camera sees, redrawn without the fisheye bend, with guide lines.

A view looks out from the real camera's own place, so nothing shifts against anything else: it is right
for walls and cars as well as for the ground. Sideways it is wrapped like a panorama (so a very wide
angle fits without stretching the edges); up and down it is an ordinary straight view.
The rear view is drawn mirrored, as a rear-view mirror shows it: the car's right is on the right.

Guide lines are laid out on the ground in millimetres (car.py for the car's size) and drawn through the
same view, so they lie where the calibration says the ground is.
"""
import numpy as np
import cv2
import car
from calibrate import REAR_AXLE_X

RED, YELLOW, GREEN, ORANGE, WHITE = (60, 60, 235), (0, 215, 255), (90, 220, 60), (40, 150, 255), (255, 255, 255)
MARGIN = 100                                   # the lines mark the body's width plus this much on each side, mm


class View:
    def __init__(self, rig, name, size=(840, 720), toward=None, pitch=28.0, across=150.0, updown=95.0, yaw=0.0):
        """toward: +1 looks along the car's nose, -1 along its tail. pitch: degrees below level.
        yaw: degrees the view is turned towards the car's right (negative: towards its left)."""
        self.cam = rig.cams[name]
        self.rig, self.name, self.size = rig, name, size
        if toward is None:
            toward = -1 if name == 'rear' else 1
        self.toward = toward
        p = np.radians(pitch)
        yw = np.radians(yaw)
        ahead, up = np.array([float(toward) * np.cos(yw), 0, np.sin(yw)]), np.array([0, 1.0, 0])
        self.r = np.array([-float(toward) * np.sin(yw), 0, np.cos(yw)])      # screen right = the car's right, also when looking back
        self.f = np.cos(p) * ahead - np.sin(p) * up
        self.u = np.sin(p) * ahead + np.cos(p) * up
        self.half_across, self.tan_updown = np.radians(across) / 2, np.tan(np.radians(updown) / 2)
        w, h = size
        i, j = np.meshgrid((np.arange(w) + 0.5 - w / 2) / (w / 2), (np.arange(h) + 0.5 - h / 2) / (h / 2))
        th = i * self.half_across
        y = -j * self.tan_updown
        d = np.sin(th)[..., None] * self.r + np.cos(th)[..., None] * self.f + y[..., None] * self.u
        self.px, self.seen = self.cam.project(self.cam.pos + d * 10000.0)

    def maps(self, frame_w, frame_h):
        tx, ty = self.rig.tile_pixel(self.cam, self.px, frame_w, frame_h)
        return tx.astype(np.float32), ty.astype(np.float32)

    def render(self, frame):
        if not hasattr(self, '_maps') or self._maps[0] != frame.shape[:2]:
            self._maps = (frame.shape[:2], self.maps(frame.shape[1], frame.shape[0]))
        out = cv2.remap(frame, self._maps[1][0], self._maps[1][1], cv2.INTER_LINEAR)
        out[~self.seen] = 0
        return out

    def to_pixel(self, ground):
        """Ground points (k, 2) as (x forward, z right) -> pixels in this view (k, 2), and which are in view."""
        w = np.stack([ground[:, 0], np.zeros(len(ground)), ground[:, 1]], 1) - self.cam.pos
        a, b, c = w @ self.r, w @ self.f, w @ self.u
        th = np.arctan2(a, b)
        y = c / np.maximum(np.hypot(a, b), 1e-6)
        i = th / self.half_across
        j = -y / self.tan_updown
        ok = (np.abs(th) < self.half_across) & (np.abs(j) < 1.0)
        W, H = self.size
        return np.stack([(i + 1) * W / 2, (j + 1) * H / 2], 1), ok


def path_points(start_x, start_z, travel, curve):
    """Where a point of the car goes as the car travels `travel` mm (negative = backwards) along a bend of
    `curve` (1/mm; positive = to the right going forwards). Returns (k, 2) ground points in today's car frame."""
    s = np.linspace(0, travel, 60)
    dx, dz = start_x - REAR_AXLE_X, start_z
    if abs(curve) < 1e-8:
        x, z, psi = REAR_AXLE_X + s, np.zeros_like(s), np.zeros_like(s)
    else:
        psi = curve * s
        x, z = REAR_AXLE_X + np.sin(psi) / curve, (1 - np.cos(psi)) / curve
    return np.stack([x + dx * np.cos(psi) - dz * np.sin(psi), z + dx * np.sin(psi) + dz * np.cos(psi)], 1)


def guide_lines(direction, curve=0.0, reach=3000):
    """Lines for driving forwards (+1) or backwards (-1). Returns a list of (points (k, 2), colour, thickness in mm).

    Fixed lines: the car's width (plus a margin) straight out from the bumper, with bars at 0.5, 1, 2 and 3 m:
    red up to 0.5 m, yellow to 1.5 m, green beyond. Moving lines (orange): where the car's corners will go on
    the bend it is on now."""
    end = direction * car.LENGTH / 2
    half = car.WIDTH / 2 + MARGIN
    out = []
    first = 260 if direction < 0 else 120                       # the bumper hides the ground nearer than this
    marks = [(first, 500, RED), (500, 1500, YELLOW), (1500, reach, GREEN)]
    for side in (-1, 1):
        for a, b, col in marks:
            xs = end + direction * np.linspace(a, b, 12)
            out.append((np.stack([xs, np.full_like(xs, side * half)], 1), col, 40))
        for dist, col in ((500, RED), (1000, YELLOW), (2000, GREEN), (3000, GREEN)):
            if dist <= reach:
                zs = side * np.linspace(half, half - 260, 6)
                out.append((np.stack([np.full_like(zs, end + direction * dist), zs], 1), col, 40))
    if abs(curve) > 2e-6:                                        # on a bend: the corners' paths
        for side in (-1, 1):
            out.append((path_points(end, side * half, direction * reach, curve)[5:], ORANGE, 55))
        far = [path_points(end, side * half, direction * reach, curve)[-1] for side in (-1, 1)]
        out.append((np.array(far), ORANGE, 55))
        # ... and the track of what cuts in or swings out at the other end (see Guide.kt): forwards the inner side
        # at the rear axle, backwards the front corner on the outside; with the car's side at the end between them
        turn = 1.0 if curve > 0 else -1.0
        sx, sz, corner_side = (REAR_AXLE_X, turn * half, turn) if direction > 0 else (car.LENGTH / 2, -turn * half, -turn)
        track = path_points(sx, sz, direction * reach, curve)
        out.append((track, ORANGE, 55))
        out.append((np.array([track[-1], path_points(end, corner_side * half, direction * reach, curve)[-1]]), ORANGE, 55))
    return out


def bands(lines, widen=1.7):
    """The lines as flat bands of triangles on the ground, for the 3D view: (n, 5) rows of x, z, red, green, blue
    (0..1), three rows a triangle. Wider than painted (`widen`), or they thin to nothing seen from 8 m."""
    out = []
    for pts, col, thick in lines:
        fine = [pts[0]]
        for a, b in zip(pts[:-1], pts[1:]):
            n = max(1, int(np.ceil(np.linalg.norm(b - a) / 100.0)))
            fine += [a + (b - a) * k / n for k in range(1, n + 1)]
        fine = np.array(fine)
        t = np.gradient(fine, axis=0)
        t /= np.maximum(np.linalg.norm(t, axis=1, keepdims=True), 1e-9)
        nrm = np.stack([-t[:, 1], t[:, 0]], 1) * thick * widen / 2
        l, r = fine + nrm, fine - nrm
        c = np.array(col[::-1], np.float32) / 255
        for k in range(len(fine) - 1):
            for q in (l[k], r[k], l[k + 1], r[k], r[k + 1], l[k + 1]):
                out.append([q[0], q[1], c[0], c[1], c[2]])
    return np.array(out, np.float32).reshape(-1, 5)


def draw(img, lines, to_pixel, mm_per_px_hint=None):
    """Draws ground lines through a view's (or the bird view's) ground-to-pixel function."""
    over = img.copy()
    for pts, col, thick in lines:
        fine = np.concatenate([np.linspace(pts[k], pts[k + 1], 8, endpoint=False) for k in range(len(pts) - 1)] + [pts[-1:]])
        px, ok = to_pixel(fine)
        # thickness in pixels: how long 'thick' mm sideways looks at the line's near end
        side, _ = to_pixel(fine + np.array([0.0, thick]))
        width = np.clip(np.linalg.norm(side - px, axis=1), 2, 14)
        for k in range(len(px) - 1):
            if ok[k] and ok[k + 1]:
                cv2.line(over, tuple(np.round(px[k]).astype(int)), tuple(np.round(px[k + 1]).astype(int)), col,
                         int(round((width[k] + width[k + 1]) / 2)), cv2.LINE_AA)
    return cv2.addWeighted(over, 0.85, img, 0.15, 0)


def label_distances(img, view, direction):
    end = direction * car.LENGTH / 2
    half = car.WIDTH / 2 + MARGIN
    for dist, text in ((500, '0.5 m'), (1000, '1 m'), (2000, '2 m'), (3000, '3 m')):
        px, ok = view.to_pixel(np.array([[end + direction * dist, half + 120.0]]))
        if ok[0]:
            cv2.putText(img, text, tuple(np.round(px[0] + [6, 6]).astype(int)), cv2.FONT_HERSHEY_SIMPLEX, 0.6, (0, 0, 0), 4, cv2.LINE_AA)
            cv2.putText(img, text, tuple(np.round(px[0] + [6, 6]).astype(int)), cv2.FONT_HERSHEY_SIMPLEX, 0.6, WHITE, 1, cv2.LINE_AA)
    return img


SIDE_YAW = 24.0          # the side view is turned this far outwards, so the car's own side sits at the picture's edge


def side_view(rig, name, size=(640, 720), yaw=None):
    """Looking forward and down along one side of the car from its mirror camera: for kerbs, walls and gateposts.
    Turned a little outwards (SIDE_YAW), or the car's own body fills the inner half of the picture."""
    y = SIDE_YAW if yaw is None else yaw
    return View(rig, name, size=size, toward=1, pitch=42.0, across=120.0, updown=95.0, yaw=-y if name == 'left' else y)


def side_view_back(rig, name, size=(640, 720)):
    """With the mirrors folded the mirror cameras look back along the car: the side view then looks back and down
    along the car's side (the forward one would be half empty: 58-63% of it seen, against 98-100% of this one;
    16 Dec 2026). Drawn as a mirror shows it, like the rear view: it is what the folded mirror would have shown,
    the car's own side at the picture's inner edge. `rig`: the calibration with the mirrors folded."""
    return View(rig, name, size=size, toward=-1, pitch=42.0, across=120.0, updown=95.0, yaw=-SIDE_YAW if name == 'left' else SIDE_YAW)


def side_lines_back(name, behind=2500):
    """Lines for the side view looking back: the body's own side carried on past the tail (red), lines 0.3 m and
    0.6 m out (yellow, green); bars at the tail and 1 m and 2 m behind it."""
    s = -1 if name == 'left' else 1
    tail = -car.LENGTH / 2
    xs = np.linspace(car.LENGTH / 2 - car.MIRROR_CAMERA_FROM_FRONT - 400, tail - behind, 34)
    out = []
    for off, col in ((0, RED), (300, YELLOW), (600, GREEN)):
        out.append((np.stack([xs, np.full_like(xs, s * (car.WIDTH / 2 + off))], 1), col, 35))
    for dist, col in ((0, RED), (1000, YELLOW), (2000, GREEN)):
        zs = s * np.linspace(car.WIDTH / 2, car.WIDTH / 2 + 600, 6)
        out.append((np.stack([np.full_like(zs, tail - dist), zs], 1), col, 35))
    return out


def side_lines(name, ahead=2500):
    """Lines for a side view: the body's own side carried on past the nose (red: nothing may cross it), and
    lines 0.3 m and 0.6 m out (yellow, green); bars at the nose and 1 m and 2 m ahead of it."""
    s = -1 if name == 'left' else 1
    nose = car.LENGTH / 2
    xs = np.linspace(car.LENGTH / 2 - car.MIRROR_CAMERA_FROM_FRONT + 250, nose + ahead, 30)
    out = []
    for off, col in ((0, RED), (300, YELLOW), (600, GREEN)):
        out.append((np.stack([xs, np.full_like(xs, s * (car.WIDTH / 2 + off))], 1), col, 35))
    for dist, col in ((0, RED), (1000, YELLOW), (2000, GREEN)):
        zs = s * np.linspace(car.WIDTH / 2, car.WIDTH / 2 + 600, 6)
        out.append((np.stack([np.full_like(zs, nose + dist), zs], 1), col, 35))
    return out

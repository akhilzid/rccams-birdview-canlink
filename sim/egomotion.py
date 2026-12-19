"""How the car has moved between two pictures, read from the ground itself, in a way the app can do too.

The ground around the car, seen from above (a small grey bird view, GRID_MM a point), is one flat sheet: between
two pictures it shifts and turns as a whole. The shift and turn that lay the earlier picture best onto the later
one are found by a few steps of least squares on the brightness itself (no feature points, no OpenCV tracking):
cheap enough for the stereo, a few thousand points and three unknowns.

Left out: the car's own place and a band around it (its body, its shadow), and what is far off (walls and cars
standing up are not on the sheet). Points that disagree with the rest (a moving person, the car's own shadow,
which stands still in this view) count for less at every step.
"""
import numpy as np
import cv2
import car
from topview import ground_grid
from blend import Blender

GRID_MM = 30.0
REACH = 3600.0                      # the sheet used: this far around the car's middle
KEEP_OFF = 250.0                    # a band around the car's box that is not used


class Sheet:
    """Makes the small grey ground picture from a four-camera frame."""

    def __init__(self, rig, frame_w, frame_h):
        self.grid = ground_grid((REACH, REACH, REACH), GRID_MM)
        body = (car.LENGTH / 2 + 40, -car.LENGTH / 2 - 40, car.WIDTH / 2 + 40)
        self.b = Blender(rig, self.grid, body, frame_w, frame_h)
        x, z = self.grid[..., 0], self.grid[..., 2]
        near = (np.abs(x) < car.LENGTH / 2 + KEEP_OFF) & (np.abs(z) < car.MIRROR_TIP_TO_TIP / 2 + KEEP_OFF)
        self.usable = (self.b.w.sum(-1) > 0) & ~near & (np.hypot(x, z) < REACH)
        h, w = x.shape
        self.cx, self.cy = w / 2 - 0.5, h / 2 - 0.5                # the pixel of the car's middle (x = 0, z = 0)

    def picture(self, frame):
        top = self.b.render(frame, even=False, car_picture=False)
        g = cv2.cvtColor(top, cv2.COLOR_BGR2GRAY).astype(np.float32)
        return cv2.GaussianBlur(g, (0, 0), 1.0)


def register(sheet, prev, cur, start=(0.0, 0.0, 0.0), steps=6):
    """The car's movement from picture `prev` to picture `cur`: (forward mm, to the right mm, turn to the right rad),
    and how much of the sheet agreed. `start`: a first guess (the movement found a picture earlier)."""
    h, w = prev.shape
    ys, xs = np.mgrid[0:h, 0:w].astype(np.float32)
    # pixel -> car frame: x forward = (cy - row) * GRID, z right = (col - cx) * GRID
    fwd, right, turn = start
    m0 = sheet.usable
    gx = cv2.Sobel(cur, cv2.CV_32F, 1, 0, ksize=3) / 8
    gy = cv2.Sobel(cur, cv2.CV_32F, 0, 1, ksize=3) / 8
    share = 0.0
    for _ in range(steps):
        # where each point of the later picture was in the earlier one: the ground stays, the car moves on by
        # (fwd, right) and turns by `turn`, so a ground point seen at p now was at R(turn) p + move before
        c, s = np.cos(turn), np.sin(turn)
        X = (sheet.cy - ys) * GRID_MM; Z = (xs - sheet.cx) * GRID_MM
        X0 = c * X - s * Z + fwd
        Z0 = s * X + c * Z + right
        mapx = (Z0 / GRID_MM + sheet.cx).astype(np.float32); mapy = (sheet.cy - X0 / GRID_MM).astype(np.float32)
        warped = cv2.remap(prev, mapx, mapy, cv2.INTER_LINEAR, borderValue=-1)
        seen = cv2.remap(m0.astype(np.float32), mapx, mapy, cv2.INTER_LINEAR) > 0.99
        m = m0 & seen
        if m.sum() < 500:
            return (fwd, right, turn), 0.0
        # brightness may differ a little between the pictures: take the two to the same middle value
        e = (cur - warped)[m]
        e = e - np.median(e)
        k = 1.5 * (np.median(np.abs(e)) + 0.5)
        wgt = 1.0 / (1.0 + (e / (2.0 * k)) ** 2)
        share = float((np.abs(e) < 2.5 * k).mean())
        # how the later picture's brightness at a point changes when the movement changes a little
        # (moving the car on by +fwd shifts the earlier picture's content: use the later picture's own slopes)
        Gx, Gy = gx[m], gy[m]
        Xm, Zm = X[m], Z[m]
        # the earlier picture is read at column Z0/GRID + cx, row cy - X0/GRID (above): more `fwd` reads one row
        # higher, more `right` one column further right, more `turn` swings the reading point round the middle
        j_f = -Gy / GRID_MM
        j_r = Gx / GRID_MM
        j_t = (Gx * (c * Xm - s * Zm) + Gy * (s * Xm + c * Zm)) / GRID_MM
        J = np.stack([j_f, j_r, j_t], 1)
        A = (J * wgt[:, None]).T @ J + np.diag([1e-6, 1e-6, 1e-2])
        d = np.linalg.solve(A, (J * wgt[:, None]).T @ e)
        fwd, right, turn = fwd + d[0], right + d[1], turn + d[2]
        if abs(d[0]) < 0.05 and abs(d[1]) < 0.05 and abs(d[2]) < 2e-5:
            break
    return (float(fwd), float(right), float(turn)), share


def fit(sheet, prev, cur, move=(0.0, 0.0, 0.0)):
    """How well the earlier picture, laid onto the later one by `move`, explains it: 1 = the same ground in the
    same light, 0 = no better than a flat grey. Unlike `register`'s share this is an absolute measure, for
    deciding whether two pictures show the same place at all (restoring the ground memory after the car was off).
    Local brightness is taken out first (a shadow that has moved, a different exposure), so it is the paving's
    pattern that is compared."""
    h, w = prev.shape
    ys, xs = np.mgrid[0:h, 0:w].astype(np.float32)
    fwd, right, turn = move
    c, s = np.cos(turn), np.sin(turn)
    X = (sheet.cy - ys) * GRID_MM; Z = (xs - sheet.cx) * GRID_MM
    mapx = ((s * X + c * Z + right) / GRID_MM + sheet.cx).astype(np.float32)
    mapy = (sheet.cy - (c * X - s * Z + fwd) / GRID_MM).astype(np.float32)
    hp = lambda a: a - cv2.GaussianBlur(a, (0, 0), 6.0)
    a = cv2.remap(hp(prev), mapx, mapy, cv2.INTER_LINEAR)
    b = hp(cur)
    m = sheet.usable & (cv2.remap(sheet.usable.astype(np.float32), mapx, mapy, cv2.INTER_LINEAR) > 0.99)
    if m.sum() < 500:
        return 0.0
    a, b = a[m], b[m]
    den = np.sqrt((a * a).sum() * (b * b).sum())
    return float((a * b).sum() / den) if den > 0 else 0.0

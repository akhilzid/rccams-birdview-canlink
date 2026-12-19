"""How the car is moving through a recording: speed and how sharply it is turning, from the ground itself.

The recordings carry no steering or speed signal, so for the simulator they are read off the pictures:
between two frames the ground under the car turns and shifts as one sheet (tracks.py (not included) follows the points,
all four cameras together give the sheet). From that: the distance travelled along the car (negative =
backwards) and the bend it is on (1/mm; positive = to the right going forwards).
On the car itself the steering angle should come from the car; this is the stand-in for it.

usage: motion.py calibration.json tracks.npz        (prints the series; tracks from tracks.py (not included) with STEP=2 GAP=3)
"""
import sys
import numpy as np
from camera import NAMES
from owncam import OwnRig
from calibrate import sheet_fit


def series(rig, npz, fps=25.0):
    """Returns time (s), travelled along the car since the pair's first frame (mm), turn of the car (rad), gap (s)."""
    z = np.load(npz)
    rows, frames, gap = z['rows'], z['frames'], int(z['gap'])
    ids, pair = np.unique(rows[:, 0], return_inverse=True)
    cam = rows[:, 1].astype(int)
    g0 = np.zeros((len(rows), 2)); g1 = np.zeros_like(g0); ok = np.zeros(len(rows), bool)
    for i, n in enumerate(NAMES):
        m = cam == i
        a, oa = rig.cams[n].ground(rows[m, 2], rows[m, 3])
        b, ob = rig.cams[n].ground(rows[m, 4], rows[m, 5])
        g0[m], g1[m], ok[m] = a, b, oa & ob
    ok &= np.hypot(g0[:, 0], g0[:, 1]) < 5000
    w = ok.astype(float)
    for _ in range(4):
        res, ang, shift = sheet_fit(g0, g1, w, pair, len(ids))
        e = np.linalg.norm(res, axis=1)
        w = ok / (1 + (e / (2.5 * (np.median(e[ok]) + 1e-6))) ** 2)
    t = frames[:len(ids)] / fps
    return t, -shift[:, 0], -ang, gap / fps


def smooth(t, travel, turn, gap, window=0.8):
    """Per moment: speed (mm/s) and bend (1/mm), averaged over about `window` seconds."""
    speed, curve = np.zeros(len(t)), np.zeros(len(t))
    last = 0.0
    for k in range(len(t)):
        m = np.abs(t - t[k]) <= window / 2
        dist = travel[m].sum()
        speed[k] = travel[m].mean() / gap
        if abs(dist) > 60:                                       # while nearly still the bend cannot be told: keep the last
            last = turn[m].sum() / dist
        curve[k] = last
    return speed, curve


def at(times, t, speed, curve):
    """Speed and bend at given times (0 speed outside the stretches where the car was seen moving)."""
    s = np.interp(times, t, speed, left=0, right=0)
    c = np.interp(times, t, curve)
    near = np.array([np.min(np.abs(t - x)) for x in times]) < 0.5
    return np.where(near, s, 0.0), c


if __name__ == '__main__':
    rig = OwnRig.load(sys.argv[1])
    t, travel, turn, gap = series(rig, sys.argv[2])
    speed, curve = smooth(t, travel, turn, gap)
    for k in range(0, len(t), max(1, len(t) // 40)):
        r = f'{1e-3 / curve[k]:+7.1f} m' if abs(curve[k]) > 1e-7 else ' straight'
        print(f't={t[k]:6.2f}s  speed {speed[k] * 3.6e-3:+5.1f} km/h  turning circle radius {r}')

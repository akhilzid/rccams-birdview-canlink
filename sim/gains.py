"""Evening out the cameras' brightness and colour from a small set of sample points: the way the app does it.

blend.Blender.even_out uses every ground point where two neighbouring cameras overlap; the app cannot read that
many points back from the graphics chip every time, so export_app.py picks up to PER points in each of the four
overlaps (front-right, right-rear, rear-left, left-front) and the app reads only those. This file is the same
arithmetic in Python, to check it against the full method (run it: gains.py calibration recording [at_s ...]).
"""
import sys
import numpy as np
import cv2

PAIRS = ((0, 1), (1, 2), (2, 3), (3, 0))      # front, right, rear, left
PER = 256


def pick(blender):
    """Sample points for the app: (4, PER, 4) of across/down in camera a's and camera b's picture (0..1 of the
    four-camera picture, as the graphics chip counts); -1 where an overlap has fewer points."""
    out = np.full((4, PER, 4), -1, np.float32)
    for n, (a, b, zone) in enumerate(blender.pairs):
        idx = np.flatnonzero(zone)
        if len(idx) == 0:
            continue
        idx = idx[np.linspace(0, len(idx) - 1, min(PER, len(idx))).astype(int)]
        for k, cam in enumerate((a, b)):
            mx, my = blender.maps[cam]
            out[n, :len(idx), 2 * k] = mx.reshape(-1)[idx]
            out[n, :len(idx), 2 * k + 1] = my.reshape(-1)[idx]
    return out


def solve(med_a, med_b, used):
    """med_a, med_b: (4, 3) middle values (+1) of camera a and b in each overlap; used: which overlaps count.
    Returns the factors (4 cameras, 3 colours), before smoothing over time."""
    g = np.ones((4, 3), np.float32)
    for ch in range(3):
        A = np.zeros((4, 4))
        for n, (a, b) in enumerate(PAIRS):
            if not used[n]:
                continue
            ma, mb = med_a[n, ch], med_b[n, ch]
            A[a, a] += ma * ma; A[b, b] += mb * mb
            A[a, b] -= ma * mb; A[b, a] -= ma * mb
        lam = 0.3 * np.trace(A) / 4 + 1e-6
        g[:, ch] = np.linalg.solve(A + lam * np.eye(4), lam * np.ones(4))
    return np.clip(g / g.mean(0, keepdims=True), 0.75, 1.3)


def from_samples(frame, samples):
    """The factors from one four-camera picture (BGR) read at the sample points only."""
    h, w = frame.shape[:2]
    med_a, med_b, used = np.zeros((4, 3)), np.zeros((4, 3)), np.zeros(4, bool)
    for n in range(4):
        s = samples[n][samples[n][:, 0] >= 0]
        if len(s) < 16:
            continue
        pa = cv2.remap(frame, (s[:, 0] * w - 0.5).astype(np.float32)[None], (s[:, 1] * h - 0.5).astype(np.float32)[None], cv2.INTER_LINEAR)[0].astype(np.float32)
        pb = cv2.remap(frame, (s[:, 2] * w - 0.5).astype(np.float32)[None], (s[:, 3] * h - 0.5).astype(np.float32)[None], cv2.INTER_LINEAR)[0].astype(np.float32)
        fine = (pa.max(1) < 240) & (pb.max(1) < 240) & (pa.max(1) > 12) & (pb.max(1) > 12)
        if fine.sum() < 16:                         # too dark or burnt out there (night): this overlap says nothing
            continue
        med_a[n], med_b[n], used[n] = np.median(pa[fine], 0) + 1, np.median(pb[fine], 0) + 1, True
    return solve(med_a, med_b, used), used


if __name__ == '__main__':
    import car
    from owncam import OwnRig
    from topview import ground_grid
    from blend import Blender
    from screen import MM, EXT
    calib, src = sys.argv[1:3]
    times = [float(x) for x in sys.argv[3:]] or [20.0]
    rig = OwnRig.load(calib)
    b = Blender(rig, ground_grid(EXT, MM), (car.LENGTH / 2 + 40, -car.LENGTH / 2 - 40, car.WIDTH / 2 + 40), 1.0, 1.0)
    samples = pick(b) + np.array([0.5 / rig.tile[0], 0.5 / rig.tile[1]] * 2, np.float32) * (pick(b) >= 0)
    cap = cv2.VideoCapture(src)
    for t in times:
        cap.set(cv2.CAP_PROP_POS_MSEC, t * 1000)
        ok, frame = cap.read()
        full = Blender(rig, ground_grid(EXT, MM), (car.LENGTH / 2 + 40, -car.LENGTH / 2 - 40, car.WIDTH / 2 + 40), frame.shape[1], frame.shape[0])
        tops = [cv2.remap(frame, mx, my, cv2.INTER_LINEAR) for mx, my in full.maps]
        g_full = full.even_out(tops)
        g_few, used = from_samples(frame, samples)
        print('%s at %5.1f s: overlaps used %s' % (src.split('/')[-1][:24], t, used.astype(int)))
        for k, name in enumerate(('front', 'right', 'rear', 'left')):
            print('   %-5s all points %s   sample points %s   apart %.3f' % (name, np.round(g_full[k], 3), np.round(g_few[k], 3), np.abs(g_full[k] - g_few[k]).max()))

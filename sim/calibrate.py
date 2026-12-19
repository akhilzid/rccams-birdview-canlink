"""Own calibration from driving recordings.

Idea: the ground is one rigid sheet. Between two frames every ground point, whichever camera sees
it, must move by the same turn-and-shift under the car. Lens and tilt of each camera are adjusted
until that holds; the cameras' places and heights are the tape measurements, which sets the scale.
A car does not slide sideways, so the middle of the rear axle only moves along the car: that fixes
which way "forward" is.

usage: calibrate.py tracks.npz out.json
"""
import sys
import numpy as np
from scipy.optimize import least_squares
import car
from camera import NAMES
from owncam import OwnRig, OwnCamera, rodrigues

REAR_AXLE_X = -car.LENGTH / 2 + 670          # rear overhang about 670 mm: read off the owner's side photo (wheelbase 2400 as the scale), not measured
PER_CAM = 6                                  # tilt (3), f, centre (2)


def unpack(x, start):
    cams = {}
    for i, n in enumerate(NAMES):
        s = start.cams[n]
        v = x[i * PER_CAM:(i + 1) * PER_CAM]
        cams[n] = OwnCamera(n, s.pos, s.basis @ rodrigues(v[0:3]), s.f * np.exp(v[3]), x[-2], x[-1],
                            s.center + v[4:6] * 100)
    return OwnRig(cams)


def sheet_fit(g0, g1, w, pair, npairs):
    """Best turn-and-shift per frame pair (weighted), and what is left over for each point."""
    sw = np.bincount(pair, w, npairs) + 1e-9
    c0 = np.stack([np.bincount(pair, w * g0[:, k], npairs) / sw for k in (0, 1)], 1)
    c1 = np.stack([np.bincount(pair, w * g1[:, k], npairs) / sw for k in (0, 1)], 1)
    a, b = g0 - c0[pair], g1 - c1[pair]
    dot = np.bincount(pair, w * (a * b).sum(1), npairs)
    crs = np.bincount(pair, w * (a[:, 0] * b[:, 1] - a[:, 1] * b[:, 0]), npairs)
    ang = np.arctan2(crs, dot)
    c, s = np.cos(ang), np.sin(ang)
    shift = c1 - np.stack([c * c0[:, 0] - s * c0[:, 1], s * c0[:, 0] + c * c0[:, 1]], 1)
    pred = np.stack([c[pair] * g0[:, 0] - s[pair] * g0[:, 1], s[pair] * g0[:, 0] + c[pair] * g0[:, 1]], 1) + shift[pair]
    return g1 - pred, ang, shift


def residuals(x, start, T, full=False):
    rig = unpack(x, start)
    g0 = np.zeros((len(T['cam']), 2)); g1 = np.zeros_like(g0); ok = np.zeros(len(g0), bool)
    for i, n in enumerate(NAMES):
        m = T['cam'] == i
        a, oa = rig.cams[n].ground(T['p0'][m, 0], T['p0'][m, 1])
        b, ob = rig.cams[n].ground(T['p1'][m, 0], T['p1'][m, 1])
        g0[m], g1[m], ok[m] = a, b, oa & ob
    reach = np.hypot(g0[:, 0], g0[:, 1])
    ok &= reach < 9000
    # error is counted as a share of how far the ground moved in that frame pair (otherwise the fit
    # can cheat by shrinking all movement to nothing); a point further away is known less well
    moved = np.linalg.norm(g1 - g0, axis=1)
    per_pair = np.array([np.median(moved[ok & (T['pair'] == p)]) if (ok & (T['pair'] == p)).any() else 0.0
                         for p in range(T['npairs'])])
    sigma = (0.04 * np.maximum(per_pair[T['pair']], 40) + 3) * (1 + reach / 2500)
    w = ok / sigma ** 2
    for _ in range(3):                                         # fit the sheet, down-weighting what does not belong
        res, ang, shift = sheet_fit(g0, g1, w, T['pair'], T['npairs'])
        e = np.linalg.norm(res, axis=1) / sigma
        w = ok / sigma ** 2 / (1 + (e / 2.0) ** 2)
    e = np.where(ok, np.clip(np.linalg.norm(res, axis=1) / sigma, 0, 8), 8)
    # the middle of the rear axle must not move sideways (z is the second coordinate)
    slip = shift[:, 1] + np.sin(ang) * REAR_AXLE_X
    out = np.concatenate([e, slip / (0.04 * np.maximum(per_pair, 40) + 3), x[:-2] * 0.3, (x[-2:] - T['k0']) * 3])
    if full:
        return rig, res, ok, sigma, ang, shift, slip, per_pair
    return out


def load_tracks(path, max_pairs=260, seed=1):
    rows = np.load(path)['rows']
    pairs = np.unique(rows[:, 0])
    rng = np.random.default_rng(seed)
    if len(pairs) > max_pairs:
        pairs = np.sort(rng.choice(pairs, max_pairs, replace=False))
    keep = np.isin(rows[:, 0], pairs)
    rows = rows[keep]
    remap = {p: i for i, p in enumerate(pairs)}
    return dict(pair=np.array([remap[p] for p in rows[:, 0]]), npairs=len(pairs), cam=rows[:, 1].astype(int),
                p0=rows[:, 2:4], p1=rows[:, 4:6])


def summary(x, start, T, title):
    rig, res, ok, sigma, ang, shift, slip, per_pair = residuals(x, start, T, full=True)
    n = np.linalg.norm(res, axis=1)
    print(f'  ground moved per frame pair: median {np.median(per_pair):.0f} mm; turning pairs (over 0.5 deg): {int((np.abs(np.degrees(ang)) > 0.5).sum())}')
    print(f'{title}: left-over ground movement, median per camera (mm):',
          '  '.join(f'{nm} {np.median(n[ok & (T["cam"] == i)]):.0f}' for i, nm in enumerate(NAMES)),
          f'| rear-axle side slip {np.median(np.abs(slip)):.0f} mm')
    return rig


if __name__ == '__main__':
    T = load_tracks(sys.argv[1])
    start = OwnRig.first_guess()
    c0 = start.cams['front']
    T['k0'] = np.array([c0.k1, c0.k2])
    x0 = np.zeros(4 * PER_CAM + 2); x0[-2:] = T['k0']
    print(f'{len(T["cam"])} tracks in {T["npairs"]} frame pairs')
    summary(x0, start, T, 'start ')
    lo = np.concatenate([np.tile([-0.4, -0.4, -0.4, -0.3, -1.5, -1.5], 4), [-0.2, -0.05]])
    hi = np.concatenate([np.tile([0.4, 0.4, 0.4, 0.3, 1.5, 1.5], 4), [0.2, 0.05]])
    fit = least_squares(residuals, x0, args=(start, T), bounds=(lo, hi), loss='soft_l1', f_scale=1.0, max_nfev=40, verbose=0)
    rig = summary(fit.x, start, T, 'fitted')
    for n in NAMES:
        s, c = start.cams[n], rig.cams[n]
        turn = np.degrees(np.arccos(np.clip((np.trace(s.basis.T @ c.basis) - 1) / 2, -1, 1)))
        print(f'  {n:5s} f {s.f:6.1f} -> {c.f:6.1f}   centre {s.center.round(0)} -> {c.center.round(0)}   turned {turn:4.1f} deg   looks {c.basis[:, 2].round(3)}')
    print(f'  lens k1 {T["k0"][0]:.4f} -> {fit.x[-2]:.4f}, k2 {T["k0"][1]:.5f} -> {fit.x[-1]:.5f}')
    rig.save(sys.argv[2], note='fitted from ' + sys.argv[1])

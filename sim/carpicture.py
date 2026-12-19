"""A plain top-view drawing of the car at true size (our own drawing, not the stock app's picture).

Colours from the owner's photos of the car: EV Teal Blue body and roof, light teal band across the
nose, black mirrors.

Front is up. The picture covers the car's length and its width over the mirrors.
"""
import numpy as np
import cv2
import car

PAINT = (96, 72, 26)            # the car's dark teal blue (from the owner's photos of 15 Dec 2026), blue-green-red
ACCENT = (205, 172, 62)         # the light teal band across the nose, just under the front camera
ROOF = (96, 72, 26)             # the roof is body colour (the owner, 15 Dec 2026: "Roof also same color, not black")
GLASS = (58, 50, 44)
DARK = (28, 26, 24)


def _poly(img, pts, colour, k):
    cv2.fillPoly(img, [np.round(np.array(pts) * k).astype(np.int32)], colour, cv2.LINE_AA)


def _half_width(y, length, width):
    """Half width of the body at distance y back from the front: a rounded nose, a squarer tail (a hatchback)."""
    half = width / 2
    nose, tail = 430.0, 260.0
    if y < nose:
        t = 1 - y / nose
        return half * (1 - t ** 2.3) ** (1 / 2.3) * 1.0 if y > 0 else 0.0
    if y > length - tail:
        t = 1 - (length - y) / tail
        return half * (1 - t ** 3.6) ** (1 / 3.6) if y < length else 0.0
    return half


ROOT = __import__('os').path.join(__import__('os').path.dirname(__import__('os').path.abspath(__file__)), '..', '')   # the repository's top folder
RENDERED = ROOT + 'calib/car_top.png'     # from car3d.py: the 3D model seen from above, in the car's colour
RENDERED_FOLDED = ROOT + 'calib/car_top_folded.png'     # the same with the mirrors folded


def draw(mm_per_px, folded=False):
    """Returns (picture BGR, cover 0..1, x of the car's centre line in px, y of the car's front in px).

    The picture drawn from the 3D model when there is one (calib/car_top.png with car_top.json), else the plain drawing."""
    import json
    import os
    src = RENDERED_FOLDED if folded else RENDERED
    if os.path.exists(src) and not os.environ.get('PLAIN_CAR'):
        info = json.load(open(RENDERED[:-4] + '.json'))
        im = cv2.imread(src, cv2.IMREAD_UNCHANGED)
        k = info['mm_per_px'] / mm_per_px
        im = cv2.resize(im, (int(round(im.shape[1] * k)), int(round(im.shape[0] * k))), interpolation=cv2.INTER_AREA)
        return im[..., :3].copy(), im[..., 3].astype(np.float32) / 255.0, info['centre_x_mm'] / mm_per_px, info['front_y_mm'] / mm_per_px
    return draw_plain(mm_per_px)


def draw_plain(mm_per_px):
    """The plain drawing: (picture BGR, cover 0..1, x of the car's centre line in px, y of the car's front in px).

    Proportions of a Tiago: short bonnet, roof running almost to the tail, a short steep rear window, no boot.
    """
    k = 4.0 / mm_per_px                                   # drawn four times larger, then reduced
    L, W, WM = car.LENGTH, car.WIDTH, car.MIRROR_TIP_TO_TIP
    margin = 20
    wpx, hpx = int((WM + 2 * margin) * k), int((L + 2 * margin) * k)
    img = np.zeros((hpx, wpx, 3), np.uint8)
    alpha = np.zeros((hpx, wpx), np.uint8)
    cx, top = (WM / 2 + margin), margin

    def P(x, y):                                          # x across from the centre line, y back from the front, mm
        return (cx + x, top + y)

    ys = np.concatenate([np.linspace(0, 430, 40), np.linspace(430, L - 260, 20)[1:], np.linspace(L - 260, L, 40)[1:]])
    side = [(_half_width(y, L, W), y) for y in ys]
    body = [P(x, y) for x, y in side] + [P(-x, y) for x, y in side[::-1]]
    for layer, colour in ((alpha, 255), (img, PAINT)):
        _poly(layer, body, colour, k)
    # mirrors, at the place the mirror cameras were measured
    my = car.MIRROR_CAMERA_FROM_FRONT
    for s in (-1, 1):
        m = [P(s * (W / 2 - 30), my - 75), P(s * (WM / 2 - 25), my - 45), P(s * WM / 2, my + 15), P(s * (WM / 2 - 30), my + 70), P(s * (W / 2 - 30), my + 55)]
        for layer, colour in ((alpha, 255), (img, DARK)):
            _poly(layer, m, colour, k)
    # shading towards the sides, so it reads as a rounded body
    shade = np.linspace(-1, 1, wpx)[None, :] ** 2
    img[:] = (img.astype(np.float32) * (1 - 0.38 * shade[..., None] * (alpha[..., None] > 0))).astype(np.uint8)
    # mm back from the front: windscreen base and top, roof end, rear window end
    ws0, ws1, roof1, rw1 = 880, 1400, 3210, 3470
    bright = tuple(int(min(255, c * 1.25)) for c in PAINT)
    # bonnet crease lines
    for s in (-1, 1):
        cv2.line(img, tuple(np.round(np.array(P(s * 380, 110)) * k).astype(int)), tuple(np.round(np.array(P(s * 600, ws0 - 30)) * k).astype(int)),
                 tuple(int(c * 0.82) for c in PAINT), max(1, int(10 * k)), cv2.LINE_AA)
    _poly(img, [P(-640, ws0), P(640, ws0), P(575, ws1), P(-575, ws1)], GLASS, k)                    # windscreen
    _poly(img, [P(-560, roof1), P(560, roof1), P(625, rw1), P(-625, rw1)], GLASS, k)                # rear window, short and steep
    for s in (-1, 1):                                                                              # side windows, three panes
        _poly(img, [P(s * 660, ws0 + 110), P(s * 745, ws0 + 330), P(s * 745, roof1 + 60), P(s * 655, roof1 + 230),
                    P(s * 600, roof1), P(s * 605, ws1)], GLASS, k)
        for y in (1950, 2760):                                                                     # door pillars
            _poly(img, [P(s * 600, y - 25), P(s * 750, y - 25), P(s * 750, y + 25), P(s * 600, y + 25)], tuple(int(c * 0.8) for c in PAINT), k)
    _poly(img, [P(-575, ws1), P(575, ws1), P(560, roof1), P(-560, roof1)], ROOF, k)                # roof, black
    _poly(img, [P(-470, ws1 + 90), P(470, ws1 + 90), P(455, roof1 - 90), P(-455, roof1 - 90)], tuple(int(c * 1.35) for c in ROOF), k)
    _poly(img, [P(-560, roof1 - 30), P(560, roof1 - 30), P(560, roof1 + 25), P(-560, roof1 + 25)], tuple(int(c * 0.75) for c in PAINT), k)  # spoiler
    cv2.circle(img, tuple(np.round(np.array(P(0, roof1 - 170)) * k).astype(int)), int(22 * k), (90, 90, 90), -1, cv2.LINE_AA)  # aerial
    # the teal band across the nose, following the front edge a little way in
    band = [(x, y) for x, y in side if 60 <= y <= 330]
    outer = [P(x - 18, y + 22) for x, y in band]
    inner = [P(x - 70, y + 70) for x, y in band]
    _poly(img, [P(-q[0] + 2 * cx - 2 * cx, 0) for q in []] + [(2 * cx - px, py) for px, py in outer[::-1]] + [P(0, 45)] + outer + inner[::-1] + [P(0, 100)] + [(2 * cx - px, py) for px, py in inner], ACCENT, k)
    for s in (-1, 1):
        _poly(img, [P(s * 400, 70), P(s * 640, 170), P(s * 735, 330), P(s * 700, 350), P(s * 470, 190)], (235, 235, 225), k)          # headlights
        _poly(img, [P(s * 610, L - 40), P(s * 790, L - 190), P(s * 810, L - 330), P(s * 760, L - 330), P(s * 640, L - 130)], (45, 45, 200), k)   # tail lights
    small = (int(round(wpx / 4)), int(round(hpx / 4)))
    return (cv2.resize(img, small, interpolation=cv2.INTER_AREA), cv2.resize(alpha, small, interpolation=cv2.INTER_AREA) / 255.0,
            cx / mm_per_px, top / mm_per_px)


def paste(view, grid, mm_per_px):
    """Draws the car over a bird view whose ground points are `grid` (front of the car up)."""
    pic, cover, cxp, topp = draw(mm_per_px)
    col0 = (0 - grid[0, 0, 2]) / mm_per_px - cxp          # column of the picture's left edge
    row0 = (grid[0, 0, 0] - car.LENGTH / 2) / mm_per_px - topp
    c0, r0 = int(round(col0)), int(round(row0))
    h, w = pic.shape[:2]
    out = view.copy()
    r1, c1 = max(r0, 0), max(c0, 0)
    r2, c2 = min(r0 + h, view.shape[0]), min(c0 + w, view.shape[1])
    a = cover[r1 - r0:r2 - r0, c1 - c0:c2 - c0, None]
    out[r1:r2, c1:c2] = (pic[r1 - r0:r2 - r0, c1 - c0:c2 - c0] * a + out[r1:r2, c1:c2] * (1 - a)).astype(np.uint8)
    return out

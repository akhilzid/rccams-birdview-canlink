"""A made-up drive over a flat chessboard, as the four cameras would see it: a video to play through the app in
place of the cameras (the `sim` build's start option "play"), for pictures of the app that show no real place.

Each camera's picture is worked out from the calibration: every pixel's ray is followed to the ground
(owncam.OwnCamera.ground), the ground point is carried from the car to the board by where the car is at that
moment, and the board's colour there is the pixel. Above the horizon: a plain sky. Nothing stands up on the board
and the car's own body is not drawn, so this shows the bird view at its best: flat ground only.

The board: 0.5 m squares, dark and light, each a little different and finely speckled (a board of identical squares
looks the same after every half metre, which the app's own measuring of movement from the picture cannot tell apart),
with a coloured square here and there to follow by eye.

Mirrors folded for a while (--folded): the side cameras' pictures are then worked out from the folded calibration, and
the car's own edges are drawn into them where the app looks for them (--pairs, the points of calib/fold_pairs.json:
with a mirror folded the car's door stands at a fixed place in its camera's picture, and the app tells the fold by the
step in brightness across that edge). They are drawn as a faint shade along the edge, not as the car really looks.

usage: synth_board.py out.mp4 [calibration.json] [--plan=drive|straight|stand|arc] [--folded=calibration_folded.json:from_s:to_s] [--pairs=fold_pairs.json]
writes out.mp4 (1920x1080, the four pictures as the cameras' 2x2 tile, 25 a second) and out.csv (time s, x mm, z mm,
heading rad, the rear wheels' turns a minute with - for backwards, steering wheel degrees to the right, mirrors
folded 0/1): the values to tell the app beside the video
"""
import os, subprocess, sys
import numpy as np
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from owncam import OwnRig
from camera import NAMES

FPS = 25
W, H = 1920, 1080                 # the tile as the app records it: each camera 960 x 540
SQUARE = 500.0                    # mm
FAR = 14000.0                     # mm: beyond this the board fades into its average grey (squares smaller than a pixel)
WHEELBASE = 2400.0                # the figures of the app's own wheel model (WheelOdo, GroundFill)
AXLE_TO_MIDDLE = 1214.5
STEER_RATIO = 16.43               # steering wheel degrees to a road-wheel degree
TYRE_ROUND = 1804.0               # mm a turn of the wheel
SCALE = 1.03                      # wheel distance to distance on the cameras' ground, as the app takes it


def hash2(i, j, salt=0):
    """A fixed pseudo-random number 0..1 for each pair of whole numbers."""
    h = (i * 374761393 + j * 668265263 + salt * 2147483647) & 0xFFFFFFFF
    h = (h ^ (h >> 13)) * 1274126177 & 0xFFFFFFFF
    return ((h ^ (h >> 16)) & 0xFFFF) / 65535.0


def board(wx, wz):
    """The board's colour (B, G, R, 0..255) at ground points wx, wz (mm, arrays)."""
    i = np.floor(wx / SQUARE).astype(np.int64); j = np.floor(wz / SQUARE).astype(np.int64)
    light = ((i + j) & 1).astype(np.float32)
    tint = hash2(i, j) - 0.5                                    # each square its own shade: dark ones 25-85, light ones 150-235
    fi = np.floor(wx / 62.5).astype(np.int64); fj = np.floor(wz / 62.5).astype(np.int64)
    speck = hash2(fi, fj, 7) - 0.5                              # fine speckle, 6 cm
    bi = np.floor(wx / 3000).astype(np.int64); bj = np.floor(wz / 3000).astype(np.int64)
    patch = hash2(bi, bj, 11) - 0.5                             # and 3 m patches a little lighter or darker, like laid paving
    v = np.where(light > 0, 192 + tint * 85, 55 + tint * 60) + speck * 22 + patch * 24
    out = np.stack([v, v, v], -1)
    pick = hash2(i, j, 3)                                       # about one square in twenty is coloured
    for lo, hi, col in ((0.000, 0.018, (60, 60, 215)), (0.018, 0.035, (205, 120, 40)), (0.035, 0.050, (50, 200, 235))):
        m = (pick >= lo) & (pick < hi)
        out[m] = np.array(col, np.float32) * (0.85 + 0.3 * (speck[m, None] + 0.5))
    # the squares' edges, a thin darker line: it makes the seams between cameras easy to judge
    ex = np.abs((wx / SQUARE) - np.round(wx / SQUARE)) * SQUARE; ez = np.abs((wz / SQUARE) - np.round(wz / SQUARE)) * SQUARE
    out[(ex < 6) | (ez < 6)] *= 0.55
    return out


PLANS = {
    # (seconds, turns a minute at the part's end, + forwards / - backwards; steering wheel degrees at its end, + right)
    # (gently: over 0.6 m/s2 the app takes the body as swaying and paints no ground, as it does on the car)
    'drive': [(2.0, 0, 0), (6.0, 55, 0), (4.0, 55, 0), (2.0, 55, -260), (5.0, 55, -260), (2.0, 55, 0), (6.0, 0, 0), (1.5, 0, 0),
              (4.0, -37, 0), (2.0, -37, 200), (4.0, -37, 200), (4.0, 0, 200), (1.5, 0, 200)],
    'straight': [(2.0, 0, 0), (4.0, 28, 0), (18.0, 28, 0), (4.0, 0, 0), (1.0, 0, 0)],
    # standing for a while (to fold the mirrors with nothing remembered beside the car), then slowly on
    'stand': [(8.0, 0, 0), (4.0, 28, 0), (8.0, 28, 0), (4.0, 0, 0), (1.0, 0, 0)],
    # forwards and back on one arc, the steering wheel turned to the left all through (to try which way the car rolls)
    'arc': [(2.0, 0, -200), (2.0, 28, -200), (4.0, 28, -200), (2.0, 0, -200), (1.5, 0, -200), (2.0, -28, -200), (3.0, -28, -200), (2.0, 0, -200), (1.0, 0, -200)],
}


def drive(plan):
    """The car's way, picture by picture: (t, x, z, heading, rear wheels' turns a minute, steering wheel degrees to the
    right, reverse). x forward, z right at the start. Moved exactly as the app's own wheel model moves it (WheelOdo:
    distance from the rear wheels' whole turns a minute, the bend from the steering wheel through one ratio about the
    rear axle), so that the wheel values told beside the video and the pictures agree."""
    rows = []; th = 0.0; rpm = 0.0; st = 0.0; t = 0.0
    rx, rz = -AXLE_TO_MIDDLE, 0.0                               # the rear axle's middle: the point that follows the heading
    for dur, rpm1, st1 in plan:
        n = int(round(dur * FPS)); rpm0, st0 = rpm, st
        for k in range(n):
            f = (k + 1) / n
            rpm = rpm0 + (rpm1 - rpm0) * f; st = st0 + (st1 - st0) * f
            whole = int(round(rpm)); tenth = int(round(st * 10))          # what is told: whole turns a minute, tenths of a degree
            mm = whole * TYRE_ROUND * SCALE / 60.0 / FPS
            th += mm * np.tan(np.radians(tenth / 10.0 / STEER_RATIO)) / WHEELBASE
            rx += mm * np.cos(th); rz += mm * np.sin(th)
            t += 1 / FPS
            rows.append((t, rx + AXLE_TO_MIDDLE * np.cos(th), rz + AXLE_TO_MIDDLE * np.sin(th), th, whole, tenth / 10.0))
    return rows


def main():
    args = [a for a in sys.argv[1:] if not a.startswith('--')]
    out = args[0]
    here = os.path.dirname(os.path.abspath(__file__))
    rig = OwnRig.load(args[1] if len(args) > 1 else os.path.join(here, '..', 'calib', 'pm_v4.json'))
    folded = None; fold_from = fold_to = -1.0; plan_name = 'drive'; bands = {}
    for a in sys.argv[1:]:
        if a.startswith('--folded'):
            p, f0, f1 = a.split('=', 1)[1].split(':'); folded = OwnRig.load(p); fold_from, fold_to = float(f0), float(f1)
        if a.startswith('--plan'): plan_name = a.split('=', 1)[1]
        if a.startswith('--pairs'):
            # each pair: the edge's darker side first (960 x 540 a camera, the right camera's 960 further right);
            # a dark disc just behind the darker point, clear of the brighter one: together a band along the edge
            import json, cv2
            pr = json.load(open(a.split('=', 1)[1]))['probes']
            for n, off in (('left', 0), ('right', 960)):
                m = np.zeros((H // 2, W // 2), np.uint8)
                for x1, y1, x2, y2 in pr[n]['folded']:
                    u = np.array([x1 - x2, y1 - y2]); u = u / max(np.hypot(*u), 1e-6)
                    cv2.circle(m, (int(round(x1 - off + u[0] * 10)), int(round(y1 + u[1] * 10))), 12, 255, -1, cv2.LINE_AA)
                bands[n] = (m.astype(np.float32) / 255.0)[..., None]

    def lay(r):
        """For each camera of a rig: where its pixels' rays meet the ground (car's frame), and which do."""
        d = {}
        cw, ch = W // 2, H // 2
        py, px = np.mgrid[0:ch, 0:cw].astype(np.float64)
        for n in NAMES:
            c = r.cams[n]
            qx, qy = (px + 0.5) * (c.size[0] / cw), (py + 0.5) * (c.size[1] / ch)
            g, down = c.ground(qx, qy)
            dist = np.hypot(g[..., 0], g[..., 1])
            lens = np.hypot(qx - c.center[0], qy - c.center[1]) <= c.radius(np.radians(98))      # inside the lens's circle
            d[n] = (g[..., 0].astype(np.float32), g[..., 1].astype(np.float32), down & (dist < FAR * 2.5), lens,
                    np.clip((dist - FAR * 0.45) / (FAR * 0.55), 0, 1).astype(np.float32)[..., None],
                    (int(c.offset[0] * W), int(c.offset[1] * H)))
        return d
    open_lay = lay(rig); fold_lay = lay(folded) if folded is not None else None
    sky = np.linspace(1, 0, H // 2, dtype=np.float32)[:, None, None]
    sky = np.broadcast_to(np.array((235, 215, 190), np.float32) * (0.75 + 0.25 * sky), (H // 2, W // 2, 3))

    rows = drive(PLANS[plan_name])
    enc = subprocess.Popen(['ffmpeg', '-loglevel', 'error', '-y', '-f', 'rawvideo', '-pix_fmt', 'bgr24', '-s', '%dx%d' % (W, H), '-r', str(FPS),
                            '-i', '-', '-c:v', 'libx264', '-preset', 'medium', '-crf', '20', '-pix_fmt', 'yuv420p', '-g', str(FPS), out], stdin=subprocess.PIPE)
    with open(os.path.splitext(out)[0] + '.csv', 'w') as fh:
        fh.write('t_s,x_mm,z_mm,heading_rad,rpm,steering_deg,folded\n')
        for (t, x, z, th, v, st) in rows:
            is_folded = fold_lay is not None and fold_from <= t < fold_to
            use = fold_lay if is_folded else open_lay
            frame = np.zeros((H, W, 3), np.float32)
            c_, s_ = np.cos(th), np.sin(th)
            for n in NAMES:
                gx, gz, down, lens, fade, (ox, oy) = use[n] if n in ('left', 'right') else open_lay[n]
                wx = x + gx * c_ - gz * s_; wz = z + gx * s_ + gz * c_
                col = board(wx, wz)
                col = col * (1 - fade) + 128.0 * fade
                pic = np.where(down[..., None], col, sky)
                if is_folded and n in bands: pic = pic * (1 - 0.40 * bands[n])      # a shade, enough of a step for the app (it reads 0.12-0.21 on the car)
                pic = np.where(lens[..., None], pic, 12.0)             # outside the lens's circle: dark, as a real fisheye's corners
                frame[oy:oy + H // 2, ox:ox + W // 2] = pic
            enc.stdin.write(np.clip(frame, 0, 255).astype(np.uint8).tobytes())
            fh.write('%.2f,%.0f,%.0f,%.4f,%d,%.1f,%d\n' % (t, x, z, th, v, st, is_folded))
    enc.stdin.close(); enc.wait()
    print('%d pictures, %.1f s, into %s' % (len(rows), len(rows) / FPS, out))


if __name__ == '__main__':
    main()

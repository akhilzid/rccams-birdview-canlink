"""The app's main screen, simulated from a recording: bird view on the left, one camera's view on the right,
guide lines on both. Reversing shows the rear view, going forward the front view; the moving lines follow
the bend the car is really on (read from the ground by motion.py, standing in for the steering signal).

usage: screen.py calibration.json recording.ts motion_tracks.npz out.mp4 [start_s] [length_s]
"""
import subprocess
import sys
import numpy as np
import cv2
import car
from owncam import OwnRig
from topview import ground_grid
from blend import Blender
from views import View, guide_lines, draw, label_distances
import motion

W, H, LEFT = 1280, 720, 440
MM = 15.0                                   # bird view: ground millimetres per pixel
EXT = (H / 2 * MM, H / 2 * MM, LEFT / 2 * MM)


def top_pixel(ground):
    px = np.stack([(ground[:, 1] + EXT[2]) / MM, (EXT[0] - ground[:, 0]) / MM], 1)
    ok = (px[:, 0] >= 0) & (px[:, 0] < LEFT) & (px[:, 1] >= 0) & (px[:, 1] < H)
    return px, ok


def text(img, s, at, size=0.7, colour=(255, 255, 255)):
    cv2.putText(img, s, at, cv2.FONT_HERSHEY_SIMPLEX, size, (0, 0, 0), 4, cv2.LINE_AA)
    cv2.putText(img, s, at, cv2.FONT_HERSHEY_SIMPLEX, size, colour, 2 if size >= 0.7 else 1, cv2.LINE_AA)


if __name__ == '__main__':
    calib, src, tracks, dst = sys.argv[1:5]
    start = float(sys.argv[5]) if len(sys.argv) > 5 else 0
    length = float(sys.argv[6]) if len(sys.argv) > 6 else 1e9
    rig = OwnRig.load(calib)
    t, travel, turn, gap = motion.series(rig, tracks)
    speed_s, curve_s = motion.smooth(t, travel, turn, gap)
    cap = cv2.VideoCapture(src)
    fps = cap.get(cv2.CAP_PROP_FPS) or 25
    fw, fh = int(cap.get(cv2.CAP_PROP_FRAME_WIDTH)), int(cap.get(cv2.CAP_PROP_FRAME_HEIGHT))
    cap.set(cv2.CAP_PROP_POS_MSEC, start * 1000)
    bird = Blender(rig, ground_grid(EXT, MM), (car.LENGTH / 2 + 40, -car.LENGTH / 2 - 40, car.WIDTH / 2 + 40), fw, fh)
    views = {1: View(rig, 'front', size=(W - LEFT, H)), -1: View(rig, 'rear', size=(W - LEFT, H))}
    enc = subprocess.Popen(['ffmpeg', '-hide_banner', '-loglevel', 'error', '-y', '-f', 'rawvideo', '-pix_fmt', 'bgr24',
                            '-s', f'{W}x{H}', '-r', str(fps), '-i', '-', '-c:v', 'libx264', '-preset', 'veryfast',
                            '-crf', '21', '-pix_fmt', 'yuv420p', dst], stdin=subprocess.PIPE)
    direction, n = -1, 0
    while n < length * fps:
        ok, frame = cap.read()
        if not ok:
            break
        now = start + n / fps
        sp, cv_ = motion.at(np.array([now]), t, speed_s, curve_s)
        sp, cv_ = float(sp[0]), float(np.clip(cv_[0], -1 / 3200, 1 / 3200))
        if abs(sp) > 140:                                        # about 0.5 km/h: enough to say which way
            direction = 1 if sp > 0 else -1
        lines = guide_lines(direction, cv_ if abs(sp) > 140 else 0.0)
        out = np.zeros((H, W, 3), np.uint8)
        top = bird.render(frame, memory=0.9 if n else 0.0)
        out[:, :LEFT] = draw(top, lines, top_pixel)
        v = views[direction]
        single = draw(v.render(frame), lines, v.to_pixel)
        out[:, LEFT:] = label_distances(single, v, direction)
        cv2.line(out, (LEFT, 0), (LEFT, H), (30, 30, 30), 2)
        text(out, 'REAR' if direction < 0 else 'FRONT', (LEFT + 18, 38), 0.9)
        text(out, f'{abs(sp) * 3.6e-3:.0f} km/h' + (' reversing' if sp < -140 else ''), (W - 250, 38), 0.8)
        if abs(sp) > 140 and abs(cv_) > 1e-5:
            text(out, f'steering {"right" if cv_ > 0 else "left"}, {abs(1e-3 / cv_):.0f} m circle', (LEFT + 18, H - 20), 0.6)
        enc.stdin.write(out.tobytes())
        n += 1
    enc.stdin.close()
    enc.wait()
    print(f'{dst}: {n} frames at {fps:g} per second')

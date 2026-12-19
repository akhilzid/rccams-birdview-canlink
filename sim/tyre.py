"""The front tyres in the mirror cameras' pictures when the steering is turned.

With the wheels straight the front wheels lie inside the car's own mask (calib/body_mask.png). Turned, the tyre
on the side steered towards swings out of the wheel arch and shows as a dark dome beyond that mask; on the other
side a strip of the tread shows. Laid onto the ground this is a dark patch beside the front wheel, and the ground
memory (memory.py (not included)) carried it under the car on a turn (the owner, 16 Dec 2026).

The areas were drawn by hand on the averaged pictures of the full-lock reversing in the recordings of
16 Dec 2026 (083142, 083243, 082037: 356 pictures at full left, 292 at full right; `check()` draws them again),
generously, and reaching into the body mask. They are the full-lock areas and are used whole from STEER_ON on:
between that and full lock a little more ground than needed is left out.

All positions are in the four-camera picture at 1920 x 1080 (left camera bottom left, right camera bottom right).
"""
import numpy as np
import cv2

STEER_ON = 120          # raw steering number (full lock is about 625) from which the areas are left out


def _left(points):      # from the enlarged check picture: left camera's part started at (340, 300), drawn 1.5 times
    return [(340 + x / 1.5, 540 + 300 + y / 1.5) for x, y in points]


def _right(points):     # right camera's part started at (100, 300) of its quarter, drawn 1.5 times, 780 to the right
    return [(960 + 100 + (x - 780) / 1.5, 540 + 300 + y / 1.5) for x, y in points]


ZONES = {
    'left': [    # steering to the left
        _left([(385, 300), (395, 250), (430, 210), (480, 190), (530, 198), (565, 230), (570, 260), (480, 290)]),
        _right([(1000, 170), (1220, 175), (1245, 245), (1000, 215)]),
    ],
    'right': [   # steering to the right
        _left([(250, 295), (270, 235), (335, 215), (485, 215), (495, 255), (380, 275), (300, 300)]),
        _right([(975, 200), (985, 150), (1030, 130), (1080, 135), (1130, 165), (1180, 200), (1230, 245), (1230, 275), (975, 235)]),
    ],
}


def picture_mask(side):
    """1 where the four-camera picture (1920 x 1080) shows a tyre with the steering turned to `side`."""
    m = np.zeros((1080, 1920), np.uint8)
    for poly in ZONES[side]:
        cv2.fillPoly(m, [np.round(np.array(poly)).astype(np.int32)], 1)
    return m


def blender_width(b):
    return getattr(b, 'frame_w', 1920.0)


def blender_height(b):
    return getattr(b, 'frame_h', 1080.0)


def ground_mask(blender, side):
    """Which points of the bird view take their picture from a tyre area. `blender`: a blend.Blender made with a
    picture size of 1 x 1 (positions as shares of the picture) or of the real size."""
    pm = picture_mask(side)
    hit = np.zeros(blender.w.shape[:2], bool)
    for k, (mx, my) in enumerate(blender.maps):
        whole = float(np.nanmax(mx)) > 2            # positions in picture points, not as shares of the picture
        px = np.clip(np.round(mx * (1920.0 / blender_width(blender) if whole else 1920.0)), 0, 1919).astype(int)
        py = np.clip(np.round(my * (1080.0 / blender_height(blender) if whole else 1080.0)), 0, 1079).astype(int)
        hit |= (blender.w[..., k] > 0) & (pm[py, px] > 0)
    return hit


def side_of(raw):
    """'left', 'right' or None for a raw steering number."""
    if raw is None or raw != raw:
        return None
    return 'left' if raw < -STEER_ON else 'right' if raw > STEER_ON else None

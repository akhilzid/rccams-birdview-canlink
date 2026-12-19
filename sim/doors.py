"""Doors and boot: what the car reports, which camera an open door puts out of use, and how that is shown.

Measured on the car (15 Dec 2026): byte 6 of CAN message 0x12, one bit each. The mirror cameras sit on the front
doors, the rear camera on the boot lid: with one of those open the camera looks somewhere else and its picture
no longer fits the others. The owner's wish: mark that camera inactive and show the door's state in its place;
for the boot, keep the rear view but warn.

In the bird view a front door's camera gives up its share while the door is open (blend.Blender.render(active=...)): the corners go wholly
to the neighbouring cameras, and the strip only that camera saw is left blank, hatched, with the door's name.
Rear doors move no camera: they are only drawn as open.
"""
import numpy as np
import cv2
import car

BITS = {'front_right': 0x40, 'front_left': 0x80, 'rear_right': 0x10, 'rear_left': 0x20, 'boot': 0x08}
CAMERA_OF = {'front_right': 'right', 'front_left': 'left', 'boot': 'rear'}       # the camera that moves with it
# Which of those cameras are taken out of the bird view while open. The boot is not (the owner, 15 Dec 2026: "leave
# the boot camera not blanked but with a warning"): its picture stays everywhere, with a warning and no reversing lines.
BLANKED = {'front_right', 'front_left'}
NAMES = ('front', 'right', 'rear', 'left')                                        # the order of the cameras everywhere
LABEL = {'front_right': 'RIGHT DOOR OPEN', 'front_left': 'LEFT DOOR OPEN', 'rear_right': 'REAR DOOR OPEN', 'rear_left': 'REAR DOOR OPEN', 'boot': 'BOOT OPEN'}

# Where the doors hinge and how long they are, mm, in the car's frame (x forward from the middle, z right).
# From the mirror camera's place (it sits about 0.2 m behind the front door's hinge) and the car's proportions;
# not measured on the car, and only used to draw the open door.
_FRONT_HINGE = car.LENGTH / 2 - car.MIRROR_CAMERA_FROM_FRONT + 200
LEAVES = {'front_right': (_FRONT_HINGE, 1, 1050), 'front_left': (_FRONT_HINGE, -1, 1050),
          'rear_right': (_FRONT_HINGE - 1080, 1, 880), 'rear_left': (_FRONT_HINGE - 1080, -1, 880)}
OPEN_ANGLE = 62.0        # drawn this far open, whatever the real angle is (the car only says open or shut)
RED, AMBER = (60, 60, 235), (0, 170, 255)


def state(byte6):
    """Which are open, from the car's byte."""
    return {n for n, bit in BITS.items() if byte6 & bit}


def active(open_set):
    """1 for each camera (front, right, rear, left) that still looks where the calibration says."""
    off = {CAMERA_OF[d] for d in open_set if d in BLANKED}
    return tuple(0.0 if n in off else 1.0 for n in NAMES)


def leaf(name):
    """The open door seen from above: a thin four-cornered shape on the ground plan, (4, 2) of x, z."""
    hinge_x, side, length = LEAVES[name]
    a = np.radians(OPEN_ANGLE)
    h = np.array([hinge_x, side * car.WIDTH / 2])
    tip = h + length * np.array([-np.cos(a), side * np.sin(a)])
    n = np.array([np.sin(a), side * np.cos(a)]) * 55
    return np.array([h - n, h + n, tip + n, tip - n])


def label_at(name):
    """Where a door's name stands on the bird view (x, z of the text's line): beside the car just ahead of the
    door's hinge, so that it does not lie on the open door itself, which swings out behind its hinge (since the
    model's own doors are drawn open, 16 Dec 2026; before, the name sat on the door's middle)."""
    hinge_x, side, length = LEAVES[name]
    return [hinge_x + 150.0, side * (car.WIDTH / 2 + 1500)]


def panels3d(open_set):
    """The open doors as upright panels for the 3D view: (n, 6) rows of x, y, z, red, green, blue; three rows a triangle."""
    out = []
    for d in sorted(open_set):
        if d == 'boot':
            x0, x1 = -car.LENGTH / 2 + 380, -car.LENGTH / 2 - 420          # the lid swung up and back
            q = [(x0, 1480, -600), (x0, 1480, 600), (x1, 1900, 600), (x1, 1900, -600)]
        else:
            hinge_x, side, length = LEAVES[d]
            a = np.radians(OPEN_ANGLE)
            hx, hz = hinge_x, side * car.WIDTH / 2
            tx, tz = hx - length * np.cos(a), hz + side * length * np.sin(a)
            q = [(hx, 330, hz), (tx, 330, tz), (tx, 1280, tz), (hx, 1280, hz)]
        c = np.array((RED if d in CAMERA_OF else AMBER)[::-1], np.float32) / 255
        for i in (0, 1, 2, 0, 2, 3):
            out.append(list(q[i]) + list(c))
    return np.array(out, np.float32).reshape(-1, 6)


def table():
    """Everything the app needs to show the doors, for pack.json: the app draws these shapes as they are."""
    out = []
    for name, bit in BITS.items():
        if name == 'boot':
            poly, at = boot_bar(), [-car.LENGTH / 2 - 700, 0.0]
        else:
            hinge_x, side, length = LEAVES[name]
            poly, at = leaf(name), label_at(name)
        col = (RED if name in CAMERA_OF else AMBER)[::-1]
        out.append(dict(name=name, bit=bit, camera=NAMES.index(CAMERA_OF[name]) if name in BLANKED else -1, colour=[int(c) for c in col],
                        label=LABEL[name], poly=[float(v) for v in poly.reshape(-1)], label_at=[float(v) for v in at],
                        panel=[float(v) for v in panels3d({name})[:, :3].reshape(-1)]))
    return out


def boot_bar():
    """The raised boot lid seen from above: a bar across the tail."""
    x = -car.LENGTH / 2 + 330
    return np.array([[x - 60, -620], [x + 60, -620], [x + 60, 620], [x - 60, 620]])


def mark_bird(img, to_px, blank, open_set, mm_per_px):
    """Draws the door states over a bird view. to_px: ground (k, 2) -> pixels; blank: where no active camera
    sees the ground although one normally does (from Blender.render)."""
    out = img.copy()
    if blank is not None and blank.any():
        # the strip without a picture: dark, with slanted lines, so it cannot be taken for empty ground
        yy, xx = np.indices(blank.shape)
        step = max(8, int(round(180 / mm_per_px)))
        hatch = ((xx + yy) % step) < max(2, step // 5)
        out[blank] = (38, 36, 34)
        out[blank & hatch] = (70, 66, 62)
    for d in sorted(open_set):
        colour = RED if d in CAMERA_OF else AMBER
        shape = boot_bar() if d == 'boot' else leaf(d)
        px = np.round(to_px(shape)).astype(np.int32)
        cv2.fillPoly(out, [px], colour, cv2.LINE_AA)
        cv2.polylines(out, [px], True, (255, 255, 255), 1, cv2.LINE_AA)
    # the names, once each, beside the car (the two rear doors share a name)
    done = set()
    for d in sorted(open_set):
        text = LABEL[d]
        if d == 'boot':
            at = to_px(np.array([[-car.LENGTH / 2 - 700, 0.0]]))[0]
        else:
            at = to_px(np.array([label_at(d)]))[0]
        key = (text, int(at[0] // 40), int(at[1] // 40))
        if key in done:
            continue
        done.add(key)
        size = 0.5
        (tw, th), _ = cv2.getTextSize(text, cv2.FONT_HERSHEY_SIMPLEX, size, 1)
        x = int(np.clip(at[0] - tw / 2, 4, out.shape[1] - tw - 4)); y = int(at[1])
        cv2.rectangle(out, (x - 4, y - th - 5), (x + tw + 4, y + 6), (20, 20, 20), -1)
        cv2.putText(out, text, (x, y), cv2.FONT_HERSHEY_SIMPLEX, size, RED if d in CAMERA_OF else AMBER, 1, cv2.LINE_AA)
    return out


def blank_view(size, text, sub='camera off while the door is open'):
    """What a single-camera view shows when its camera is out of use."""
    w, h = size
    img = np.full((h, w, 3), (34, 32, 30), np.uint8)
    yy, xx = np.indices((h, w))
    img[((xx + yy) % 44) < 6] = (52, 49, 46)
    for s, scale, dy, col, thick in ((text, 1.5, -10, RED, 3), (sub, 0.75, 40, (230, 230, 230), 2)):
        (tw, th), _ = cv2.getTextSize(s, cv2.FONT_HERSHEY_SIMPLEX, scale, thick)
        cv2.rectangle(img, (w // 2 - tw // 2 - 16, h // 2 + dy - th - 12), (w // 2 + tw // 2 + 16, h // 2 + dy + 12), (20, 20, 20), -1)
        cv2.putText(img, s, (w // 2 - tw // 2, h // 2 + dy), cv2.FONT_HERSHEY_SIMPLEX, scale, col, thick, cv2.LINE_AA)
    return img


def warn_view(img, text='BOOT OPEN', sub='the rear camera has moved with the boot lid: no guide lines'):
    """A warning across a view that is kept (the rear view with the boot open)."""
    out = img.copy()
    w = out.shape[1]
    cv2.rectangle(out, (0, 60), (w, 150), (20, 20, 160), -1)
    out[60:150] = cv2.addWeighted(out[60:150], 0.82, img[60:150], 0.18, 0)
    (tw, th), _ = cv2.getTextSize(text, cv2.FONT_HERSHEY_SIMPLEX, 1.3, 3)
    cv2.putText(out, text, (w // 2 - tw // 2, 105), cv2.FONT_HERSHEY_SIMPLEX, 1.3, (255, 255, 255), 3, cv2.LINE_AA)
    (tw, th), _ = cv2.getTextSize(sub, cv2.FONT_HERSHEY_SIMPLEX, 0.55, 1)
    cv2.putText(out, sub, (w // 2 - tw // 2, 137), cv2.FONT_HERSHEY_SIMPLEX, 0.55, (255, 255, 255), 1, cv2.LINE_AA)
    return out

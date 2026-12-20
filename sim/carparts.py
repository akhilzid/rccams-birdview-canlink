"""The car model's moving parts: doors, boot lid, mirrors, front wheels, and the lamps that blink.

The model (see car3d.py) comes in pieces that suit this: each door, the boot lid and each wheel is a group of its
own. The mirrors are part of the front doors' groups and are cut out here; the indicator lamps are cut out of the
lamp units by where they sit.

Everything is in the car's frame: x forward, y up, z right, mm, origin on the ground under the car's middle.
A part turns about a line through `pivot` along `axis` (right-hand rule) by `angle` degrees when it is fully
open / folded; `parent` names a part it rides on (the mirror on its door).

Where the numbers come from:
  doors, boot   the hinge lines read off the model (the door's front edge, the lid's top edge); the angles are
                a usual full opening, not measured: the car only says open or shut.
  mirrors       pivot and angle from the two camera calibrations (calib/pm_v4.json and pm_v4_folded.json): the
                left camera went 88 mm back and 47 mm in and turned 46 degrees, which is a turn about a point
                127 mm from the camera, at x 566, 770 mm out from the middle: the mirror's foot in the model.
  front wheels  turn about the upright through their middle by the road-wheel angle (from the steering, in the app).
  all wheels    roll about their own middles by the way the car has gone (from the speed, in the app).
"""
import numpy as np

# the model's groups -> our parts (everything else is the body)
GROUPS = {'door': 'door_fl', 'door.003': 'door_fr', 'door.001': 'door_rl', 'door.002': 'door_rr', 'boot': 'boot',
          'wheel_fl': 'spin_fl', 'wheel_fr': 'spin_fr', 'wheel_rl': 'spin_rl', 'wheel_rr': 'spin_rr'}
MIRROR_BEYOND = 900.0          # a piece of a front door that reaches further out than this is the mirror's head

DOOR_ANGLE = 60.0
BOOT_ANGLE = 78.0
MIRROR_ANGLE = 46.0
PARTS = {
    'door_fr': dict(pivot=(668.0, 0.0, 792.0), axis=(0.0, 1.0, 0.0), angle=DOOR_ANGLE, parent=''),
    'door_fl': dict(pivot=(668.0, 0.0, -792.0), axis=(0.0, 1.0, 0.0), angle=-DOOR_ANGLE, parent=''),
    'door_rr': dict(pivot=(-300.0, 0.0, 800.0), axis=(0.0, 1.0, 0.0), angle=DOOR_ANGLE, parent=''),
    'door_rl': dict(pivot=(-300.0, 0.0, -800.0), axis=(0.0, 1.0, 0.0), angle=-DOOR_ANGLE, parent=''),
    'boot': dict(pivot=(-1318.0, 1492.0, 0.0), axis=(0.0, 0.0, 1.0), angle=-BOOT_ANGLE, parent=''),
    'mirror_r': dict(pivot=(566.0, 0.0, 770.0), axis=(0.0, 1.0, 0.0), angle=-MIRROR_ANGLE, parent='door_fr'),
    'mirror_l': dict(pivot=(566.0, 0.0, -770.0), axis=(0.0, 1.0, 0.0), angle=MIRROR_ANGLE, parent='door_fl'),
    'wheel_fr': dict(pivot=(1088.3, 0.0, 691.3), axis=(0.0, 1.0, 0.0), angle=-1.0, parent=''),     # angle: per degree of
    'wheel_fl': dict(pivot=(1084.6, 0.0, -690.1), axis=(0.0, 1.0, 0.0), angle=-1.0, parent=''),    # steering to the right
    # The wheels themselves: they roll about their own middles (measured on the model: 309.9 mm above the ground,
    # which is also their radius), the front ones riding on the steering parts above. angle: per degree rolled
    # forwards (the top of the wheel going forwards is a turn against the right-hand rule about the axis to the right).
    'spin_fr': dict(pivot=(1088.3, 309.9, 691.3), axis=(0.0, 0.0, 1.0), angle=-1.0, parent='wheel_fr'),
    'spin_fl': dict(pivot=(1084.6, 309.9, -690.1), axis=(0.0, 0.0, 1.0), angle=-1.0, parent='wheel_fl'),
    'spin_rr': dict(pivot=(-1303.7, 309.9, 691.3), axis=(0.0, 0.0, 1.0), angle=-1.0, parent=''),
    'spin_rl': dict(pivot=(-1303.7, 309.9, -690.1), axis=(0.0, 0.0, 1.0), angle=-1.0, parent=''),
}
WHEEL_RADIUS = 309.9
ORDER = ['body'] + list(PARTS)

# The model is of the car with a gas tank in the boot: this car has none, and with the lid open it would show.
DROPPED_GROUPS = ('tank',)

# The indicator lamps: boxes in the car's frame (x0, x1, y0, y1, |z|0, |z|1) around the amber pieces of the model's
# lamp units (found by their colour in the model's lamp picture: the inner end of each headlamp, the upper band of
# each tail lamp); a lamp triangle whose middle lies in one is drawn as that side's indicator. `glow`: the middle
# of the lamp, where its halo is drawn (x, y, |z|).
LAMP_MATERIALS = ('front_light', 'rear_light')
INDICATORS = {
    'front': dict(box=(1625.0, 1695.0, 715.0, 830.0, 425.0, 540.0), glow=(1672.0, 772.0, 483.0)),
    'rear': dict(box=(-1720.0, -1600.0, 985.0, 1035.0, 520.0, 675.0), glow=(-1680.0, 1008.0, 600.0)),
    # In the mirrors (the owner, 16 Dec 2026: "there are indicator lamps in the mirrors"). The model has the lens as
    # a piece of its own: a strip 30 mm high along the head's front and outer end, between the cap and the lower
    # shell, of the black material. A piece of a mirror's head that lies wholly in this box is that lamp.
    'mirror': dict(box=(420.0, 575.0, 1065.0, 1106.0, 855.0, 975.0), glow=(520.0, 1086.0, 935.0), half_mm=140.0),
}
GLOW_MM = 230.0                # the halo's half width

# The lamps that burn steadily. The car's adapter reports one "lights on" for parking lamps and headlamps alike
# (the owner's lamp test, 16 Dec 2026) and reverse gear; it does not report the brake. Boxes as above, around
# pieces of the model's lamp units: the headlamp's reflectors, the tail lamp's red body, its white part: the
# reversing lamp, on the right side only (the owner, 16 Dec 2026: "a white light at the right side of the tail
# lamp, nothing on the left"; the model has the white part on both). `level`: how brightly the piece shines;
# `sides`: 'l', 'r' or both.
STEADY = {
    'rev': dict(box=(-1725.0, -1610.0, 935.0, 992.0, 500.0, 665.0), glow=(-1700.0, 963.0, 583.0), half_mm=140.0, level=1.0, sides='r'),
    'head': dict(box=(1430.0, 1560.0, 735.0, 860.0, 495.0, 710.0), glow=(1520.0, 800.0, 575.0), half_mm=260.0, level=1.0),
    'tail': dict(box=(-1755.0, -1560.0, 865.0, 1040.0, 475.0, 740.0), glow=(-1715.0, 950.0, 615.0), half_mm=190.0, level=0.7),
    # Two lamps the model has no piece of its own for: only their light is drawn (19 Dec 2026, when the car's own
    # signals for the brake and the daytime lamps were being used for the car's picture): the high stop lamp at the
    # spoiler's rear edge (the model's roof ends at x -1400..-1500, y 1494), and the daytime lamps low in the front
    # bumper (the body's front at y 400..500, |z| 560 is at x 1748).
    'stop': dict(box=None, glow=(-1470.0, 1480.0, 0.0), half_mm=170.0, level=1.0, sides='c'),
    'drl': dict(box=None, glow=(1800.0, 450.0, 560.0), half_mm=150.0, level=1.0),      # (50 mm ahead of the bumper: at 1755 the body hid it from above)
}
# every lamp by number, as the app's tables name them, with the colour it shines in
LAMPS = ['', 'l', 'r', 'head', 'tail', 'rev', 'stop', 'drl']
AMBER = (1.0, 0.50, 0.02)
COLOUR = {'': (0.0, 0.0, 0.0), 'l': AMBER, 'r': AMBER, 'head': (1.0, 0.96, 0.84), 'tail': (1.0, 0.05, 0.03), 'rev': (1.0, 1.0, 0.94),
          'stop': (1.0, 0.05, 0.03), 'drl': (0.90, 0.96, 1.0)}
BLINK_S = 0.72                 # one flash and one pause: about 83 a minute (the car reports "on", not each flash)


def rotation(axis, deg):
    a = np.asarray(axis, np.float64); a = a / np.linalg.norm(a)
    t = np.radians(deg); c, s = np.cos(t), np.sin(t)
    x, y, z = a
    return np.array([[c + x * x * (1 - c), x * y * (1 - c) - z * s, x * z * (1 - c) + y * s],
                     [y * x * (1 - c) + z * s, c + y * y * (1 - c), y * z * (1 - c) - x * s],
                     [z * x * (1 - c) - y * s, z * y * (1 - c) + x * s, c + z * z * (1 - c)]])


def matrix(name, amount):
    """4x4 for one part: `amount` 0..1 of its full turn (for the front wheels: degrees of steering to the right).
    Its parent's turn is not in it: see `pose`."""
    m = np.eye(4)
    d = PARTS.get(name)
    if d is None or amount == 0:
        return m
    r = rotation(d['axis'], d['angle'] * amount)
    p = np.array(d['pivot'])
    m[:3, :3] = r
    m[:3, 3] = p - r @ p
    return m


def pose(amounts):
    """{part: amount} -> {part: 4x4}, parents' turns included."""
    out = {}
    for name, d in PARTS.items():
        m = matrix(name, amounts.get(name, 0.0))
        if d['parent']:
            m = matrix(d['parent'], amounts.get(d['parent'], 0.0)) @ m
        out[name] = m
    return out


def _components(p, idx):
    """Which connected piece each triangle belongs to (points at the same place count as one)."""
    key = np.round(p / 0.5).astype(np.int64)
    _, inv = np.unique(key, axis=0, return_inverse=True)
    inv = inv.reshape(-1)
    t = inv[idx].reshape(-1, 3)
    parent = np.arange(inv.max() + 1)

    def find(a):
        while parent[a] != a:
            parent[a] = parent[parent[a]]
            a = parent[a]
        return a
    for a, b, c in t:
        ra = find(a)
        parent[find(b)] = ra
        parent[find(c)] = ra
    root = np.array([find(a) for a in range(len(parent))])
    return root[t[:, 0]]


def split(group, material, p, idx):
    """One piece of the model -> [(part name, lamp name or '', triangles' indices)]: the mirror's head cut out of a
    front door, the indicator's triangles out of a lamp unit."""
    if group.strip() in DROPPED_GROUPS:
        return []
    part = GROUPS.get(group, 'body')
    tri = idx.reshape(-1, 3)
    if part in ('door_fl', 'door_fr'):
        lab = _components(p, idx)
        reach = np.zeros(lab.max() + 1)
        np.maximum.at(reach, lab, np.abs(p[tri][:, :, 2]).max(1))
        head = reach[lab] > MIRROR_BEYOND
        # the indicator's lens in the head: a piece that lies wholly inside its box
        b = INDICATORS['mirror']['box']
        q = np.abs(p[tri])                                  # |z|: the same box serves both sides (x and y are positive there)
        lo = np.full((lab.max() + 1, 3), np.inf); hi = np.full((lab.max() + 1, 3), -np.inf)
        np.minimum.at(lo, lab, q.min(1)); np.maximum.at(hi, lab, q.max(1))
        inside = (lo[:, 0] > b[0]) & (hi[:, 0] < b[1]) & (lo[:, 1] > b[2]) & (hi[:, 1] < b[3]) & (lo[:, 2] > b[4]) & (hi[:, 2] < b[5])
        lens = head & inside[lab] & ('primary' not in material)
        side = 'l' if part == 'door_fl' else 'r'
        out = []
        if (~head).any():
            out.append((part, '', tri[~head].reshape(-1)))
        if (head & ~lens).any():
            out.append(('mirror_' + side, '', tri[head & ~lens].reshape(-1)))
        if lens.any():
            out.append(('mirror_' + side, side, tri[lens].reshape(-1)))
        return out
    if any(k in material for k in LAMP_MATERIALS):
        mid = p[tri].mean(1)
        out, rest = [], np.ones(len(tri), bool)
        for where, d in INDICATORS.items():
            b = d['box']
            if b is None:
                continue
            inside = (mid[:, 0] > b[0]) & (mid[:, 0] < b[1]) & (mid[:, 1] > b[2]) & (mid[:, 1] < b[3]) & (np.abs(mid[:, 2]) > b[4]) & (np.abs(mid[:, 2]) < b[5])
            for side, sel in (('l', inside & (mid[:, 2] < 0)), ('r', inside & (mid[:, 2] > 0))):
                sel = sel & rest
                if sel.any():
                    out.append((part, side, tri[sel].reshape(-1)))
                    rest &= ~sel
        for name, d in STEADY.items():                       # in this order: the reversing lamp lies inside the tail lamp's box
            b = d['box']
            if b is None:                                    # (a lamp of light alone)
                continue
            sel = rest & (mid[:, 0] > b[0]) & (mid[:, 0] < b[1]) & (mid[:, 1] > b[2]) & (mid[:, 1] < b[3]) & (np.abs(mid[:, 2]) > b[4]) & (np.abs(mid[:, 2]) < b[5])
            sides = d.get('sides', 'lr')
            if 'l' not in sides:
                sel &= mid[:, 2] > 0
            if 'r' not in sides:
                sel &= mid[:, 2] < 0
            if sel.any():
                out.append((part, name, tri[sel].reshape(-1)))
                rest &= ~sel
        if rest.any():
            out.append((part, '', tri[rest].reshape(-1)))
        return out
    return [(part, '', idx)]


def glows():
    """The halos: (lamp name, x, y, z, the part it rides on, half width in mm)."""
    out = []
    for where, d in INDICATORS.items():
        x, y, z = d['glow']
        h = d.get('half_mm', GLOW_MM)
        for side, sign in (('l', -1.0), ('r', 1.0)):
            out.append((side, x, y, sign * z, ('mirror_' + side) if where == 'mirror' else 'body', h))
    for name, d in STEADY.items():
        x, y, z = d['glow']
        if d.get('sides') == 'c':                           # one lamp on the car's middle
            out.append((name, x, y, 0.0, 'body', d['half_mm']))
            continue
        out += [(name, x, y, sign * z, 'body', d['half_mm']) for side, sign in (('l', -1.0), ('r', 1.0)) if side in d.get('sides', 'lr')]
    return out


def levels(indicator_l=0.0, indicator_r=0.0, lights=False, reverse=False, brake=False, drl=False):
    """How brightly each lamp shines: {lamp name: 0..1}."""
    return {'l': indicator_l, 'r': indicator_r, 'head': STEADY['head']['level'] if lights else 0.0,
            'tail': 1.0 if brake else STEADY['tail']['level'] if lights else 0.0, 'rev': STEADY['rev']['level'] if reverse else 0.0,
            'stop': 1.0 if brake else 0.0, 'drl': 1.0 if drl else 0.0}

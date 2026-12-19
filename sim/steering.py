"""The steering signal of the stereo, and what it means for the car's path.

Where it comes from: the CAN decoder box sends "5A A5 len type data... checksum" messages to the stereo
(/dev/ttyS3, read by com.flyaudio.carservice). Type 0x11 carries, at bytes 10 and 11, the steering wheel's
position as a signed 16-bit number (big-endian), and at byte 4 the bits park (8), reverse (4), lights (2),
ignition (1). The checksum is the sum of the bytes from `len` to the last data byte, minus 1.

Measured on the car, parked, 15 Dec 2026 (stock/facts/can_live_20261215.txt): positive = wheel to the right;
the ends reached were +623 (right) and -634 (left); "centre" by eye read +14; a message about every 0.2 s
while the wheel moves, one every 32 s while it is still.

Not measured: how tight the car really turns at a given number. `curve` below stretches a simple two-wheel
model between straight and the full lock, with the full lock set from the maker's turning circle. It must be
checked against a drive with this signal captured next to the recording.
"""
import re
import numpy as np
import car

RAW_FULL_RIGHT = 623
RAW_FULL_LEFT = -634
# Straight ahead is not midway between the locks (that would be -5.5). Checked against the car's real path on
# 16 Dec 2026 (steer_check.py, 2,200 pictures of five recordings with full-lock parking, movement read from the
# ground): the path is straight at about +20, and the best fit of this model put the centre at +21; by the owner's
# eye the wheel was centred at +14 on the 15th. Taken: +18. The locks then lie 652 to the left and 605 to the
# right of it, and with one and the same angle per unit both ways the right lock is the shallower one, as measured
# (circle of the rear axle: left 3.8 m, right 4.2 m fitted; this model gives 3.71 and 4.07). The measurements
# scatter by 15-20% from one manoeuvre to the next (sloping ground, 1-2 km/h), so no more is read into them.
RAW_CENTRE = 18.0
RAW_HALF_RANGE = RAW_CENTRE - RAW_FULL_LEFT                # 652: the left lock, where the full-lock angle below is reached

TURNING_RADIUS = 5100       # the maker's figure for the Tiago EV: outer front wheel, kerb to kerb, mm
FRONT_TRACK = 1400          # between the front wheels' centres, about (not measured)
TYRE_WIDTH = 175
# the middle of the rear axle then runs on this circle at full lock: about 3.7 m
FULL_LOCK_RADIUS = float(np.sqrt(TURNING_RADIUS ** 2 - car.WHEELBASE ** 2) - FRONT_TRACK / 2 - TYRE_WIDTH / 2)
FULL_LOCK_WHEEL_ANGLE = float(np.degrees(np.arctan(car.WHEELBASE / FULL_LOCK_RADIUS)))   # about 33 degrees


def raw_of(frame):
    """The steering number in one type 0x11 message (bytes), or None for any other message."""
    if len(frame) < 13 or frame[0] != 0x5A or frame[1] != 0xA5 or frame[3] != 0x11:
        return None
    if (sum(frame[2:-1]) - 1) & 0xFF != frame[-1]:
        return None
    return int.from_bytes(frame[10:12], 'big', signed=True)


def flags_of(frame):
    b = frame[4]
    return {'park': bool(b & 8), 'reverse': bool(b & 4), 'lights': bool(b & 2), 'ignition': bool(b & 1)}


# The bend of the path per unit of the steering number, measured (steer_fit.py, 16 Dec 2026: 1,106 stretches of
# 0.4 s from sixteen recordings of that day, forwards and backwards, movement read from the ground). It grows
# evenly with the number, and not alike to the two sides: to the left the car turns tighter than the two-wheel
# model above had it, to the right wider. At the locks the rear axle runs on a 3.35 m circle (left) and a 4.51 m
# one (right); the model gave 3.71 and 4.07, and the guide lines were out by that much (the owner, 16 Dec: "not
# exactly correct while turning", forwards and in reverse). The front camera's ground alone and the rear camera's
# alone show the same lopsidedness, so it is the car and not a side camera's calibration.
# Left as they were: where the car goes straight (+18: forwards and backwards the measurements lie to either side
# of it), and the point it turns about (the measurements of that disagree with one another: 1.24 to 1.72 m
# behind the middle).
BEND_PER_UNIT_LEFT = 4.58e-7        # 1/mm per unit
BEND_PER_UNIT_RIGHT = 3.66e-7


def curve(raw):
    """Bend of the car's path for a steering number: 1/mm, positive = to the right going forwards."""
    d = np.clip(np.asarray(raw, float), RAW_FULL_LEFT, RAW_FULL_RIGHT) - RAW_CENTRE
    return np.where(d < 0, d * BEND_PER_UNIT_LEFT, d * BEND_PER_UNIT_RIGHT)


def curve_model(raw):
    """As it was until 16 Dec 2026: a two-wheel model stretched between straight and the maker's turning circle."""
    part = np.clip((np.asarray(raw, float) - RAW_CENTRE) / RAW_HALF_RANGE, -1, 1)
    return np.tan(np.radians(part * FULL_LOCK_WHEEL_ANGLE)) / car.WHEELBASE


def read_log(path):
    """A capture of the stereo's log ("... HH:MM:SS.mmm ... doProtocol: 5aa5...") -> seconds of the day, numbers."""
    t, raw = [], []
    for line in open(path):
        m = re.search(r'(\d\d):(\d\d):(\d\d\.\d+).*doProtocol: ([0-9a-f]+)', line)
        if not m:
            continue
        v = raw_of(bytes.fromhex(m.group(4)))
        if v is not None:
            t.append(int(m.group(1)) * 3600 + int(m.group(2)) * 60 + float(m.group(3)))
            raw.append(v)
    return np.array(t), np.array(raw)


def read_recording_table(path):
    """The table the app writes beside each of its recordings (BV_*.csv): one row per picture.
    Returns video time in s, clock time in s of the day (local), steering number (nan when unknown), flags (-1)."""
    import csv
    import datetime
    vt, ct, st, fl = [], [], [], []
    with open(path) as fh:
        for row in csv.DictReader(fh):
            vt.append(float(row['video_ms']) / 1000)
            if row['clock_ms']:
                d = datetime.datetime.fromtimestamp(int(row['clock_ms']) / 1000)
                ct.append(d.hour * 3600 + d.minute * 60 + d.second + d.microsecond / 1e6)
            else:
                ct.append(np.nan)
            st.append(float(row['steering']) if row['steering'] else np.nan)
            fl.append(int(row['flags']) if row['flags'] else -1)
    return np.array(vt), np.array(ct), np.array(st), np.array(fl)


def at(times, t, raw):
    """The number at each of `times`: the last message holds until the next one, eased over the gap when the
    messages are coming fast (the wheel is moving)."""
    times = np.asarray(times, float)
    k = np.clip(np.searchsorted(t, times, side='right') - 1, 0, len(t) - 1)
    nxt = np.clip(k + 1, 0, len(t) - 1)
    gap = t[nxt] - t[k]
    moving = (gap > 0) & (gap < 0.6)
    part = np.where(moving, np.clip((times - t[k]) / np.where(gap > 0, gap, 1), 0, 1), 0)
    return raw[k] + (raw[nxt] - raw[k]) * part


if __name__ == '__main__':
    import sys
    print(f'full lock: rear axle on a {FULL_LOCK_RADIUS / 1000:.2f} m circle, wheels at {FULL_LOCK_WHEEL_ANGLE:.1f} degrees (model)')
    if len(sys.argv) > 1:
        t, raw = read_log(sys.argv[1])
        print(f'{len(raw)} steering messages, {raw.min()} to {raw.max()}, last {raw[-1]}')

"""Plays a made-up drive (synth_board.py) through the bird view's `sim` build on a virtual device and records its
screen: the pictures in this repository's README were made this way.

The video stands in for the cameras (the sim build's start option "play"). Beside it this script tells the app the
rear wheels' turns, the steering and the gear, as CAN Link tells them on the car: its MOTION broadcast, several times
a second, each with the moment it is of on the device's own clock. The parking guides take the steering wheel from
the car's own message, which the app's test broadcast stands in for.

Before it: the video copied into the app's own files (the app cannot read adb's folder), for example
    adb push board.mp4 /data/local/tmp/ && adb shell "cat /data/local/tmp/board.mp4 | run-as com.rcc.birdview.sim sh -c 'cat > files/board.mp4'"
and a daytime place for the virtual device (at night the app shows remembered ground without its colour):
    adb emu geo fix 2.35 48.85

usage: synth_play.py board.csv out.mp4 [--view=3d] [--mirrors=1] [--serial=emulator-5554] [--delay=40]
  board.csv   the drive's values, written by synth_board.py beside its video (the video's name is taken from it)
  --mirrors   1: the mirrors are taken as out whatever the picture says; leave out for a video in which they fold
  --delay     ms from the player's start to its first picture on the screen
"""
import csv, os, re, subprocess, sys, time

args = [a for a in sys.argv[1:] if not a.startswith('--')]
opt = dict(a[2:].split('=', 1) for a in sys.argv[1:] if a.startswith('--') and '=' in a)
if len(args) < 2: sys.exit(__doc__)
values, out = args[0], args[1]
base = os.path.splitext(os.path.basename(values))[0]
P = opt.get('package', 'com.rcc.birdview.sim')
ADB = ['adb'] + (['-s', opt['serial']] if 'serial' in opt else [])
LOG = '/sdcard/Android/data/%s/files/log.txt' % P
DELAY = float(opt.get('delay', 40))


def sh(cmd, t=60):
    return subprocess.run(ADB + ['shell', cmd], capture_output=True, text=True, timeout=t).stdout


rows = [(float(r['t_s']), int(r['rpm']), float(r['steering_deg'])) for r in csv.DictReader(open(values))]
length = rows[-1][0]
sh('am force-stop %s; rm -f /sdcard/rec.mp4' % P)
n0 = int(sh('wc -l < %s' % LOG).strip() or 0)
rec = subprocess.Popen(ADB + ['shell', 'screenrecord --bit-rate 10000000 --time-limit %d /sdcard/rec.mp4' % int(length + 9)])
time.sleep(1.5)
sh('am start -n %s/com.rcc.birdview.MainActivity --es play /data/data/%s/files/%s.mp4%s%s' % (
    P, P, base, (' --es view ' + opt['view']) if 'view' in opt else '', (' --ei mirrors ' + opt['mirrors']) if 'mirrors' in opt else ''))
line = None
for _ in range(120):                                  # the app's own log says when the player started
    time.sleep(0.15)
    line = re.search(r'^(\d\d):(\d\d):(\d\d)\.(\d\d\d) playing ' + re.escape(base) + r'\.mp4', sh('tail -n +%d %s' % (n0 + 1, LOG)), re.M)
    if line: break
if not line: sys.exit('the video did not start: see the app\'s log')
played = (int(line[1]) * 3600 + int(line[2]) * 60 + int(line[3])) * 1000 + int(line[4])
h0 = time.time(); o = sh('cat /proc/uptime; date +%H:%M:%S.%N').split(); h1 = time.time()
up = float(o[0]) * 1000; hh, mm, ss = o[2].split(':'); wall = (int(hh) * 3600 + int(mm) * 60 + float(ss)) * 1000
to_device = up - (h0 + h1) / 2 * 1000                 # the device's running clock = this computer's clock + that
began = up - (wall - played) + DELAY                  # the device's clock at the video's first picture
sh('am broadcast -a com.rcc.birdview.PRETEND -p %s --ei camtime 0 >/dev/null' % P)        # a picture's moment: when it is worked on
gear_at = 0; was_reverse = None; told = 0; guide = 0.0
while True:
    e = time.time() * 1000 + to_device; t = (e - began) / 1000
    if t > length - 0.3: break
    _, rpm, st = rows[max(0, min(len(rows) - 1, int(round(t * 25)) - 1))] if t > 0 else (0, 0, 0.0)
    reverse = rpm < 0
    if reverse != was_reverse:
        gear_at = int(e); was_reverse = reverse
        sh('am broadcast -a com.rcc.birdview.PRETEND -p %s --ei reverse %d --ei flags %d >/dev/null' % (P, 1 if reverse else 0, 5 if reverse else 1), 20)
    a = int(e); r = abs(rpm)
    # the steering as the car's message gives it: tenths of a degree, left positive, -1.3 degrees when straight (WheelOdo)
    sh('am broadcast -a com.rcc.canlink.MOTION -p %s --el at %d --eia wheels %d,%d,%d,%d --el wheelsAt %d --ei steering %d --el steeringAt %d '
       '--ez reverse %s --el gearAt %d --ei lagMs 0 >/dev/null' % (P, a, r, r, r, r, a, int(round((-st - 1.3) * 10)), a, 'true' if reverse else 'false', gear_at), 20)
    if abs(st - guide) >= 20 or (st != guide and abs(st) < 1):          # for the guides: when the wheel has moved 20 degrees
        guide = st; sh('am broadcast -a com.rcc.birdview.PRETEND -p %s --ei steering %d >/dev/null' % (P, int(round(-st * 10))), 20)
    told += 1; time.sleep(0.02)
print('%d sets of values told, %.1f a second' % (told, told / length))
time.sleep(2.0); sh('pkill -2 screenrecord')
try: rec.wait(timeout=30)
except Exception: pass
time.sleep(1.5)
subprocess.run(ADB + ['pull', '/sdcard/rec.mp4', out], capture_output=True)
print('recorded into', out)

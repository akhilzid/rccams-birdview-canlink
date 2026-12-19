#!/usr/bin/env python3
"""
Places a data set for the bird view on the stereo: into the staging folder, from where the app takes it in at its
next start (app: PackStore.kt; docs/data-set.md).

    pack_push.py <data set folder> <device> [package]
    pack_push.py app/app/src/main/assets/pack STEREO:5555        (the address adb reaches the stereo at)

The folder's list (set.txt) is written anew first (sim/pack_seal.py). Only files that differ from the set in use on
the stereo are sent (the app leaves that set's list in pack_current.txt for this); the app takes the others from the
set in use. READY is written last, so a transfer that breaks off is never taken in.
Nothing is restarted here: the set is taken in when the bird view next starts.
"""
import os, subprocess, sys, time

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "sim"))
import pack_seal

ADB = os.environ.get("ADB", os.path.expanduser("~/Android/Sdk/platform-tools/adb"))


def adb(dev, *a, timeout=900):
    return subprocess.run([ADB, "-s", dev, *a], capture_output=True, timeout=timeout)


def listed(text):
    out = {}
    for line in text.splitlines():
        p = line.split(" ", 4)
        if len(p) == 5 and p[0] == "file": out[p[4]] = (p[1], int(p[2]))
    return out


def main():
    if len(sys.argv) < 3: sys.exit(__doc__)
    folder, dev = sys.argv[1], sys.argv[2]
    package = sys.argv[3] if len(sys.argv) > 3 else "com.rcc.birdview"
    home = f"/sdcard/Android/data/{package}/files"
    staging = f"{home}/pack_in"
    text = pack_seal.seal(folder)
    new = listed(text)
    r = adb(dev, "shell", f"cat {home}/pack_current.txt", timeout=40)
    there = listed(r.stdout.decode(errors="replace")) if r.returncode == 0 else {}
    send = [n for n, (sha, _) in new.items() if there.get(n, ("", 0))[0] != sha]
    total = sum(new[n][1] for n in send)
    print(f"{len(new)} files in the set; {len(send)} to send ({total / 1e6:.1f} MB), {len(new) - len(send)} are in the set in use on the stereo already")
    # (the app makes the staging folder at its start, as its own; a folder made from here it could not read on newer Android)
    if adb(dev, "shell", f"[ -d {staging} ] && rm -f {staging}/READY {staging}/REFUSED.txt", timeout=40).returncode != 0:
        sys.exit(f"no staging folder on the stereo ({staging}): start the bird view once (0.44.0 or later), it makes the folder")
    t0 = time.time(); sent = 0
    for n in sorted(send, key=lambda n: new[n][1]):
        r = adb(dev, "push", os.path.join(folder, n), f"{staging}/{n}")
        if r.returncode != 0: sys.exit(f"sending {n} failed: " + r.stderr.decode(errors="replace")[-200:])
        sent += new[n][1]
        if new[n][1] > 500_000: print(f"  {n}: {sent / 1e6:.1f} of {total / 1e6:.1f} MB after {time.time() - t0:.0f} s", flush=True)
    r = adb(dev, "push", os.path.join(folder, "set.txt"), f"{staging}/set.txt")
    if r.returncode != 0: sys.exit("sending the list failed")
    ready = os.path.join(folder, ".ready"); open(ready, "w").write("ready\n")        # (sent as a file: readable by the app like the others)
    try:
        if adb(dev, "push", ready, f"{staging}/READY", timeout=60).returncode != 0: sys.exit("READY could not be written")
    finally: os.remove(ready)
    print(f"staged in {time.time() - t0:.0f} s; the bird view takes it in at its next start (its log then says \"data: data set ... taken in\")")


if __name__ == "__main__":
    main()

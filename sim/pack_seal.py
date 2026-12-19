#!/usr/bin/env python3
"""
Writes a data set's list, set.txt, into its folder: what the bird view checks a set against before it uses it
(app: PackStore.kt; the format is described in docs/data-set.md).

    pack_seal.py <folder> [car model]
    pack_seal.py app/app/src/main/assets/pack tata-tiago-ev-2024

Every file in the folder is listed with its SHA-256, its length and its part: "model" for the car's 3D model (the
same for every car of that model), "calibration" for everything made from one car's cameras and its mask.
"""
import hashlib, json, os, sys

FORMAT = 1
GENERATOR = "export_app.py"
SKIP = {"set.txt", "READY", "REFUSED.txt"}


def part(name):
    return "model" if name.startswith("car_tex_") or name in ("car_v.f32", "car_i.u32") else "calibration"


def seal(folder, car_model=None):
    names = sorted(n for n in os.listdir(folder) if n not in SKIP and not n.startswith(".") and os.path.isfile(os.path.join(folder, n)))
    if "pack.json" not in names: sys.exit(f"{folder}: no pack.json, not a data set")
    info = json.load(open(os.path.join(folder, "pack.json")))
    old = {}
    try:
        for line in open(os.path.join(folder, "set.txt")):
            k, _, v = line.strip().partition(" ")
            if k and k != "file": old[k] = v
    except OSError:
        pass
    lines = [f"format {FORMAT}", f"generator {GENERATOR}", f"car_model {car_model or old.get('car_model') or 'unnamed'}",
             f"calibration {info.get('calibration') or 'unnamed'}"]
    for n in names:
        data = open(os.path.join(folder, n), "rb").read()
        lines.append(f"file {hashlib.sha256(data).hexdigest()} {len(data)} {part(n)} {n}")
    text = "\n".join(lines) + "\n"
    with open(os.path.join(folder, "set.txt"), "w") as fh: fh.write(text)
    return text


if __name__ == "__main__":
    if len(sys.argv) < 2: sys.exit(__doc__)
    t = seal(sys.argv[1], sys.argv[2] if len(sys.argv) > 2 else None)
    files = [l for l in t.splitlines() if l.startswith("file ")]
    print(f"{sys.argv[1]}/set.txt: {len(files)} files, {sum(int(l.split()[2]) for l in files) / 1e6:.1f} MB, set {hashlib.sha256(t.encode()).hexdigest()[:16]}")

"""Writes everything the Android app needs to draw its screen, from a calibration: the app itself has no camera
model, it only looks pictures up through these tables. So what the simulator shows is what the app shows.

usage: export_app.py calibration.json out_dir

Files (all little-endian, rows from the top):
  pack.json        sizes, the views' directions for placing guide lines, the car's size, the steering numbers
  bird_map.f32     H x LEFT x 4 floats: where in the four-camera picture (0..1 across, 0..1 down) the two cameras
                   that share a ground point see it
  bird_w.rgba      H x LEFT x 4 bytes: share of the first camera, first camera's number * 85, second's * 85, 255 if seen
  bird_car.rgba    H x LEFT x 4 bytes: the car's picture, with cover
  sheet_map.f32, sheet_w.rgba, sheet_usable.u8   the small ground picture for measuring the car's movement
                   (240 x 240 at 30 mm): tables like the bird view's, and which points are used
  gain_samples.f32 4 overlaps x 256 points x 4 floats: the same ground point in two neighbouring cameras' pictures,
                   read by the app to even out the cameras' brightness; -1 where an overlap has fewer points
  rear_map.f32, front_map.f32, left_map.f32, right_map.f32   H x (W - LEFT) x 2 floats: where each point of the view is in the four-camera
                   picture; -1 where the camera does not see
  bowl_v.f32       the 3D view's surface: per point x, y, z (mm), across and down for each of the four cameras, then
                   the four cameras' shares
  bowl_i.u32       its triangles, one list per camera (lengths in pack.json)
  car_v.f32, car_i.u32, car_tex_*.png   the car's model: per point x, y, z, normal, texture position; triangles;
                   the parts with their colours are listed in pack.json
"""
import json
import os
import sys
import numpy as np
import car
import carpicture
import doors
import steering
from owncam import OwnRig
from topview import ground_grid
from blend import Blender
from views import View, MARGIN, side_view, side_lines, side_view_back, side_lines_back
from calibrate import REAR_AXLE_X
from screen import W, H, LEFT, MM, EXT


def two_cameras(b, half):
    """A Blender's maps and shares as the app's table: per point the two cameras that share it (positions in the
    four-camera picture), the first one's share, their numbers, and whether the point is seen at all."""
    uv = np.stack([np.stack([mx, my], -1) + half for mx, my in b.maps], 2)
    order = np.argsort(-b.w, -1)
    first, second = order[..., 0], order[..., 1]
    rows, cols = np.indices(first.shape)
    w1, w2 = b.w[rows, cols, first], b.w[rows, cols, second]
    seen = (w1 + w2) > 0
    share = np.where(seen, w1 / np.maximum(w1 + w2, 1e-6), 1.0)
    m = np.concatenate([uv[rows, cols, first], uv[rows, cols, second]], -1).astype('<f4')
    m[~seen] = -1
    wq = np.stack([np.round(share * 255), first * 85, second * 85, seen * 255], -1).astype(np.uint8)
    return m, wq, seen


def sheet_tables(rig, out):
    """The small ground picture the app measures the car's movement on (egomotion.py), as tables like the bird view's."""
    import egomotion
    sh = egomotion.Sheet(rig, 1.0, 1.0)
    half = np.array([0.5 / rig.tile[0], 0.5 / rig.tile[1]], np.float32)
    m, wq, _ = two_cameras(sh.b, half)
    m.tofile(os.path.join(out, 'sheet_map.f32')); wq.tofile(os.path.join(out, 'sheet_w.rgba'))
    sh.usable.astype(np.uint8).tofile(os.path.join(out, 'sheet_usable.u8'))
    return dict(n=int(sh.grid.shape[0]), grid_mm=egomotion.GRID_MM, reach=egomotion.REACH, usable=int(sh.usable.sum()))


def car_outline(mm=2.0):
    """The car's outline on the ground plan (x forward, z right, mm), for drawing it see-through."""
    import cv2
    pic, cover, cxp, topp = carpicture.draw(mm)
    edges, _ = cv2.findContours((cover > 0.5).astype(np.uint8), cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_NONE)
    e = max(edges, key=cv2.contourArea)
    e = cv2.approxPolyDP(e, 2.0, True)[:, 0, :].astype(np.float64)
    x = car.LENGTH / 2 - (e[:, 1] - topp) * mm
    z = (e[:, 0] - cxp) * mm
    return [float(v) for v in np.stack([x, z], 1).reshape(-1)]


def car_layer(grid, shape, mm_per_px, folded=False):
    """The car's picture for the bird view (red, green, blue, cover), laid on the bird view's own grid. Ground no
    camera sees is the app's to fill: plain grey, or what was seen there a moment ago (memory.py (not included))."""
    pic, cover, cxp, topp = carpicture.draw(mm_per_px, folded)
    layer = np.zeros(tuple(shape) + (4,), np.float32)
    c0 = int(round((0 - grid[0, 0, 2]) / mm_per_px - cxp))
    r0 = int(round((grid[0, 0, 0] - car.LENGTH / 2) / mm_per_px - topp))
    h, w = pic.shape[:2]
    r1, c1, r2, c2 = max(r0, 0), max(c0, 0), min(r0 + h, layer.shape[0]), min(c0 + w, layer.shape[1])
    a = cover[r1 - r0:r2 - r0, c1 - c0:c2 - c0, None]
    p = pic[r1 - r0:r2 - r0, c1 - c0:c2 - c0].astype(np.float32)
    layer[r1:r2, c1:c2, :3] = p
    layer[r1:r2, c1:c2, 3:] = a * 255
    layer[..., :3] = layer[..., 2::-1]                                         # -> red, green, blue
    return np.round(layer).astype(np.uint8)


def car_only(out):
    """Only the car: its model's tables and the bird view's picture of it with the mirrors folded, written into a
    pack that is already there (export_app.py --car out_dir). The calibration's tables are not touched."""
    info = json.load(open(os.path.join(out, 'pack.json')))
    info['view3d']['car'] = car_tables(out)
    info['doors'] = doors.table()                 # their names' places belong to how the car is drawn
    grid = ground_grid(EXT, MM)
    if os.path.exists(carpicture.RENDERED_FOLDED):
        car_layer(grid, grid.shape[:2], MM, folded=True).tofile(os.path.join(out, 'fold_bird_car.rgba'))
        info['fold_car'] = True
    with open(os.path.join(out, 'pack.json'), 'w') as fh:
        json.dump(info, fh, indent=1)
    c = info['view3d']['car']
    print('car: %d points, %d triangles in %d pieces, %d moving parts, %d halos; folded picture: %s'
          % (c['points'], c['indices'] // 3, len(c['draws']), len(c['parts']) - 1, len(c['glows']), info.get('fold_car', False)))


def bird(rig, out):
    grid = ground_grid(EXT, MM)
    # the live cameras show what they see right up to the car's own outline, not only outside its rectangle
    b = Blender(rig, grid, (car.LENGTH / 2 + 40, -car.LENGTH / 2 - 40, car.WIDTH / 2 + 40), 1.0, 1.0, outline=car_outline())
    print('bird view: %d ground points inside the car\'s rectangle but outside its outline shown live' % int(getattr(b, 'gained', np.zeros(1)).sum()))
    half = np.array([0.5 / rig.tile[0], 0.5 / rig.tile[1]], np.float32)       # picture points -> texture positions
    uv = np.stack([np.stack([mx, my], -1) + half for mx, my in b.maps], 2)    # h, w, camera, 2
    order = np.argsort(-b.w, -1)
    first, second = order[..., 0], order[..., 1]
    rows, cols = np.indices(first.shape)
    w1, w2 = b.w[rows, cols, first], b.w[rows, cols, second]
    seen = (w1 + w2) > 0
    share = np.where(seen, w1 / np.maximum(w1 + w2, 1e-6), 1.0)
    m = np.concatenate([uv[rows, cols, first], uv[rows, cols, second]], -1).astype('<f4')
    m[~seen] = -1
    m.tofile(os.path.join(out, 'bird_map.f32'))
    # the points the app reads to even out the cameras' brightness (see gains.py)
    import gains
    smp = gains.pick(b)
    smp[smp[..., 0] >= 0] += np.array([half[0], half[1], half[0], half[1]], np.float32)
    smp.astype('<f4').tofile(os.path.join(out, 'gain_samples.f32'))
    wq = np.stack([np.round(share * 255), first * 85, second * 85, seen * 255], -1).astype(np.uint8)
    wq.tofile(os.path.join(out, 'bird_w.rgba'))
    # where a turned front tyre shows in a mirror camera (tyre.py): red = steering left, green = steering right;
    # the app leaves those points out (bird view and ground memory) while the steering is turned that way
    import tyre
    tz = np.zeros(first.shape + (4,), np.uint8)
    tz[..., 0] = tyre.ground_mask(b, 'left') * 255
    tz[..., 1] = tyre.ground_mask(b, 'right') * 255
    tz[..., 3] = 255
    tz.tofile(os.path.join(out, 'bird_tyre.rgba'))

    car_layer(grid, first.shape, b.mm_per_px).tofile(os.path.join(out, 'bird_car.rgba'))
    return dict(width=int(first.shape[1]), height=int(first.shape[0]), mm_per_px=MM, ext=list(EXT), tyre_on=tyre.STEER_ON,
                gain=dict(pairs=[list(q) for q in gains.PAIRS], per=gains.PER, found=[int((smp[n, :, 0] >= 0).sum()) for n in range(4)]))


def view(rig, name, out):
    # rear and front look along the car; left and right are the side views shown while indicating (views.side_view)
    v = side_view(rig, name, size=(W - LEFT, H)) if name in ('left', 'right') else View(rig, name, size=(W - LEFT, H))
    tx, ty = rig.tile_pixel(v.cam, v.px, 1.0, 1.0)
    m = np.stack([tx + 0.5 / rig.tile[0], ty + 0.5 / rig.tile[1]], -1).astype('<f4')
    m[~v.seen] = -1
    m.tofile(os.path.join(out, f'{name}_map.f32'))
    return dict(width=W - LEFT, height=H, pos=v.cam.pos.tolist(), r=v.r.tolist(), f=v.f.tolist(), u=v.u.tolist(),
                half_across=float(v.half_across), tan_updown=float(v.tan_updown), toward=int(v.toward))


def view3d_tables(rig, out):
    """The bowl the pictures are laid on, and the car's model thinned for the stereo (see bowl.py, car3d.py, view3d.py)."""
    import bowl
    import view3d
    pts, uv, w, lists = bowl.build(rig)
    # per point: x, y, z, then across/down in each of the four cameras' pictures, then the four cameras' shares
    # (all four shares together, so the app can drop a camera whose door is open and make the rest whole again)
    np.hstack([pts] + [uv[:, k] for k in range(4)] + [w]).astype('<f4').tofile(os.path.join(out, 'bowl_v.f32'))
    np.concatenate([t.reshape(-1) for t in lists]).astype('<u4').tofile(os.path.join(out, 'bowl_i.u32'))
    return dict(bowl=dict(points=int(len(pts)), counts=[int(t.size) for t in lists]),
                car=car_tables(out),
                fov=view3d.FOV, target=view3d.TARGET.tolist(), shadow_half=[car.LENGTH / 2 - 60, car.WIDTH / 2 - 40],
                shadow_reach=[car.LENGTH / 2 + 400, car.MIRROR_TIP_TO_TIP / 2 + 400])


def car_tables(out):
    """The car's model thinned for the stereo, in pieces: one per material, moving part and lamp (car3d.py,
    carparts.py). Each piece names its part (a number into `parts`; 0 is the body, which stands still) and its
    lamp (0 none; the numbers are named in `lamps`)."""
    import cv2
    import car3d
    import carparts
    import view3d
    m = car3d.Model(view3d.MODEL)
    # Two of the model's pictures are photos from a car-review site, its mark on them: the infotainment screen (showing
    # somebody's paired phone by name) and the instrument cluster. They are on the dashboard, hardly seen from outside,
    # and not the modeller's to pass on: each is written as its own average colour (19 Dec 2026).
    PHOTOS = (13, 14)
    # the paint and glass thinned finely, the lights whole, everything else (chassis, cabin) coarsely: 113,000
    # triangles in place of 228,000 (16 Dec 2026: the 3D view ran at 19 pictures a second on the stereo with
    # recording and ground memory on; sim/view3d.py shows the two side by side with no difference to see)
    parts = m.thinned(30.0, keep=('light',), fine=('primary', 'glass'), fine_cell=12.0)
    parts.sort(key=lambda q: m.materials[q[0]].get('alphaMode') == 'BLEND')          # see-through parts last
    vs, idx, draws, first, base, done = [], [], [], 0, 0, {}
    for mi, p, nr, tuv, ix, part, lamp in parts:
        mat = m.materials[mi]
        pbr = mat.get('pbrMetallicRoughness', {})
        tex = ''
        if 'baseColorTexture' in pbr:
            ti = pbr['baseColorTexture']['index']
            if ti not in done:
                im = m.image(ti)
                if ti in PHOTOS:                      # one flat colour in the photo's place
                    im = np.broadcast_to(np.append(im[..., :3].reshape(-1, 3).mean(0), 255).astype(np.uint8), (8, 8, 4)).copy()
                k = 512 / max(im.shape[:2])
                if k < 1:
                    im = cv2.resize(im, (int(im.shape[1] * k), int(im.shape[0] * k)), interpolation=cv2.INTER_AREA)
                done[ti] = f'car_tex_{ti}.png'
                cv2.imwrite(os.path.join(out, done[ti]), cv2.cvtColor(im, cv2.COLOR_RGBA2BGRA))
            tex = done[ti]
        name = mat.get('name', '')
        draws.append(dict(name=name, first=first, count=int(len(ix)), base=[float(x) for x in pbr.get('baseColorFactor', [1, 1, 1, 1])],
                          rough=float(pbr.get('roughnessFactor', 1.0)), kind=1 if name == 'primary' else 2 if mat.get('alphaMode') == 'BLEND' else 0, tex=tex,
                          part=carparts.ORDER.index(part), lamp=carparts.LAMPS.index(lamp)))
        vs.append(np.hstack([p, nr, tuv])); idx.append(ix + base)
        first += len(ix); base += len(p)
    np.concatenate(vs).astype('<f4').tofile(os.path.join(out, 'car_v.f32'))
    np.concatenate(idx).astype('<u4').tofile(os.path.join(out, 'car_i.u32'))
    lim = car3d.limits_of()
    moving = [dict(name='body', pivot=[0.0, 0.0, 0.0], axis=[0.0, 1.0, 0.0], angle=0.0, parent=-1)]
    moving += [dict(name=n, pivot=list(d['pivot']), axis=list(d['axis']), angle=d['angle'], parent=carparts.ORDER.index(d['parent']) if d['parent'] else -1)
               for n, d in carparts.PARTS.items()]
    return dict(points=int(base), indices=int(first), draws=draws, paint=list(car3d.PAINT), paint_sky=car3d.PAINT_SKY, trim=list(car3d.TRIM),
                body_half=lim[0], mirror_y=lim[1], mirror_x=list(lim[2]), parts=moving,
                glows=[[carparts.LAMPS.index(lamp), x, y, z, carparts.ORDER.index(part), half] for lamp, x, y, z, part, half in carparts.glows()], blink_s=carparts.BLINK_S, wheel_radius=carparts.WHEEL_RADIUS,
                # the lamps by number: 1 left and 2 right indicator, 3 headlamps, 4 tail lamps, 5 reversing lamps
                lamps=[dict(name=n, colour=list(carparts.COLOUR[n]), level=carparts.STEADY[n]['level'] if n in carparts.STEADY else 1.0) for n in carparts.LAMPS])



def fold_tables(calib, out, probes_json):
    """The tables that are different with the mirrors folded (calibration from fit_fold.py (not included)), written beside the
    others with "fold_" before their names, and the pairs of points the app tells the fold by (fold_detect.py (not included))."""
    import bowl
    import gains
    rig = OwnRig.load(calib)
    half = np.array([0.5 / rig.tile[0], 0.5 / rig.tile[1]], np.float32)
    b = Blender(rig, ground_grid(EXT, MM), (car.LENGTH / 2 + 40, -car.LENGTH / 2 - 40, car.WIDTH / 2 + 40), 1.0, 1.0, outline=car_outline())
    m, wq, seen = two_cameras(b, half)
    m.tofile(os.path.join(out, 'fold_bird_map.f32')); wq.tofile(os.path.join(out, 'fold_bird_w.rgba'))
    smp = gains.pick(b)
    smp[smp[..., 0] >= 0] += np.array([half[0], half[1], half[0], half[1]], np.float32)
    smp.astype('<f4').tofile(os.path.join(out, 'fold_gain_samples.f32'))
    import egomotion
    sh = egomotion.Sheet(rig, 1.0, 1.0)
    sm, sw, _ = two_cameras(sh.b, half)
    sm.tofile(os.path.join(out, 'fold_sheet_map.f32')); sw.tofile(os.path.join(out, 'fold_sheet_w.rgba'))
    sh.usable.astype(np.uint8).tofile(os.path.join(out, 'fold_sheet_usable.u8'))
    pts, uv, w, lists = bowl.build(rig)
    np.hstack([pts] + [uv[:, k] for k in range(4)] + [w]).astype('<f4').tofile(os.path.join(out, 'fold_bowl_v.f32'))
    np.concatenate([t.reshape(-1) for t in lists]).astype('<u4').tofile(os.path.join(out, 'fold_bowl_i.u32'))
    # the pairs: from points of one mirror camera's recorded picture (960 x 540, left camera first) to places in
    # the whole four-camera picture (0..1 across, 0..1 down): the mirror cameras are its lower half
    pr = json.load(open(probes_json))
    pairs = []
    for side in ('left', 'right'):
        for x1, y1, x2, y2 in pr['probes'][side]['folded']:
            pairs += [(x1 + 0.5) / 1920, (540 + y1 + 0.5) / 1080, (x2 + 0.5) / 1920, (540 + y2 + 0.5) / 1080]
    # the side views with the mirrors folded: looking back along the car's side (views.side_view_back)
    fviews, flines = {}, {}
    for name in ('left', 'right'):
        v = side_view_back(rig, name, size=(W - LEFT, H))
        tx, ty = rig.tile_pixel(v.cam, v.px, 1.0, 1.0)
        vm = np.stack([tx + 0.5 / rig.tile[0], ty + 0.5 / rig.tile[1]], -1).astype('<f4')
        vm[~v.seen] = -1
        vm.tofile(os.path.join(out, f'fold_{name}_map.f32'))
        fviews[name] = dict(width=W - LEFT, height=H, pos=v.cam.pos.tolist(), r=v.r.tolist(), f=v.f.tolist(), u=v.u.tolist(),
                            half_across=float(v.half_across), tan_updown=float(v.tan_updown), toward=int(v.toward), seen=float(v.seen.mean()))
        flines[name] = [dict(pts=[float(q) for q in pts.reshape(-1)], colour=[int(c) for c in col[::-1]], thick=float(th)) for pts, col, th in side_lines_back(name)]
    info = json.load(open(os.path.join(out, 'pack.json')))
    info['fold'] = dict(views=fviews, side_lines=flines, calibration=os.path.basename(calib), seen=float(seen.mean()), gain_found=[int((smp[n, :, 0] >= 0).sum()) for n in range(4)],
                        sheet_usable=int(sh.usable.sum()), bowl=dict(points=int(len(pts)), counts=[int(t.size) for t in lists]),
                        pairs=[round(float(v), 5) for v in pairs], pairs_per_side=len(pr['probes']['left']['folded']))
    with open(os.path.join(out, 'pack.json'), 'w') as fh:
        json.dump(info, fh, indent=1)
    print('folded: %.0f%% of the bird view seen; overlaps for the brightness %s; sheet points %d; bowl triangles per camera %s; %d pairs'
          % (100 * seen.mean(), info['fold']['gain_found'], info['fold']['sheet_usable'], [c // 3 for c in info['fold']['bowl']['counts']], len(pairs) // 4))


if __name__ == '__main__':
    if sys.argv[1] == '--car':              # export_app.py --car out_dir
        car_only(sys.argv[2])
        sys.exit(0)
    if sys.argv[1] == '--bird':             # export_app.py --bird calibration out_dir: only the bird view's own tables
        rig = OwnRig.load(sys.argv[2]); out = sys.argv[3]
        info = json.load(open(os.path.join(out, 'pack.json')))
        info['bird'] = bird(rig, out)
        with open(os.path.join(out, 'pack.json'), 'w') as fh:
            json.dump(info, fh, indent=1)
        sys.exit(0)
    if sys.argv[1] == '--bowl':             # export_app.py --bowl calibration out_dir: only the 3D view's bowl (mirrors out)
        import bowl
        rig = OwnRig.load(sys.argv[2]); out = sys.argv[3]
        pts, uv, w, lists = bowl.build(rig)
        np.hstack([pts] + [uv[:, k] for k in range(4)] + [w]).astype('<f4').tofile(os.path.join(out, 'bowl_v.f32'))
        np.concatenate([t.reshape(-1) for t in lists]).astype('<u4').tofile(os.path.join(out, 'bowl_i.u32'))
        info = json.load(open(os.path.join(out, 'pack.json')))
        info['view3d']['bowl'] = dict(points=int(len(pts)), counts=[int(t.size) for t in lists])
        with open(os.path.join(out, 'pack.json'), 'w') as fh:
            json.dump(info, fh, indent=1)
        print('bowl: %d points, triangles per camera %s' % (len(pts), [int(t.size) // 3 for t in lists]))
        sys.exit(0)
    if sys.argv[1] == '--fold':             # export_app.py --fold calibration_folded.json out_dir pairs.json
        fold_tables(sys.argv[2], sys.argv[3], sys.argv[4])
        sys.exit(0)
    calib, out = sys.argv[1:3]
    os.makedirs(out, exist_ok=True)
    rig = OwnRig.load(calib)
    credit = ''
    if os.path.exists(carpicture.RENDERED):
        credit = json.load(open(carpicture.RENDERED[:-4] + '.json')).get('source', '')
    info = dict(calibration=os.path.basename(calib), screen=[W, H], left=LEFT, car_picture=credit,
                tile=[int(rig.tile[0]), int(rig.tile[1])],
                bird=bird(rig, out), views={n: view(rig, n, out) for n in ('rear', 'front', 'left', 'right')}, view3d=view3d_tables(rig, out),
                doors=doors.table(), sheet=sheet_tables(rig, out), car_outline=car_outline(),
                # the side views' own lines: fixed on the ground, so they are written out whole (x, z pairs in mm; colour as red, green, blue)
                side_lines={n: [dict(pts=[float(q) for q in pts.reshape(-1)], colour=[int(c) for c in col[::-1]], thick=float(th)) for pts, col, th in side_lines(n)]
                            for n in ('left', 'right')},
                car=dict(length=car.LENGTH, width=car.WIDTH, wheelbase=car.WHEELBASE, margin=MARGIN,
                         rear_axle_x=REAR_AXLE_X, hidden_rear=260, hidden_front=120),
                steering=dict(centre=steering.RAW_CENTRE, half_range=steering.RAW_HALF_RANGE,
                              full_lock_wheel_angle=steering.FULL_LOCK_WHEEL_ANGLE,
                              bend_left=steering.BEND_PER_UNIT_LEFT, bend_right=steering.BEND_PER_UNIT_RIGHT,
                              end_left=steering.RAW_FULL_LEFT, end_right=steering.RAW_FULL_RIGHT))
    with open(os.path.join(out, 'pack.json'), 'w') as fh:
        json.dump(info, fh, indent=1)
    for f in sorted(os.listdir(out)):
        print(f'{f}: {os.path.getsize(os.path.join(out, f)):,} bytes')

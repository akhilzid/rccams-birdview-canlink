"""Bird view with soft joins: near each corner of the car the two cameras fade into one another,
and their brightness and colour are evened out from what both see there.
"""
import numpy as np
import cv2
import carpicture

FADE = (28.0, 62.0)          # degrees around the corner over which one camera hands over to the next
MAX_VIEW = 88.0              # a camera is not used beyond this angle from its own axis


def _smooth(t):
    t = np.clip(t, 0, 1)
    return t * t * (3 - 2 * t)


def weights(grid, body):
    """Share of each camera (front, right, rear, left) for every ground point, before knowing what is seen."""
    x, z = grid[..., 0], grid[..., 2]
    front, rear, half = body
    ahead, behind = x - front, rear - x
    right, left = z - half, -z - half
    w = np.zeros(x.shape + (4,), np.float32)
    w[..., 0] = (ahead > 0) & (np.abs(z) <= half)
    w[..., 2] = (behind > 0) & (np.abs(z) <= half)
    w[..., 1] = (right > 0) & (ahead <= 0) & (behind <= 0)
    w[..., 3] = (left > 0) & (ahead <= 0) & (behind <= 0)
    for along, across, end_cam, side_cam in ((ahead, right, 0, 1), (ahead, left, 0, 3), (behind, right, 2, 1), (behind, left, 2, 3)):
        m = (along > 0) & (across > 0)
        ang = np.degrees(np.arctan2(across[m], along[m]))          # 0 = straight out from the end, 90 = straight out sideways
        s = _smooth((ang - FADE[0]) / (FADE[1] - FADE[0]))
        w[..., side_cam][m] = s
        w[..., end_cam][m] = 1 - s
    return w


ROOT = __import__('os').path.join(__import__('os').path.dirname(__import__('os').path.abspath(__file__)), '..', '')   # the repository's top folder
BODY_MASK = ROOT + 'calib/body_mask.png'     # from bodymask.py (not included): 0 where a camera sees the car itself
OUTLINE_MARGIN = 30.0                                          # mm kept clear round the car's outline (see Blender's outline)


class Blender:
    def __init__(self, rig, grid, body, frame_w, frame_h, body_mask=BODY_MASK, outline=None):
        """outline: the car's own outline on the ground (x, z pairs in mm, export_app.car_outline). Given, the ground
        inside the `body` rectangle but outside the outline (grown by OUTLINE_MARGIN) is shown by whichever camera
        sees it, the side cameras first: the corners beside the rounded bumper and along the doors (18 Dec 2026, the
        user: "use the max out of the live camera itself"; 44 % of the front corners' patches are seen)."""
        mask = cv2.imread(body_mask, cv2.IMREAD_GRAYSCALE) if body_mask else None
        # A rig with the mirrors folded (fit_fold.py (not included)) says for its side cameras how near the car's side they see
        # the ground at each place along the car (`blocked`: x, mm from the side); the picture mask of the car's
        # body is for the unfolded mirrors and is not used for them.
        blocked = getattr(rig, 'blocked', None) or {}
        self.names = list(rig.cams)
        self.frame_w, self.frame_h = float(frame_w), float(frame_h)
        self.grid = grid
        self.mm_per_px = float(abs(grid[1, 0, 0] - grid[0, 0, 0]))
        self.maps, seen = [], []
        for n in self.names:
            cam = rig.cams[n]
            px, ok = cam.project(grid)
            v = grid - cam.pos
            fwd = cam.basis[:, 2] if hasattr(cam, 'basis') else cam.fwd
            ang = np.degrees(np.arccos(np.clip((v @ fwd) / np.maximum(np.linalg.norm(v, axis=-1), 1e-9), -1, 1)))
            ok &= ang < MAX_VIEW
            tx, ty = rig.tile_pixel(cam, px, frame_w, frame_h)
            self.maps.append((tx.astype(np.float32), ty.astype(np.float32)))
            if n in blocked:
                prof = np.array(blocked[n], float)
                side = np.abs(grid[..., 2]) - body[2]
                ok &= side > np.interp(grid[..., 0], prof[:, 0], prof[:, 1], left=1e9, right=1e9)
            elif mask is not None:                             # never draw the car's own bumper or doors
                mx = np.clip(np.round(tx * mask.shape[1] / frame_w), 0, mask.shape[1] - 1).astype(int)
                my = np.clip(np.round(ty * mask.shape[0] / frame_h), 0, mask.shape[0] - 1).astype(int)
                ok &= mask[my, mx] > 0
            seen.append(ok)
        seen = np.stack(seen, -1)
        self.seen = seen                                       # which camera sees which ground point at all
        w = weights(grid, body) * seen
        # where the camera meant for a spot cannot see it, any camera that can takes over
        none = w.sum(-1) == 0
        x, z = grid[..., 0], grid[..., 2]
        outside = (x > body[0]) | (x < body[1]) | (np.abs(z) > body[2])
        w[none & outside] = seen[none & outside]
        if blocked and grid.ndim == 3:
            # Mirrors folded: a side camera's sight ends in the middle of "its" ground (it looks rearward now), and
            # the hand-over there would be a hard edge. Each camera's share is faded out towards the edge of what
            # it sees (over FEATHER points of the grid), and what it gives up goes to the others that see the spot.
            FEATHER = 14.0
            fade = np.stack([np.clip(cv2.distanceTransform(seen[..., k].astype(np.uint8), cv2.DIST_L2, 3) / FEATHER, 0, 1) for k in range(4)], -1)
            had = w.sum(-1, keepdims=True)
            had_n = np.where(had > 0, w / np.maximum(had, 1e-6), 0)
            kept = had_n * fade
            lack = np.clip(1.0 - kept.sum(-1, keepdims=True), 0, 1) * (had > 0)
            others = fade * seen
            share = others / np.maximum(others.sum(-1, keepdims=True), 1e-6)
            w = kept + lack * share
        if outline is not None and grid.ndim == 3:
            o = np.asarray(outline, float).reshape(-1, 2)
            dz = grid[0, 1, 2] - grid[0, 0, 2]; dx = grid[1, 0, 0] - grid[0, 0, 0]
            pts = np.stack([(o[:, 1] - grid[0, 0, 2]) / dz, (o[:, 0] - grid[0, 0, 0]) / dx], 1)
            inside = np.zeros(grid.shape[:2], np.uint8)
            cv2.fillPoly(inside, [np.round(pts).astype(np.int32)], 1)
            r = int(np.ceil(OUTLINE_MARGIN / abs(dz)))
            inside = cv2.dilate(inside, cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (2 * r + 1, 2 * r + 1))) > 0
            gained = ~outside & ~inside & (seen.sum(-1) > 0)
            pref = np.array([0.25, 1.0, 0.25, 1.0], np.float32)       # front, right, rear, left
            w[gained] = seen[gained] * pref
            self.gained = gained
        total = w.sum(-1, keepdims=True)
        self.w = np.where(total > 0, w / np.maximum(total, 1e-6), 0).astype(np.float32)
        self.pairs = [(a, b, (self.w[..., a] > 0.15) & (self.w[..., b] > 0.15)) for a, b in ((0, 1), (1, 2), (2, 3), (3, 0))]
        self.gain = np.ones((4, 3), np.float32)

    def even_out(self, tops, memory=0.0):
        """Brightness and colour factors per camera so that neighbours agree where they overlap."""
        A = np.zeros((3, 4, 4)); rhs = np.zeros((3, 4))
        for a, b, zone in self.pairs:
            if zone.sum() < 200:
                continue
            pa, pb = tops[a][zone].reshape(-1, 3).astype(np.float32), tops[b][zone].reshape(-1, 3).astype(np.float32)
            fine = (pa.max(1) < 240) & (pb.max(1) < 240) & (pa.max(1) > 12) & (pb.max(1) > 12)    # not burnt out, not black
            if fine.sum() < 200:
                continue
            ma, mb = np.median(pa[fine], 0) + 1.0, np.median(pb[fine], 0) + 1.0
            for ch in range(3):
                A[ch, a, a] += ma[ch] ** 2; A[ch, b, b] += mb[ch] ** 2
                A[ch, a, b] -= ma[ch] * mb[ch]; A[ch, b, a] -= ma[ch] * mb[ch]
        g = np.ones((4, 3), np.float32)
        for ch in range(3):
            lam = 0.3 * np.trace(A[ch]) / 4 + 1e-6             # pull towards "no change" so the whole does not drift
            g[:, ch] = np.linalg.solve(A[ch] + lam * np.eye(4), lam * np.ones(4))
        g = np.clip(g / g.mean(0, keepdims=True), 0.75, 1.3)
        self.gain = memory * self.gain + (1 - memory) * g
        return self.gain

    def render(self, frame, even=True, memory=0.0, car_picture=True, active=None):
        """active: 1 or 0 per camera (front, right, rear, left). A camera that is out of use (its door or the boot
        is open, see doors.py) gives up its share: where a neighbour also sees the ground, the neighbour shows it
        alone; where only that camera did, nothing is shown, and `self.blank` says where that is."""
        tops = [cv2.remap(frame, mx, my, cv2.INTER_LINEAR) for mx, my in self.maps]
        w = self.w
        self.blank = None
        if active is not None and min(active) < 1:
            keep = np.array(active, np.float32)
            if even:
                # an idle camera must not pull the others' brightness: its overlaps are left out
                pairs = self.pairs
                self.pairs = [(a, b, z if keep[a] and keep[b] else np.zeros_like(z)) for a, b, z in pairs]
            w = self.w * keep
            total = w.sum(-1, keepdims=True)
            self.blank = (total[..., 0] == 0) & (self.w.sum(-1) > 0)
            w = np.where(total > 0, w / np.maximum(total, 1e-6), 0).astype(np.float32)
        gain = self.even_out(tops, memory) if even else np.ones((4, 3), np.float32)
        if active is not None and min(active) < 1 and even:
            self.pairs = pairs
        out = np.zeros(tops[0].shape, np.float32)
        for i, t in enumerate(tops):
            out += t.astype(np.float32) * gain[i] * w[..., i:i + 1]
        out = np.clip(out, 0, 255).astype(np.uint8)
        if car_picture:
            out[self.w.sum(-1) == 0] = (46, 44, 42)            # ground no camera can see: plain dark grey
            out = carpicture.paste(out, self.grid, self.mm_per_px)
        return out

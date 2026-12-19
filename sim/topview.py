"""Bird view from one four-camera frame: every ground point is looked up in the camera that sees it."""
import sys
import numpy as np
import cv2
from camera import Rig


def ground_grid(extent_mm, mm_per_px):
    """Ground points for a picture with the car's front at the top; returns (h, w, 3)."""
    fwd, back, side = extent_mm
    xs = np.arange(fwd, -back, -mm_per_px)                     # rows: far ahead -> far behind
    zs = np.arange(-side, side, mm_per_px)                     # columns: left -> right
    X, Z = np.meshgrid(xs, zs, indexing='ij')
    return np.stack([X, np.zeros_like(X), Z], -1)


def pick_camera(grid, body):
    """Which camera shows each ground point: split along the diagonals from the body's corners."""
    x, z = grid[..., 0], grid[..., 2]
    front, rear, half = body
    ahead, behind = x - front, rear - x
    out = np.abs(z) - half
    cam = np.full(x.shape, -1)
    cam[(ahead > 0) & (ahead >= out)] = 0                      # front
    cam[(behind > 0) & (behind >= out)] = 2                    # rear
    cam[(cam < 0) & (z > half)] = 1                            # right
    cam[(cam < 0) & (z < -half)] = 3                           # left
    return cam


def build_maps(rig, grid, body, frame_w, frame_h):
    names = list(rig.cams)
    which = pick_camera(grid, body)
    mapx = np.full(which.shape, -1, np.float32)
    mapy = np.full(which.shape, -1, np.float32)
    for i, n in enumerate(names):
        cam = rig.cams[n]
        px, seen = cam.project(grid)
        tx, ty = rig.tile_pixel(cam, px, frame_w, frame_h)
        m = (which == i) & seen
        mapx[m], mapy[m] = tx[m], ty[m]
    return mapx, mapy, which


def render(frame, rig, extent_mm=(6000, 6000, 4500), mm_per_px=10, body=(2270, -2150, 900)):
    grid = ground_grid(extent_mm, mm_per_px)
    mapx, mapy, which = build_maps(rig, grid, body, frame.shape[1], frame.shape[0])
    out = cv2.remap(frame, mapx, mapy, cv2.INTER_LINEAR, borderMode=cv2.BORDER_CONSTANT)
    return out, grid, which


if __name__ == '__main__':
    src, dst = sys.argv[1], sys.argv[2]
    frame = cv2.imread(src)
    out, grid, which = render(frame, Rig())
    cv2.imwrite(dst, out)
    print(dst, out.shape)

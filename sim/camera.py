"""The stock 360 app's camera model, as read from its calibration files and libAdjust.so.

World: millimetres on the calibration mat, x forward, y up, z right, origin at the mat's centre.
A camera is CameraPos / LookatPos / CameraUp plus Center, Scale and a lens type.
With a lens type named, the stock code ignores the file's Focal and DistorParam and uses the
lens table: image height on the sensor = Scale * table(angle from the optical axis).
"""
import numpy as np
import luatable

ROOT = __import__('os').path.join(__import__('os').path.dirname(__import__('os').path.abspath(__file__)), '..', '')   # the repository's top folder
STOCK = ROOT + 'stock/calibration/'
NAMES = ['front', 'right', 'rear', 'left']          # order of CalibInfos.Cameras


def _unit(v):
    return v / np.linalg.norm(v)


class Camera:
    def __init__(self, name, cam, offset, lens, sensor):
        I, E = cam['Internal'], cam['External']
        self.name = name
        self.offset = np.array(offset)                         # where its picture sits in the tile, 0..1
        self.size = np.array(I['PixelSize'])                   # its picture in calibration pixels
        self.center = np.array(I['Center'])
        self.scale = I['Scale']
        self.mirror = bool(I.get('Mirror', False))
        sw, sh, pw, ph = sensor[I['Sensor']]
        self.um_per_px = np.array([pw * sw / self.size[0], ph * sh / self.size[1]])
        table = np.array(lens[I['Lens']]['DistortionTable'])
        self.tab_angle = np.radians(table[:, 0])
        self.tab_um = table[:, 1] * 1000.0 * self.scale        # image height, micrometres
        self.max_angle = self.tab_angle[-1]
        self.pos = np.array(E['CameraPos'])
        self.fwd = _unit(np.array(E['LookatPos']) - self.pos)
        self.right = _unit(np.cross(self.fwd, np.array(E['CameraUp'])))
        self.up = np.cross(self.right, self.fwd)

    def project(self, pts):
        """World points (..., 3) -> pixel in this camera's own picture (..., 2), and a seen mask."""
        v = pts - self.pos
        dist = np.linalg.norm(v, axis=-1)
        along = v @ self.fwd
        x, y = v @ self.right, v @ self.up
        angle = np.arccos(np.clip(along / np.maximum(dist, 1e-9), -1, 1))
        height = np.interp(angle, self.tab_angle, self.tab_um)
        rad = np.maximum(np.hypot(x, y), 1e-9)
        sx, sy = height * x / rad, height * y / rad            # micrometres on the sensor
        if self.mirror:
            sx = -sx
        px = self.center[0] + sx / self.um_per_px[0]
        py = self.center[1] - sy / self.um_per_px[1]
        seen = (angle < self.max_angle) & (px >= 0) & (px < self.size[0]) & (py >= 0) & (py < self.size[1])
        return np.stack([px, py], -1), seen

    def ray(self, px, py):
        """Pixel in this camera's picture -> unit direction in the world."""
        sx = (px - self.center[0]) * self.um_per_px[0]
        sy = (self.center[1] - py) * self.um_per_px[1]
        if self.mirror:
            sx = -sx
        rad = np.maximum(np.hypot(sx, sy), 1e-9)
        angle = np.interp(rad, self.tab_um, self.tab_angle)
        side = np.sin(angle) / rad
        return (np.cos(angle)[..., None] * self.fwd + (side * sx)[..., None] * self.right
                + (side * sy)[..., None] * self.up)


class Rig:
    """The four cameras and the tile they arrive in."""

    def __init__(self, calib=STOCK + 'avm-live/calibinfo.lua',
                 lens=STOCK + 'Baios360/birdview/res/lens.lua',
                 sensor=STOCK + 'Baios360/birdview/res/sensor.lua'):
        info = luatable.load(calib)['CalibInfos']
        lens = luatable.load(lens)['Lens']
        sensor = luatable.load(sensor)['Sensor']
        self.info = info
        self.tile = np.array(info['ImageSize'])                # the whole four-camera picture
        self.cams = {n: Camera(n, c, o, lens, sensor)
                     for n, c, o in zip(NAMES, info['Cameras'], info['CameraOffsets'])}

    def tile_pixel(self, cam, px, frame_w, frame_h):
        """A camera's own pixel -> pixel in a frame of the tile at any size (recordings are half size)."""
        fx, fy = frame_w / self.tile[0], frame_h / self.tile[1]
        return (px[..., 0] + cam.offset[0] * self.tile[0]) * fx, (px[..., 1] + cam.offset[1] * self.tile[1]) * fy

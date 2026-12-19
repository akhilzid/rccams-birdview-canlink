"""The 3D view, simulated: the camera pictures laid on the bowl (bowl.py), the car's model standing in the middle,
looked at from a point that can be moved around the car.

usage: view3d.py calibration.json recording at_s out.jpg [turn_deg] [height_deg] [distance_mm]
       turn 0 = from behind the car looking forward, 90 = from its right side; height 90 = straight down.
"""
import sys
import numpy as np
import cv2
import car
import car3d
import bowl
from owncam import OwnRig
from topview import ground_grid
from blend import Blender

ROOT = __import__('os').path.join(__import__('os').path.dirname(__import__('os').path.abspath(__file__)), '..', '')   # the repository's top folder
MODEL = __import__('os').environ.get('TIAGO_MODEL', ROOT + 'stock/reference/tiago-3d/source/tata_tiago.glb')   # or set TIAGO_MODEL to the downloaded .glb
FOV = 50.0
TARGET = np.array([0.0, 500.0, 0.0])

BOWL_VS = '''#version 330
uniform mat4 mvp;
in vec3 in_pos; in vec3 in_uvw;
out vec3 uvw;
void main() { uvw = in_uvw; gl_Position = mvp * vec4(in_pos, 1.0); }
'''
BOWL_FS = '''#version 330
uniform sampler2D frame; uniform vec3 gain;
in vec3 uvw; out vec4 color;
void main() { color = vec4(texture(frame, uvw.xy).rgb * gain * uvw.z, 1.0); }
'''
LINE_VS = '''#version 330
uniform mat4 mvp; in vec2 in_xz; in vec3 in_col; out vec3 col;
void main() { col = in_col; gl_Position = mvp * vec4(in_xz.x, 4.0, in_xz.y, 1.0); }
'''
LINE_FS = '''#version 330
in vec3 col; out vec4 color;
void main() { color = vec4(col, 0.9); }
'''
PANEL_VS = '''#version 330
uniform mat4 mvp; in vec3 in_pos; in vec3 in_col; out vec3 col;
void main() { col = in_col; gl_Position = mvp * vec4(in_pos, 1.0); }
'''
PANEL_FS = '''#version 330
in vec3 col; out vec4 color;
void main() { color = vec4(col, 0.82); }
'''
SHADOW_VS = '''#version 330
uniform mat4 mvp; in vec2 in_xz; out vec2 xz;
void main() { xz = in_xz; gl_Position = mvp * vec4(in_xz.x, 2.0, in_xz.y, 1.0); }
'''
SHADOW_FS = '''#version 330
uniform vec2 half_size; in vec2 xz; out vec4 color;
void main() {
    vec2 d = abs(xz) - half_size;                       // outside the car's own outline: fades over 25 cm
    float out_ = length(max(d, 0.0));
    color = vec4(0.03, 0.03, 0.035, 0.80 * (1.0 - smoothstep(0.0, 250.0, out_)));
}
'''


def eye_of(turn_deg, height_deg, distance):
    t, h = np.radians(turn_deg), np.radians(height_deg)
    back = np.array([-np.cos(t), 0.0, np.sin(t)])               # turn 0: behind the car; 90: at its right
    return TARGET + distance * (np.cos(h) * back + np.sin(h) * np.array([0.0, 1.0, 0.0]))


class Scene:
    def __init__(self, rig, thin=12.0, **how):
        self.model = car3d.Model(MODEL)
        self.drawer = car3d.Drawer(self.model, self.model.thinned(thin, **how) if thin else None)
        ctx = self.ctx = self.drawer.ctx
        self.pts, self.uv, self.w, self.lists = bowl.build(rig)
        self.prog = ctx.program(vertex_shader=BOWL_VS, fragment_shader=BOWL_FS)
        self.passes = []
        for k in range(4):
            data = np.hstack([self.pts, self.uv[:, k], self.w[:, k:k + 1]]).astype('f4')
            vao = ctx.vertex_array(self.prog, [(ctx.buffer(data.tobytes()), '3f 3f', 'in_pos', 'in_uvw')], ctx.buffer(self.lists[k].astype('u4').tobytes()))
            self.passes.append(vao)
        self.shadow = ctx.program(vertex_shader=SHADOW_VS, fragment_shader=SHADOW_FS)
        hx, hz = car.LENGTH / 2 + 400, car.MIRROR_TIP_TO_TIP / 2 + 400
        quad = np.array([[-hx, -hz], [hx, -hz], [-hx, hz], [hx, hz]], 'f4')
        self.shadow_vao = ctx.vertex_array(self.shadow, [(ctx.buffer(quad.tobytes()), '2f', 'in_xz')])
        self.line = ctx.program(vertex_shader=LINE_VS, fragment_shader=LINE_FS)
        self.panel = ctx.program(vertex_shader=PANEL_VS, fragment_shader=PANEL_FS)
        self.active = (1.0, 1.0, 1.0, 1.0)
        # the same evening-out of the cameras as the bird view's
        self.rig = rig
        self.blender = None
        self.tex = None

    def set_active(self, active):
        """Cameras out of use (doors.active): their share is dropped and the others' shares made whole again."""
        if tuple(active) == self.active:
            return
        self.active = tuple(active)
        w = self.w * np.array(active, np.float32)
        total = w.sum(1, keepdims=True)
        w = np.where(total > 0, w / np.maximum(total, 1e-6), 0).astype('f4')
        for vao in self.passes:
            vao.release()
        self.passes = []
        for k in range(4):
            data = np.hstack([self.pts, self.uv[:, k], w[:, k:k + 1]]).astype('f4')
            self.passes.append(self.ctx.vertex_array(self.prog, [(self.ctx.buffer(data.tobytes()), '3f 3f', 'in_pos', 'in_uvw')], self.ctx.buffer(self.lists[k].astype('u4').tobytes())))

    def draw(self, frame, turn=0.0, height=35.0, distance=7500.0, size=(840, 720), over=2, lines=None, open_set=None, folded=False, lit=None, wheel_deg=0.0):
        ctx, gl = self.ctx, self.drawer.gl
        import doors
        self.set_active(doors.active(open_set or set()))
        if self.blender is None:
            self.blender = Blender(self.rig, ground_grid((5400, 5400, 3300), 15.0), bowl.BODY, frame.shape[1], frame.shape[0])
        self.blender.render(frame, active=self.active)
        gain = self.blender.gain[:, ::-1]                                # per camera, red green blue
        rgb = cv2.cvtColor(frame, cv2.COLOR_BGR2RGB)
        if self.tex is None or self.tex.size != (rgb.shape[1], rgb.shape[0]):
            self.tex = ctx.texture((rgb.shape[1], rgb.shape[0]), 3, rgb.tobytes())
            self.tex.filter = (gl.LINEAR, gl.LINEAR)
            self.tex.repeat_x = self.tex.repeat_y = False
        else:
            self.tex.write(rgb.tobytes())
        w, h = size[0] * over, size[1] * over
        fbo = ctx.framebuffer([ctx.texture((w, h), 4)], ctx.depth_texture((w, h)))
        fbo.use()
        fbo.clear(0.0, 0.0, 0.0, 1.0)
        eye = eye_of(turn, height, distance)
        view, look = car3d.look_at(eye, TARGET, np.array([0.0, 1.0, 0.0]))
        mvp = car3d.perspective(FOV, size[0] / size[1], 100, 40000) @ view
        # the bowl: no depth, the cameras' shares added up; only its inside is drawn, so the near wall does not hide the car
        ctx.disable(gl.DEPTH_TEST)
        ctx.enable(gl.CULL_FACE)
        ctx.front_face = 'ccw'
        ctx.cull_face = 'front'
        ctx.enable(gl.BLEND)
        ctx.blend_func = (gl.ONE, gl.ONE)
        self.prog['mvp'].write(mvp.T.astype('f4').tobytes())
        self.tex.use(0); self.prog['frame'].value = 0
        for k in range(4):
            self.prog['gain'].value = tuple(float(x) for x in gain[k])
            self.passes[k].render()
        ctx.disable(gl.CULL_FACE)
        ctx.blend_func = (gl.SRC_ALPHA, gl.ONE_MINUS_SRC_ALPHA, gl.ONE, gl.ONE_MINUS_SRC_ALPHA)
        self.shadow['mvp'].write(mvp.T.astype('f4').tobytes())
        self.shadow['half_size'].value = (car.LENGTH / 2 - 60, car.WIDTH / 2 - 40)
        self.shadow_vao.render(gl.TRIANGLE_STRIP)
        if lines is not None:
            # guide lines lie on the ground inside the scene and take part in "what is in front": the car hides
            # what is behind it
            from views import bands
            data = bands(lines)
            if len(data):
                ctx.enable(gl.DEPTH_TEST)
                self.line['mvp'].write(mvp.T.astype('f4').tobytes())
                vao = ctx.vertex_array(self.line, [(ctx.buffer(data.tobytes()), '2f 3f', 'in_xz', 'in_col')])
                vao.render(gl.TRIANGLES)
                vao.release()
        ctx.disable(gl.BLEND)
        # the model's own doors and boot lid stand open, its mirrors folded, its lamps lit (carparts.py)
        part_of = {'front_right': 'door_fr', 'front_left': 'door_fl', 'rear_right': 'door_rr', 'rear_left': 'door_rl', 'boot': 'boot'}
        amounts = {part_of[d]: 1.0 for d in (open_set or ()) if d in part_of}
        if folded:
            amounts.update(mirror_l=1.0, mirror_r=1.0)
        if wheel_deg:
            amounts.update(wheel_fl=wheel_deg, wheel_fr=wheel_deg)
        self.drawer.paint(mvp, eye, look, False, *car3d.limits_of(), target=fbo, amounts=amounts, lit=lit)
        img = np.frombuffer(fbo.read(components=3), np.uint8).reshape(h, w, 3)[::-1]
        fbo.release()
        return cv2.cvtColor(cv2.resize(img, size, interpolation=cv2.INTER_AREA), cv2.COLOR_RGB2BGR)


if __name__ == '__main__':
    calib, src, at_s, out = sys.argv[1:5]
    turn = float(sys.argv[5]) if len(sys.argv) > 5 else 0.0
    height = float(sys.argv[6]) if len(sys.argv) > 6 else 35.0
    dist = float(sys.argv[7]) if len(sys.argv) > 7 else 7500.0
    cap = cv2.VideoCapture(src)
    cap.set(cv2.CAP_PROP_POS_MSEC, float(at_s) * 1000)
    ok, frame = cap.read()
    sc = Scene(OwnRig.load(calib))
    cv2.imwrite(out, sc.draw(frame, turn, height, dist), [cv2.IMWRITE_JPEG_QUALITY, 92])
    print(out, 'bowl points', len(sc.pts), 'triangles per camera', [len(t) for t in sc.lists])

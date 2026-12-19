"""Draws the Tiago 3D model (stock/reference/tiago-3d, "Tata Tiago" by BHP3D on Sketchfab, licence CC-BY-4.0:
the author must be named wherever the pictures are shown) in the car's own colours.

usage: car3d.py model.glb out_prefix
  out_prefix_view.jpg     an angled view, to judge the model
  out_prefix_top.png      straight from above with see-through surroundings, front up, at TOP_MM_PER_PX: the picture
                          carpicture.py puts in the bird view (calib/car_top.png)
  out_prefix_top_folded.png   the same with the mirrors folded (calib/car_top_folded.png)

The model is brought to the car's frame (x forward, y up, z right, mm, origin on the ground under the middle) and
to the real car's length. Drawn with the software graphics driver (no screen needed).
"""
import json
import os
import struct
import sys
import numpy as np
import cv2
import car
import carparts

TOP_MM_PER_PX = 2.0
# EV Teal Blue (the owner, 15 Dec 2026), as light reflected, not screen values. Matched to the maker's picture of the
# colour the owner sent (body about RGB 7-19, 54-66, 67-82 on screen): the first try, from the owner's own photo, was
# "too light blue" (it came out RGB 44, 74, 95: the mirrored sky greyed it).
# Darker again at the owner's word ("Make the color more dark, and can we add the glossiness?"): two thirds of the
# matched value, with the shine coming from lamps mirrored in the paint (see `lamps` in the shader).
PAINT = (0.0004, 0.019, 0.030)
PAINT_SKY = 0.15                     # how much of the sky the paint mirrors: little, as in a studio picture
TRIM = PAINT                         # the mirror caps: teal too (the owner, 15 Dec 2026). The roof is body colour as well ("Roof also same color, not black")
TYPES = {5120: np.int8, 5121: np.uint8, 5122: np.int16, 5123: np.uint16, 5125: np.uint32, 5126: np.float32}
WIDTH = {'SCALAR': 1, 'VEC2': 2, 'VEC3': 3, 'VEC4': 4, 'MAT4': 16}


def read_glb(path):
    b = open(path, 'rb').read()
    magic, _, length = struct.unpack('<4sII', b[:12])
    assert magic == b'glTF'
    off, chunks = 12, {}
    while off < length:
        n, t = struct.unpack('<I4s', b[off:off + 8])
        chunks[t] = b[off + 8:off + 8 + n]
        off += 8 + n
    return json.loads(chunks[b'JSON']), chunks[b'BIN\x00']


def accessor(g, blob, i):
    a = g['accessors'][i]
    v = g['bufferViews'][a['bufferView']]
    dt, w = np.dtype(TYPES[a['componentType']]), WIDTH[a['type']]
    start = v.get('byteOffset', 0) + a.get('byteOffset', 0)
    stride = v.get('byteStride', dt.itemsize * w)
    if stride == dt.itemsize * w:
        arr = np.frombuffer(blob, dt, a['count'] * w, start).reshape(a['count'], w)
    else:
        arr = np.stack([np.frombuffer(blob, dt, w, start + k * stride) for k in range(a['count'])])
    if a.get('normalized'):
        arr = arr.astype(np.float32) / np.iinfo(dt).max
    return arr


def node_matrix(n):
    if 'matrix' in n:
        return np.array(n['matrix'], np.float64).reshape(4, 4).T
    m = np.eye(4)
    if 'scale' in n:
        m = np.diag(list(n['scale']) + [1.0]) @ m
    if 'rotation' in n:
        x, y, z, w = n['rotation']
        r = np.array([[1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w)],
                      [2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w)],
                      [2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)]])
        t = np.eye(4); t[:3, :3] = r
        m = t @ m
    if 'translation' in n:
        t = np.eye(4); t[:3, 3] = n['translation']
        m = t @ m
    return m


class Model:
    """All triangles of the model in the car's frame, grouped by material."""

    def __init__(self, path):
        g, blob = read_glb(path)
        self.g, self.blob = g, blob
        self.materials = g['materials']
        parts = []                                           # (material, positions, normals, uv, indices)

        def walk(i, parent, group=''):
            n = g['nodes'][i]
            m = parent @ node_matrix(n)
            if 'mesh' in n:
                for pr in g['meshes'][n['mesh']]['primitives']:
                    if pr.get('mode', 4) != 4:
                        continue
                    at = pr['attributes']
                    p = accessor(g, blob, at['POSITION']).astype(np.float64)
                    p = p @ m[:3, :3].T + m[:3, 3]
                    idx = accessor(g, blob, pr['indices']).reshape(-1).astype(np.uint32) if 'indices' in pr else np.arange(len(p), dtype=np.uint32)
                    if 'NORMAL' in at:
                        nr = accessor(g, blob, at['NORMAL']).astype(np.float64) @ np.linalg.inv(m[:3, :3])
                    else:
                        nr = np.zeros_like(p)
                        t = idx.reshape(-1, 3)
                        fn = np.cross(p[t[:, 1]] - p[t[:, 0]], p[t[:, 2]] - p[t[:, 0]])
                        for k in range(3):
                            np.add.at(nr, t[:, k], fn)
                    uv = accessor(g, blob, at['TEXCOORD_0']).astype(np.float32) if 'TEXCOORD_0' in at else np.zeros((len(p), 2), np.float32)
                    parts.append([pr.get('material', 0), p, nr, uv, idx, group])
            for c in n.get('children', []):
                walk(c, m, n.get('name', ''))

        for root in g['scenes'][g.get('scene', 0)]['nodes']:
            walk(root, np.eye(4))
        # which way is forward: from the rear lights towards the front lights, flat on the ground (the model is y up)
        names = [m.get('name', '') for m in self.materials]
        mid = lambda key: np.concatenate([q[1] for q in parts if key in names[q[0]]]).mean(0)
        f = mid('front_light') - mid('rear_light')
        f[1] = 0
        f /= np.linalg.norm(f)
        # The lights only say roughly which way: their materials are also used on other parts, unevenly left and
        # right, and taking this direction as it is left the car turned 3 degrees (the owner saw it: "slightly
        # rotated to left"). The model itself stands square to its own axes: take the axis nearest to it.
        axis = np.zeros(3)
        k = 0 if abs(f[0]) > abs(f[2]) else 2
        axis[k] = np.sign(f[k])
        self.turned_by = float(np.degrees(np.arccos(np.clip(f @ axis, -1, 1))))
        f = axis
        up = np.array([0.0, 1.0, 0.0])
        right = np.cross(f, up)
        R = np.stack([f, up, right])                         # model -> car frame (a turn, nothing mirrored)
        allp = np.concatenate([q[1] for q in parts]) @ R.T
        lo, hi = allp.min(0), allp.max(0)
        self.scale = car.LENGTH / (hi[0] - lo[0])
        shift = np.array([(lo[0] + hi[0]) / 2, lo[1], (lo[2] + hi[2]) / 2])
        self.size_mm = (hi - lo) * self.scale
        # Each piece: (material, points, normals, texture places, triangles, part, lamp). `part` is the moving part
        # it belongs to ('body' for what stands still), `lamp` 'l' or 'r' for an indicator's triangles (carparts.py).
        self.parts = []
        for mi, p, nr, uv, idx, group in parts:
            p = ((p @ R.T) - shift) * self.scale
            nr = nr @ R.T
            nr /= np.maximum(np.linalg.norm(nr, axis=1, keepdims=True), 1e-12)
            p, nr, uv = p.astype(np.float32), nr.astype(np.float32), self.uv_of(mi, uv)
            for part, lamp, ix in carparts.split(group, names[mi], p, idx):
                self.parts.append((mi, p, nr, uv, ix, part, lamp))

    def thinned(self, cell=10.0, keep=('primary', 'glass', 'glass.001', 'light'), fine=(), fine_cell=None):
        """The model with fewer triangles, for the stereo: points of a part that fall in the same small box (cell mm)
        become one point. The parts named in `keep` are left as they are (the paint's and the lights' shine shows
        every dent); those named in `fine` get a smaller box of their own (fine_cell).
        Returns one mesh per material, part and lamp: (material number, points, normals, uv, triangles' indices, part, lamp)."""
        by = {}
        outer = cell
        for mi, p, nr, uv, idx, part, lamp in self.parts:
            used, back = np.unique(idx, return_inverse=True)          # only this piece's own points
            p, nr, uv, idx = p[used], nr[used], uv[used], back.reshape(-1).astype(np.uint32)
            name = self.materials[mi].get('name', '')
            cell = fine_cell if any(k in name for k in fine) else None if any(k in name for k in keep) else outer
            if len(idx) > 1500 and cell:
                key = np.floor(p / cell).astype(np.int64)
                _, first, inv = np.unique(key, axis=0, return_index=True, return_inverse=True)
                inv = inv.reshape(-1)
                n = len(first)
                cnt = np.bincount(inv, minlength=n).astype(np.float32)[:, None]
                mean = lambda a: np.stack([np.bincount(inv, a[:, k], n) for k in range(a.shape[1])], 1).astype(np.float32) / cnt
                p2, nr2, uv2 = mean(p), mean(nr), mean(uv)
                nr2 /= np.maximum(np.linalg.norm(nr2, axis=1, keepdims=True), 1e-9)
                t = inv[idx].reshape(-1, 3)
                t = t[(t[:, 0] != t[:, 1]) & (t[:, 1] != t[:, 2]) & (t[:, 0] != t[:, 2])]
                t = t[np.unique(np.sort(t, 1), axis=0, return_index=True)[1]]
                p, nr, uv, idx = p2, nr2, uv2, t.reshape(-1).astype(np.uint32)
            g = by.setdefault((mi, carparts.ORDER.index(part), lamp), [[], [], [], [], 0])
            g[0].append(p); g[1].append(nr); g[2].append(uv); g[3].append(idx + g[4]); g[4] += len(p)
        return [(mi, np.concatenate(g[0]), np.concatenate(g[1]), np.concatenate(g[2]), np.concatenate(g[3]), carparts.ORDER[pi], lamp) for (mi, pi, lamp), g in sorted(by.items())]

    def uv_of(self, mi, uv):
        t = self.materials[mi].get('pbrMetallicRoughness', {}).get('baseColorTexture', {}).get('extensions', {}).get('KHR_texture_transform')
        if not t:
            return uv
        s, o, r = np.array(t.get('scale', [1, 1])), np.array(t.get('offset', [0, 0])), t.get('rotation', 0.0)
        c, sn = np.cos(r), np.sin(r)
        u = uv * s
        return (np.stack([c * u[:, 0] + sn * u[:, 1], -sn * u[:, 0] + c * u[:, 1]], 1) + o).astype(np.float32)

    def image(self, tex_index):
        img = self.g['images'][self.g['textures'][tex_index]['source']]
        v = self.g['bufferViews'][img['bufferView']]
        data = np.frombuffer(self.blob, np.uint8, v['byteLength'], v.get('byteOffset', 0))
        im = cv2.imdecode(data, cv2.IMREAD_UNCHANGED)
        if im.ndim == 2:
            im = cv2.cvtColor(im, cv2.COLOR_GRAY2BGRA)
        elif im.shape[2] == 3:
            im = cv2.cvtColor(im, cv2.COLOR_BGR2BGRA)
        return cv2.cvtColor(im, cv2.COLOR_BGRA2RGBA)


VS = '''#version 330
uniform mat4 mvp; uniform mat4 part;      // part: where this moving part stands now (carparts.py)
in vec3 in_pos; in vec3 in_nrm; in vec2 in_uv;
out vec3 wpos; out vec3 lpos; out vec3 nrm; out vec2 uv;
void main() { vec4 w = part * vec4(in_pos, 1.0); wpos = w.xyz; lpos = in_pos; nrm = mat3(part) * in_nrm; uv = in_uv; gl_Position = mvp * w; }
'''
FS = '''#version 330
uniform vec4 base; uniform bool has_tex; uniform sampler2D tex; uniform float rough; uniform int kind;   // 1 paint, 2 glass
uniform vec3 eye; uniform vec3 look; uniform bool ortho; uniform bool only_paint;
uniform vec3 paint; uniform float paint_sky; uniform vec3 trim; uniform float body_half; uniform float mirror_y; uniform vec2 mirror_x;
uniform float lit; uniform vec3 lit_col;   // a lamp: how brightly it shines now, 0..1, and in which colour
in vec3 wpos; in vec3 lpos; in vec3 nrm; in vec2 uv;
out vec4 color;
// what the car's shiny parts mirror: a bright overcast sky, a paler band at the horizon, dark ground, one soft lamp
// studio lamps, seen only as reflections: two long light boxes overhead along the car's sides, and a wide one
// across, ahead and behind. They are what makes the paint and the glass look glossy.
vec3 lamps(vec3 d) {
    if (d.y <= 0.05) return vec3(0.0);
    float side = atan(abs(d.z), d.y), along = atan(d.x, d.y);
    float strip = exp(-pow((side - 0.52) / 0.085, 2.0)) * smoothstep(1.25, 0.9, abs(along));
    float cross_ = exp(-pow((abs(along) - 0.80) / 0.10, 2.0)) * smoothstep(0.75, 0.45, side);
    return vec3(1.0, 1.0, 0.98) * (3.4 * strip + 2.2 * cross_);
}
vec3 sky(vec3 d) {
    float h = d.y;
    vec3 c = h > 0.0 ? mix(vec3(0.80, 0.84, 0.90), vec3(0.42, 0.52, 0.68), pow(h, 0.6)) : mix(vec3(0.34, 0.33, 0.31), vec3(0.10, 0.10, 0.10), pow(-h, 0.5));
    vec3 lamp = normalize(vec3(0.35, 0.80, 0.30));
    c += vec3(2.2) * pow(max(dot(d, lamp), 0.0), 60.0);
    return c;
}
void main() {
    if (only_paint) { color = kind == 1 ? vec4(1.0) : vec4(0.0, 0.0, 0.0, 1.0); return; }
    vec3 n = normalize(nrm);
    vec3 v = ortho ? -look : normalize(eye - wpos);
    if (dot(n, v) < 0.0) n = -n;
    vec4 b = base;
    if (has_tex) { vec4 t = texture(tex, uv); b *= vec4(pow(t.rgb, vec3(2.2)), t.a); }
    float r = rough;
    if (kind == 1) {
        b.rgb = paint;
        // the mirror caps: the paint that sticks out past the body, at the mirrors' place. Body colour on this car
        // (the user: "make the mirror caps teal too"), so `trim` is given the paint's colour.
        if (abs(lpos.z) > body_half && lpos.y > mirror_y && lpos.x > mirror_x.x && lpos.x < mirror_x.y) b.rgb = trim;
    }
    vec3 key = normalize(vec3(0.35, 0.80, 0.30));
    float up = n.y * 0.5 + 0.5;
    vec3 light = mix(vec3(0.16, 0.15, 0.15), vec3(0.60, 0.62, 0.66), up) + vec3(0.60) * max(dot(n, key), 0.0);
    vec3 c = b.rgb * light;
    float alpha = b.a;
    if (r < 0.6 || kind == 2) {
        float f = 0.04 + 0.96 * pow(1.0 - max(dot(n, v), 0.0), 5.0);
        vec3 rd = reflect(-v, n);
        vec3 m = sky(rd);
        if (kind == 1) m *= paint_sky;
        m += lamps(rd) * (kind == 2 ? 0.45 : 1.0);
        if (kind == 1) f = 0.055 + 0.945 * pow(1.0 - max(dot(n, v), 0.0), 5.0);
        c = c * (1.0 - f) + m * f;
        if (kind == 2) { c = b.rgb * 0.25 + m * (f + 0.10); alpha = max(b.a, 0.80) + f * 0.2; }
    }
    c = mix(c, lit_col * (0.75 + 0.6 * max(dot(n, v), 0.0)), lit);
    color = vec4(pow(clamp(c, 0.0, 1.0), vec3(1.0 / 2.2)), clamp(max(alpha, lit), 0.0, 1.0));
}
'''


GLOW_VS = '''#version 330
uniform mat4 mvp; uniform vec3 at; uniform vec3 right; uniform vec3 up; uniform float half_mm;
in vec2 in_c; out vec2 c;
void main() { c = in_c; gl_Position = mvp * vec4(at + (right * in_c.x + up * in_c.y) * half_mm, 1.0); }
'''
GLOW_FS = '''#version 330
uniform float lit; uniform vec3 col; in vec2 c; out vec4 color;
void main() { float r = length(c); float g = exp(-r * r * 5.0) * (1.0 - smoothstep(0.8, 1.0, r)); color = vec4(col * g * lit, 0.0); }
'''


class Drawer:
    def __init__(self, model, parts=None):
        import moderngl
        os.environ.setdefault('__EGL_VENDOR_LIBRARY_FILENAMES', '/usr/share/glvnd/egl_vendor.d/50_mesa.json')
        self.gl = moderngl
        self.ctx = moderngl.create_standalone_context(backend='egl', device_index=1)      # the software driver
        self.model = model
        self.prog = self.ctx.program(vertex_shader=VS, fragment_shader=FS)
        self.glow = self.ctx.program(vertex_shader=GLOW_VS, fragment_shader=GLOW_FS)
        self.glow_vao = self.ctx.vertex_array(self.glow, [(self.ctx.buffer(np.array([-1, -1, 1, -1, -1, 1, 1, 1], 'f4').tobytes()), '2f', 'in_c')])
        self.items, self.textures = [], {}
        for mi, p, nr, uv, idx, part, lamp in (parts if parts is not None else model.parts):
            m = model.materials[mi]
            vbo = self.ctx.buffer(np.hstack([p, nr, uv]).astype('f4').tobytes())
            ibo = self.ctx.buffer(idx.astype('u4').tobytes())
            vao = self.ctx.vertex_array(self.prog, [(vbo, '3f 3f 2f', 'in_pos', 'in_nrm', 'in_uv')], ibo)
            pbr = m.get('pbrMetallicRoughness', {})
            tex = None
            if 'baseColorTexture' in pbr:
                ti = pbr['baseColorTexture']['index']
                if ti not in self.textures:
                    im = model.image(ti)
                    t = self.ctx.texture((im.shape[1], im.shape[0]), 4, im.tobytes())
                    t.build_mipmaps(); t.filter = (moderngl.LINEAR_MIPMAP_LINEAR, moderngl.LINEAR)
                    self.textures[ti] = t
                tex = self.textures[ti]
            name = m.get('name', '')
            kind = 1 if name == 'primary' else 2 if m.get('alphaMode') == 'BLEND' else 0
            self.items.append(dict(vao=vao, base=pbr.get('baseColorFactor', [1, 1, 1, 1]), tex=tex, rough=pbr.get('roughnessFactor', 1.0), kind=kind, part=part, lamp=lamp))

    def paint(self, mvp, eye, look, ortho, body_half, mirror_y, mirror_x, only_paint=False, target=None, amounts=None, lit=None):
        """Draws the car into the picture that is in use now (`target`: its framebuffer, for the depth switch).
        amounts: {part: 0..1 open / folded} (carparts.pose); lit: {lamp name: 0..1} how each lamp shines (carparts.levels)."""
        pose = carparts.pose(amounts or {})
        lit = lit or {}
        self.ctx.enable(self.gl.DEPTH_TEST)
        self.ctx.disable(self.gl.CULL_FACE)
        pr = self.prog
        pr['mvp'].write(mvp.T.astype('f4').tobytes())
        pr['eye'].value = tuple(eye); pr['look'].value = tuple(look); pr['ortho'].value = ortho; pr['only_paint'].value = only_paint
        pr['paint'].value = PAINT; pr['paint_sky'].value = PAINT_SKY; pr['trim'].value = TRIM
        pr['body_half'].value = body_half; pr['mirror_y'].value = mirror_y; pr['mirror_x'].value = tuple(mirror_x)
        for blended in (False, True):
            if blended:
                self.ctx.enable(self.gl.BLEND)
                self.ctx.blend_func = (self.gl.SRC_ALPHA, self.gl.ONE_MINUS_SRC_ALPHA, self.gl.ONE, self.gl.ONE_MINUS_SRC_ALPHA)
                if target is not None:
                    target.depth_mask = False
            for it in self.items:
                if (it['kind'] == 2) != blended or (only_paint and blended):
                    continue
                pr['base'].value = tuple(it['base']); pr['rough'].value = it['rough']; pr['kind'].value = it['kind']
                pr['part'].write(pose.get(it['part'], np.eye(4)).T.astype('f4').tobytes())
                pr['lit'].value = float(lit.get(it['lamp'], 0.0)); pr['lit_col'].value = carparts.COLOUR[it['lamp']]
                pr['has_tex'].value = it['tex'] is not None
                if it['tex'] is not None:
                    it['tex'].use(0); pr['tex'].value = 0
                it['vao'].render()
        if any(lit.values()) and not only_paint:
            # the lamps' halos: light added on top, hidden where the car stands in front of the lamp
            self.ctx.enable(self.gl.BLEND)
            self.ctx.blend_func = (self.gl.ONE, self.gl.ONE)
            g = self.glow
            g['mvp'].write(mvp.T.astype('f4').tobytes())
            for side, x, y, z, part, half in carparts.glows():
                if lit.get(side, 0) <= 0:
                    continue
                g['half_mm'].value = half; g['col'].value = carparts.COLOUR[side]
                at = (pose.get(part, np.eye(4)) @ np.array([x, y, z, 1.0]))[:3]         # a mirror's lamp goes where the mirror goes
                toeye = -np.asarray(look, float) if ortho else np.asarray(eye, float) - at
                toeye /= np.linalg.norm(toeye)
                r = np.cross([0.0, 1.0, 0.0], toeye)
                r = r / np.linalg.norm(r) if np.linalg.norm(r) > 1e-6 else np.array([0.0, 0.0, 1.0])
                u = np.cross(toeye, r)
                g['at'].value = tuple(at + toeye * 60.0); g['right'].value = tuple(r); g['up'].value = tuple(u); g['lit'].value = float(lit[side])
                self.glow_vao.render(self.gl.TRIANGLE_STRIP)
        if target is not None:
            target.depth_mask = True
        self.ctx.disable(self.gl.BLEND)

    def draw(self, mvp, size, eye, look, ortho, body_half, mirror_y, mirror_x, over=2, only_paint=False, amounts=None, lit=None):
        w, h = size[0] * over, size[1] * over
        fbo = self.ctx.framebuffer([self.ctx.texture((w, h), 4)], self.ctx.depth_texture((w, h)))
        fbo.use()
        fbo.clear(0, 0, 0, 0)
        self.paint(mvp, eye, look, ortho, body_half, mirror_y, mirror_x, only_paint, fbo, amounts, lit)
        img = np.frombuffer(fbo.read(components=4), np.uint8).reshape(h, w, 4)[::-1]
        fbo.release()
        return cv2.resize(img, size, interpolation=cv2.INTER_AREA)        # red, green, blue, cover


def look_at(eye, target, up):
    f = target - eye; f = f / np.linalg.norm(f)
    s = np.cross(f, up); s /= np.linalg.norm(s)
    u = np.cross(s, f)
    m = np.eye(4)
    m[0, :3], m[1, :3], m[2, :3] = s, u, -f
    m[:3, 3] = -m[:3, :3] @ eye
    return m, f


def perspective(fov_deg, aspect, near, far):
    t = 1 / np.tan(np.radians(fov_deg) / 2)
    return np.array([[t / aspect, 0, 0, 0], [0, t, 0, 0], [0, 0, (far + near) / (near - far), 2 * far * near / (near - far)], [0, 0, -1, 0]])


def orthographic(hw, hh, near, far):
    return np.array([[1 / hw, 0, 0, 0], [0, 1 / hh, 0, 0], [0, 0, -2 / (far - near), -(far + near) / (far - near)], [0, 0, 0, 1]])


def limits_of():
    """Where the mirror caps are, for the shader: beyond this half width, above this height, between these x."""
    mx = car.LENGTH / 2 - car.MIRROR_CAMERA_FROM_FRONT
    return (car.WIDTH / 2 * 1.03, 800.0, (mx - 300, mx + 260))


def top_view(d, limits, mm_per_px=TOP_MM_PER_PX, margin=60, amounts=None):
    """Straight from above, front up, the car's right on the right. Returns RGBA and the picture's reach in mm."""
    hw = car.MIRROR_TIP_TO_TIP / 2 + margin
    hh = car.LENGTH / 2 + margin
    eye = np.array([0.0, 5000.0, 0.0])
    view, f = look_at(eye, np.array([0.0, 0.0, 0.0]), np.array([1.0, 0.0, 0.0]))
    size = (int(round(2 * hw / mm_per_px)), int(round(2 * hh / mm_per_px)))
    mvp = orthographic(hw, hh, 100, 8000) @ view
    img = d.draw(mvp, size, eye, f, True, *limits, over=3, amounts=amounts).copy()
    # The model's panels do not quite meet in places (seen: a bright line across the roof's rear edge, where the
    # light interior shows through): narrow slits inside the paint that are brighter than the paint are filled in
    # from their surroundings. Dark slits, the real door gaps, stay.
    paint = d.draw(mvp, size, eye, f, True, *limits, over=3, only_paint=True, amounts=amounts)[..., 0] > 127
    k = int(round(14 / mm_per_px)) | 1
    closed = cv2.morphologyEx(paint.astype(np.uint8), cv2.MORPH_CLOSE, cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (k, k))) > 0
    grey = img[..., :3].astype(np.float32).mean(-1)
    around = cv2.blur(np.where(paint, grey, 0), (31, 31)) / np.maximum(cv2.blur(paint.astype(np.float32), (31, 31)), 1e-3)
    slit = closed & ~paint & (grey > around + 18)
    slit = cv2.dilate(slit.astype(np.uint8), np.ones((3, 3), np.uint8))
    img[..., :3] = cv2.inpaint(np.ascontiguousarray(img[..., :3]), slit, 4, cv2.INPAINT_TELEA)
    return img, (hw, hh), int(slit.sum())


if __name__ == '__main__':
    path, out = sys.argv[1:3]
    m = Model(path)
    print('model at the real length %d mm: width %.0f (over mirrors), height %.0f; the real car: %d over mirrors, %d high' %
          (car.LENGTH, m.size_mm[2], m.size_mm[1], car.MIRROR_TIP_TO_TIP, car.HEIGHT))
    print('triangles', sum(len(q[4]) // 3 for q in m.parts), 'scale', m.scale)
    print('the lights pointed %.1f degrees off the model\'s own axis; the axis is used' % m.turned_by)
    d = Drawer(m)
    paint = np.concatenate([q[1][np.unique(q[4])] for q, it in zip(m.parts, d.items) if it['kind'] == 1])
    top = paint[:, 1].max()
    print('paint reaches %.0f mm high, %.0f mm out to the side' % (top, np.abs(paint[:, 2]).max()))
    mx = car.LENGTH / 2 - car.MIRROR_CAMERA_FROM_FRONT             # where the mirrors are along the car
    limits = (float(os.environ.get('BODY_HALF', car.WIDTH / 2 * 1.03)), float(os.environ.get('MIRROR_Y', 800)), (mx - 300, mx + 260))
    eye = np.array([4300.0, 2300.0, 3300.0])
    view, f = look_at(eye, np.array([0.0, 620.0, 0.0]), np.array([0.0, 1.0, 0.0]))
    img = d.draw(perspective(32, 1.6, 200, 20000) @ view, (1600, 1000), eye, f, False, *limits)
    a = img[..., 3:].astype(np.float32) / 255
    back = np.full(img.shape[:2] + (3,), 60, np.float32)
    back[:] = np.linspace(95, 45, img.shape[0])[:, None, None]
    cv2.imwrite(out + '_view.jpg', cv2.cvtColor((img[..., :3] * a + back * (1 - a)).astype(np.uint8), cv2.COLOR_RGB2BGR), [cv2.IMWRITE_JPEG_QUALITY, 92])
    t, reach, filled = top_view(d, limits)
    cv2.imwrite(out + '_top.png', cv2.cvtColor(t, cv2.COLOR_RGBA2BGRA))
    tf, _, _ = top_view(d, limits, amounts={'mirror_l': 1.0, 'mirror_r': 1.0})          # the same frame, the mirrors folded
    cv2.imwrite(out + '_top_folded.png', cv2.cvtColor(tf, cv2.COLOR_RGBA2BGRA))
    with open(out + '_top.json', 'w') as fh:
        json.dump(dict(mm_per_px=TOP_MM_PER_PX, centre_x_mm=reach[0], front_y_mm=reach[1] - car.LENGTH / 2,
                       source='Tata Tiago by BHP3D, https://sketchfab.com/3d-models/tata-tiago-7ae10b287a184453b19a83ed5b37c007, CC-BY-4.0; recoloured'), fh, indent=1)
    side = np.concatenate([q[1][np.unique(q[4])] for q, it in zip(m.parts, d.items) if it['kind'] == 1])
    side = side[(side[:, 0] < limits[2][0]) | (side[:, 0] > limits[2][1])]
    print('top view', t.shape, 'reach mm', reach, '| slit pixels filled', filled, '| body half width in the model %.0f mm (real %.0f)' % (np.abs(side[:, 2]).max(), car.WIDTH / 2))

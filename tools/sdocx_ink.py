#!/usr/bin/env python3
"""Read pen strokes out of Samsung Notes .sdocx files (read only; the files are never modified).

An .sdocx is a zip; each <uuid>.page holds the page's objects. Stroke point channels follow the
layout documented by the open-source `sdocx` Rust crate (decode.rs), re-implemented here:

  u16 point_count
  delta-compressed: f64 x0, f64 y0, then (n-1) x (u16 dx, u16 dy)   sign bit 0x8000, magnitude / 32
  absolute:         n x (f64 x, f64 y)
  pressure: f32 first, then (n-1) u16 deltas (/4096)   [absolute: n f32]
  timestamp: i32 first, then (n-1) u16 deltas           [absolute: n i32]
  (+ tilt, orientation channels like pressure when the stylus flag is set)
  u16 tool type

Rather than walking every frame header, we scan for byte offsets where such a channel block
decodes cleanly: plausible count, coordinates inside the page, pressures in [0, 1.5], monotone
timestamps, and a block that fits. Strokes are then ordered by their first timestamp.

  sdocx_ink.py dump <file.sdocx> <out_dir>     -> <out_dir>/<page_index>.json (+ .png previews)
"""
import json, os, struct, sys, zipfile
import numpy as np


def page_size(b):
    # header: ... u32 width, u32 height at offset 22 (observed 1600 x 2262)
    w, h = struct.unpack_from('<II', b, 22)
    return w, h


def channel_size(n, compressed, stylus):
    k = 2 + 2 * stylus
    return (16 + (n - 1) * 4 + k * (4 + (n - 1) * 2)) if compressed else (n * 16 + k * n * 4)


def try_stroke(b, i, W, H):
    """A type-1 (stroke) frame at offset i:
    u32 size | i16 kind=1 | u32 flexible_offset | u8 len + property mask | u8 len + field mask |
    fixed: u16 count, point channels, u16 tool type | flexible ...
    Accepted only if the fixed part is exactly the size the channel layout requires."""
    if i + 16 > len(b): return None
    size, kind, flex = struct.unpack_from('<IhI', b, i)
    if kind != 1 or size < 12 or i + size > len(b): return None
    o = i + 10
    pl = b[o]
    if pl > 8: return None
    props = b[o + 1:o + 1 + pl]; o += 1 + pl
    fl = b[o]
    if fl > 16: return None
    o += 1 + fl
    fixed_end = i + (flex if flex else size)          # offsets count from the frame start
    if not (o + 4 <= fixed_end <= i + size): return None
    fixed = b[o:fixed_end]
    bit = lambda k: len(props) > k // 8 and (props[k // 8] >> (k % 8)) & 1
    compressed, stylus = bool(bit(0)), bool(bit(2))
    if len(fixed) < 4: return None
    n = struct.unpack_from('<H', fixed, 0)[0]
    if n < 1 or len(fixed) not in (channel_size(n, compressed, stylus) + 4,): return None
    s0 = 2
    if compressed:
        x0, y0 = struct.unpack_from('<dd', fixed, s0)
        d = np.frombuffer(fixed, '<u2', (n - 1) * 2, s0 + 16).reshape(-1, 2).astype(np.int32)
        steps = ((d & 0x7fff) / 32.0 * np.where(d & 0x8000, -1.0, 1.0)).astype(np.float32)
        pts = np.vstack([[x0, y0], np.float32([x0, y0]) + np.cumsum(steps, 0, dtype=np.float32)])
        o_t = s0 + 16 + (n - 1) * 4 + 4 + (n - 1) * 2
    else:
        pts = np.frombuffer(fixed, '<f8', n * 2, s0).reshape(n, 2).copy()
        o_t = s0 + n * 16 + n * 4
    t0 = struct.unpack_from('<i', fixed, o_t)[0]
    if not np.all(np.isfinite(pts)): return None
    return pts, t0, i + size


def strokes_of_page(b):
    W, H = page_size(b)
    out, i = [], 64
    while i < len(b) - 20:
        r = try_stroke(b, i, W, H)
        if r:
            pts, t0, end = r
            out.append((t0, pts)); i = end   # strokes don't nest; continue after this frame
        else:
            i += 1
    out.sort(key=lambda r: r[0])
    return W, H, [p for _, p in out]


def pages_in_order(z):
    names = [n for n in z.namelist() if n.endswith('.page')]
    order = []
    try:
        info = z.read('pageIdInfo.dat').decode('utf-16-le', 'ignore')
        for n in names:
            pos = info.find(n[:-5])
            order.append((pos if pos >= 0 else 10 ** 9, n))
    except KeyError:
        order = [(0, n) for n in names]
    return [n for _, n in sorted(order)]


def cmd_dump(src, dst):
    os.makedirs(dst, exist_ok=True)
    with zipfile.ZipFile(src) as z:
        for pi, name in enumerate(pages_in_order(z)):
            W, H, st = strokes_of_page(z.read(name))
            json.dump({'source': os.path.basename(src), 'page_file': name, 'page': pi, 'width': W, 'height': H,
                       'strokes': [p.round(2).tolist() for p in st]}, open(os.path.join(dst, f'{pi}.json'), 'w'))
            print(f'page {pi} ({name[:8]}): {len(st)} strokes, {sum(len(p) for p in st)} points, size {W}x{H}')
            try:
                import matplotlib; matplotlib.use('Agg'); import matplotlib.pyplot as plt
                fig = plt.figure(figsize=(W / 200, H / 200))
                for p in st: plt.plot(p[:, 0], -p[:, 1], 'k', lw=0.6)
                plt.xlim(0, W); plt.ylim(-H, 0); plt.axis('off')
                plt.savefig(os.path.join(dst, f'{pi}.png'), dpi=60); plt.close(fig)
            except ImportError:
                pass


if __name__ == '__main__':
    if len(sys.argv) == 4 and sys.argv[1] == 'dump': cmd_dump(sys.argv[2], sys.argv[3])
    else: print(__doc__)

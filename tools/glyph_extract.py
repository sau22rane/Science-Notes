#!/usr/bin/env python3
"""Cut a filled-in glyph template (Science Notes book ink) into per-character glyphs.

  python tools/glyph_extract.py <ink.json> [--book-page-offset N]
      -> training-data/glyphs/glyphs.json, glyphs-preview.png

<ink.json> is the book's ink file from the Tab (files/books/<id>/ink.json, read with
`adb exec-out run-as com.notedrop.app cat files/books/<id>/ink.json > ink.json`):
{"pages": {"0": [stroke, ...]}}, stroke = {"points": [x, y, pressure, ...], ...} in book-page
units (1000 across; height = 1000 * page aspect).

Each stroke goes to the box that holds its bounding-box centre. Glyph coordinates are relative to
the box's left edge and baseline, in x-heights (baseline -> x-line = 1, y grows downward), with the
ink's own left edge moved to x = 0 and its width kept as 'advance'.
"""
import argparse, json, os
import numpy as np

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'training-data', 'glyphs')


def main():
    ap = argparse.ArgumentParser(); ap.add_argument('ink'); ap.add_argument('--book-page-offset', type=int, default=0)
    a = ap.parse_args()
    lay = json.load(open(os.path.join(ROOT, 'template-layout.json')))
    ink = json.load(open(a.ink))['pages']
    U = 1000.0; HU = U * lay['page_h_in'] / lay['page_w_in']
    glyphs, unassigned = {}, 0
    for pg in lay['pages']:
        strokes = ink.get(str(pg['page'] + a.book_page_offset), [])
        pts = [np.asarray(s['points'], np.float64).reshape(-1, 3) for s in strokes if s.get('ink', 'PEN') != 'HIGHLIGHTER']
        owner = {}
        for si, p in enumerate(pts):
            cx = (p[:, 0].min() + p[:, 0].max()) / 2 / U; cy = (p[:, 1].min() + p[:, 1].max()) / 2 / HU
            hit = [ci for ci, c in enumerate(pg['cells']) if c['box'][0] <= cx <= c['box'][2] and c['box'][1] <= cy <= c['box'][3]]
            if hit: owner.setdefault(hit[0], []).append(si)
            else: unassigned += 1
        for ci, sis in owner.items():
            c = pg['cells'][ci]
            base = c['baseline'] * HU; xh = (c['baseline'] - c['xline']) * HU
            ps = [pts[i] for i in sis]
            x0 = min(p[:, 0].min() for p in ps); x1 = max(p[:, 0].max() for p in ps)
            g = {'strokes': [[[round((x - x0) / xh, 4), round((y - base) / xh, 4), round(float(pr), 3)] for x, y, pr in p] for p in ps],
                 'advance': round((x1 - x0) / xh, 4)}
            glyphs.setdefault(c['token'], []).append(g)
    want = {c['token'] for pg in lay['pages'] for c in pg['cells']}
    missing = sorted(want - set(glyphs))
    json.dump({'units': 'x-height, origin = ink left edge on the baseline, y down', 'glyphs': glyphs},
              open(os.path.join(ROOT, 'glyphs.json'), 'w'), ensure_ascii=False)
    print(len(glyphs), 'characters,', sum(map(len, glyphs.values())), 'samples;', unassigned, 'strokes outside boxes;',
          'missing:', ' '.join(missing) or 'none')
    preview(glyphs)


def preview(glyphs):
    import matplotlib; matplotlib.use('agg'); import matplotlib.pyplot as plt
    toks = list(glyphs); cols = 12; rows = -(-len(toks) // cols)
    fig, axs = plt.subplots(rows, cols, figsize=(cols * 1.1, rows * 0.9))
    for ax in np.ravel(axs): ax.axis('off')
    for ax, t in zip(np.ravel(axs), toks):
        x = 0.0
        for g in glyphs[t]:
            for s in g['strokes']:
                s = np.asarray(s); ax.plot(s[:, 0] + x, s[:, 1], 'k-', lw=0.8)
            x += g['advance'] + 0.4
        ax.axhline(0, color='0.8', lw=0.4); ax.axhline(-1, color='0.85', lw=0.3, ls='--')
        ax.set_ylim(1.2, -2.4); ax.set_aspect('equal'); ax.set_title(t, fontsize=7)
    fig.tight_layout(); fig.savefig(os.path.join(ROOT, 'glyphs-preview.png'), dpi=110)


if __name__ == '__main__':
    main()

#!/usr/bin/env python3
"""Line-level pairs from Samsung Notes pages (decoded by sdocx_ink.py), reusing line_pairs.py's
segmentation, rendering and review page. Separate folders so the QM set is never touched:

  inputs   training-data/raw/samsung/<notebook>/<page>.json
  work     training-data/work-samsung/ (pages.txt, labels.txt, overrides.json, corrections.txt, ...)
  output   training-data/lines-samsung/pair-<id>.json/.png + training-data/review-samsung.html

  pick [N]      choose ~N pages spread over notebooks -> work-samsung/pages.txt (kept if it exists)
  segment       page overviews with numbered line boxes -> work-samsung/pages/
  sheets        numbered line images for transcription -> work-samsung/sheets/
  build         labels.txt -> lines-samsung/ + review-samsung.html
  zoom KEY [a b] one line big -> work-samsung/zoom.png

Coordinates are scaled to SciNotes page units (Samsung pages are 1600 wide, SciNotes ~1000) so the
same thresholds apply. Keys are "<notebook short>:<page>:<n>".
"""
import glob, hashlib, json, math, os, random, sys
import line_pairs as LP

ROOT = LP.ROOT
RAW = os.path.join(ROOT, 'raw', 'samsung')
WORK = os.path.join(ROOT, 'work-samsung')
OUT = os.path.join(ROOT, 'lines-samsung')
SCALE = 1000 / 1600
SHORT = {  # notebook folder prefix -> short key
    'QC_': 'qc', 'QC Exercises': 'qcex', 'QC Sheet': 'qcsh', 'QC assignment': 'qcas',
    'QIS sheet': 'qissh', 'QIS phy': 'qisphy', 'QIS assignment': 'qisas', 'Griffith': 'griff', 'QIS Comp': 'qiscomp',
}


def short_of(folder):
    for k, v in SHORT.items():
        if folder.startswith(k): return v
    return folder.split('_')[0].lower().replace(' ', '')


def notebooks():
    return {short_of(os.path.basename(d)): d for d in sorted(glob.glob(os.path.join(RAW, '*'))) if os.path.isdir(d)}


def page_strokes(nb_dir, pi):
    d = json.load(open(os.path.join(nb_dir, f'{pi}.json')))
    out = []
    for k, pts in enumerate(d['strokes']):
        p = []
        for x, y in pts: p += [x * SCALE, y * SCALE, 0.5]
        xs, ys = p[0::3], p[1::3]
        out.append(dict(id=k, ink='PEN', w=1.6, p=p, cell=None, bb=(min(xs), min(ys), max(xs), max(ys))))
    return d, out


def cmd_pick(n=20):
    dst = os.path.join(WORK, 'pages.txt'); os.makedirs(WORK, exist_ok=True)
    if os.path.exists(dst): print('keeping existing', dst); return
    nbs = notebooks(); rng = random.Random(20261207)
    cands = {}
    for short, d in nbs.items():
        for f in glob.glob(os.path.join(d, '*.json')):
            pi = int(os.path.basename(f)[:-5]); st = json.load(open(f))['strokes']
            if len(st) >= 60: cands.setdefault(short, []).append(pi)
    total = sum(len(v) for v in cands.values())
    picked = []
    for short, pages in sorted(cands.items()):
        k = max(1, round(n * len(pages) / total))
        picked += [(short, p) for p in sorted(rng.sample(sorted(pages), min(k, len(pages))))]
    open(dst, 'w').write('# notebook short<TAB>page   (pages to segment and label)\n' + ''.join(f'{s}\t{p}\n' for s, p in picked))
    print(len(picked), 'pages:', picked)


def picked_pages():
    return [(l.split('\t')[0], int(l.split('\t')[1])) for l in open(os.path.join(WORK, 'pages.txt')) if l.strip() and not l.startswith('#')]


def all_segments():
    ovp = os.path.join(WORK, 'overrides.json')
    ovs = json.load(open(ovp)) if os.path.exists(ovp) else {}
    nbs = notebooks(); res = []
    for short, pi in picked_pages():
        d, strokes = page_strokes(nbs[short], pi)
        page = {'strokes': [], 'tables': []}
        segs = segment_strokes(strokes, ovs.get(f'{short}:{pi}'))
        for n, g in enumerate(segs):
            res.append(dict(note=d['source'], short=short, title=d['source'].rsplit('.', 1)[0], page=pi, n=n,
                            key=f'{short}:{pi}:{n}', **g))
    return res


def band_groups(strokes, jump=None):
    """Lines by ink-density bands (line_pairs.split_rows), each split at wide horizontal gaps.
    Unlike pen-order grouping this keeps matrices written out of order (brackets first) together."""
    out = []
    for row in LP.split_rows(strokes):
        out += LP.hsplit_row(row, xgap=70.0)
    return attach_fragments(out)


def attach_fragments(groups, near=28.0):
    """Small pieces split off a line (fraction denominators, the tail of an integral sign, a
    superscript) join the nearest group they almost touch. Long flat rules stay separate."""
    bb = lambda g: LP.bbox(g)
    def small(g):
        x0, y0, x1, y1 = bb(g); w, h = x1 - x0, y1 - y0
        rule = h < 8 and w > 60
        return not rule and ((h < 26 and w < 160) or w < 22)
    def dist(a, b):
        ax0, ay0, ax1, ay1 = bb(a); bx0, by0, bx1, by1 = bb(b)
        return math.hypot(max(0, max(ax0, bx0) - min(ax1, bx1)), max(0, max(ay0, by0) - min(ay1, by1)))
    groups = [list(g) for g in groups]
    changed = True
    while changed:
        changed = False
        for g in sorted(groups, key=lambda g: len(g)):
            if not small(g): continue
            others = [h for h in groups if h is not g]
            if not others: break
            h = min(others, key=lambda h: (dist(g, h), -len(h)))
            if dist(g, h) <= near and not (small(h) and len(h) < len(g)):
                h += g; groups.remove(g); changed = True; break
    return groups


def segment_strokes(strokes, ov):
    """line_pairs.segment_page on already-converted strokes (no tables in Samsung pages), with
    band-based lines instead of pen-order lines unless the override sets "mode": "pen"."""
    orig = LP.page_strokes, LP.temporal_groups
    LP.page_strokes = lambda page: strokes
    if not (ov or {}).get('mode') == 'pen': LP.temporal_groups = band_groups
    try:
        return LP.segment_page({}, ov)
    finally:
        LP.page_strokes, LP.temporal_groups = orig


def with_lp_paths(fn):
    """Run a line_pairs command against the Samsung folders."""
    saved = (LP.WORK, LP.OUT, LP.all_segments, LP.ROOT)
    LP.WORK, LP.OUT, LP.all_segments = WORK, OUT, all_segments
    try:
        return fn()
    finally:
        LP.WORK, LP.OUT, LP.all_segments, LP.ROOT = saved


def cmd_build():
    """Write lines-samsung/pair-*.json/.png and review-samsung.html. line_pairs writes its page to
    LP.ROOT/review.html, so point LP.ROOT at a scratch folder and move the page; the QM
    review.html and lines/ are never touched."""
    import tempfile
    with tempfile.TemporaryDirectory() as tmp:
        def run():
            LP.ROOT = tmp
            LP.cmd_build()
        with_lp_paths(run)
        page = open(os.path.join(tmp, 'review.html'), encoding='utf-8').read()
    page = (page.replace('src="lines/pair-', 'src="lines-samsung/pair-')
                .replace("'linepairs-marks-v2'", "'linepairs-samsung-marks-v1'")
                .replace('<title>Line Pairs Review</title>', '<title>Samsung Line Pairs Review</title>'))
    open(os.path.join(ROOT, 'review-samsung.html'), 'w', encoding='utf-8').write(page)
    print('wrote', os.path.join(ROOT, 'review-samsung.html'))


if __name__ == '__main__':
    cmd = sys.argv[1] if len(sys.argv) > 1 else ''
    os.makedirs(WORK, exist_ok=True)
    if cmd == 'pick': cmd_pick(int(sys.argv[2]) if len(sys.argv) > 2 else 20)
    elif cmd == 'segment': with_lp_paths(lambda: LP.cmd_segment(sys.argv[2] if len(sys.argv) > 2 else None))
    elif cmd == 'sheets': with_lp_paths(lambda: LP.cmd_sheets(sys.argv[2] if len(sys.argv) > 2 else None))
    elif cmd == 'zoom': with_lp_paths(lambda: LP.cmd_zoom(sys.argv[2], *map(float, sys.argv[3:5])))
    elif cmd == 'list': with_lp_paths(lambda: LP.cmd_list(sys.argv[2]))
    elif cmd == 'build': cmd_build()
    else: print(__doc__)

#!/usr/bin/env python3
"""Line-level handwriting -> LaTeX training pairs from SciNotes note.json files.

Stages (all output under training-data/, which is gitignored):
  segment   split each page's ink into line segments -> work/segments.json + page overviews
  sheets    render the segments as numbered contact images for transcription
  build     join segments with labels.txt -> lines/pair-<id>.json/.png + review.html

Inputs: training-data/raw/<noteId>.json (pulled read-only from the tablet with
`adb exec-out run-as com.notedrop.app cat files/notes/<id>/note.json`).
Manual fixes live in training-data/work/overrides.json:
  {"<note>:<page>": {"merge": [[a, b, ...]], "split": {"a": [y, ...]}, "skip": {"a": "why"},
                     "hsplit": {"a": [x, ...]}}}
Segments are numbered by page after overrides are applied; labels.txt is keyed "<note>:<page>:<n>".
"""
import json, sys, os, math, html, hashlib
from PIL import Image, ImageDraw, ImageFont

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'training-data')
RAW, WORK, OUT = (os.path.join(ROOT, d) for d in ('raw', 'work', 'lines'))

NOTES = [  # (note id, short name, title, pages to use or None for all)
    ('00000000-0000-0000-0000-000000000001', 'qm', 'QM', None),
    ('00000000-0000-0000-0000-000000000002', 'ent', 'exercise — notes', None),
    ('00000000-0000-0000-0000-000000000003', 'u27', 'Untitled', [0]),
]
TRANSCRIBER = 'claude-opus-5-5 (line transcription from ink)'


def load(nid):
    return json.load(open(os.path.join(RAW, nid + '.json')))


def page_strokes(page):
    """Free ink plus table-cell ink moved to page units. Highlighter is ignored."""
    out = []
    for s in page['strokes']:
        if s['ink'] == 'HIGHLIGHTER': continue
        out.append(dict(id=s['id'], ink=s['ink'], w=s['width'], p=s['points'], cell=None))
    for t in page.get('tables', []):
        for ci in t.get('ink', []):
            s = ci['stroke']
            if s['ink'] == 'HIGHLIGHTER': continue
            ox = t['x'] + t['colEdges'][ci['col']] * t['w']
            oy = t['y'] + t['rowEdges'][ci['row']] * t['h']
            p = list(s['points'])
            for i in range(0, len(p), 3):
                p[i] += ox; p[i + 1] += oy
            out.append(dict(id=s['id'], ink=s['ink'], w=s['width'], p=p, cell=(t['id'], ci['row'], ci['col'])))
    for s in out:
        xs, ys = s['p'][0::3], s['p'][1::3]
        s['bb'] = (min(xs), min(ys), max(xs), max(ys))
    return out


def bbox(strokes):
    return (min(s['bb'][0] for s in strokes), min(s['bb'][1] for s in strokes),
            max(s['bb'][2] for s in strokes), max(s['bb'][3] for s in strokes))


def split_rows(strokes, sigma=3.0, ratio=0.3):
    """Cut the page into horizontal bands at valleys of the ink-density profile (ink length per
    unit of height, smoothed), then give each stroke to the band holding most of its height.
    Superscripts, fraction bars and denominators stay with their line because a band ends only
    where ink density drops well below that of the lines on both sides."""
    import numpy as np
    y0 = int(min(s['bb'][1] for s in strokes)) - 10; y1 = int(max(s['bb'][3] for s in strokes)) + 10
    prof = np.zeros(y1 - y0 + 1)
    for s in strokes:
        p = s['p']
        for i in range(0, len(p) - 3, 3):
            ya, yb = p[i + 1], p[i + 4]
            L = math.hypot(p[i + 3] - p[i], yb - ya)
            lo, hi = sorted((ya, yb))
            a, b = int(lo) - y0, int(hi) - y0
            if a == b: prof[a] += L
            else: prof[a:b + 1] += L / (b - a + 1)
    k = np.exp(-0.5 * (np.arange(-12, 13) / sigma) ** 2); k /= k.sum()
    sm = np.convolve(prof, k, mode='same')
    peaks = [i for i in range(1, len(sm) - 1) if sm[i] >= sm[i - 1] and sm[i] > sm[i + 1] and sm[i] > 0.05 * sm.max()]
    # merge peaks closer than 14 units (keep higher)
    pk = []
    for i in peaks:
        if pk and i - pk[-1] < 14:
            if sm[i] > sm[pk[-1]]: pk[-1] = i
        else: pk.append(i)
    cuts = []
    last = pk[0] if pk else 0
    for i in pk[1:]:
        j = last + int(np.argmin(sm[last:i + 1]))
        if sm[j] < ratio * min(sm[last], sm[i]):
            cuts.append(j + y0); last = i
        elif sm[i] > sm[last]: last = i
    bands = [-1e9] + cuts + [1e9]
    rows = [[] for _ in range(len(bands) - 1)]
    for s in strokes:
        best, bo = 0, -1e9
        for r in range(len(bands) - 1):
            o = min(bands[r + 1], s['bb'][3]) - max(bands[r], s['bb'][1])
            if o > bo: best, bo = r, o
        rows[best].append(s)
    return [r for r in rows if r]


def hsplit_row(row, xgap=110.0):
    """Split a row where the ink leaves a wide horizontal gap (side remarks, separate columns)."""
    row = sorted(row, key=lambda s: s['bb'][0])
    parts, right = [], None
    for s in row:
        if parts and s['bb'][0] - right <= xgap:
            parts[-1].append(s); right = max(right, s['bb'][2])
        else:
            parts.append([s]); right = s['bb'][2]
    return parts


def segment_page(page, ov):
    """Segments of one page: table cells, then free ink. overrides (per page) may give
    rects [[x0,y0,x1,y1],...] that each claim the strokes centred inside them as one segment,
    cuts [y,...] that replace the automatic line bands (strokes go by centre y), and
    nohsplit to keep wide gaps inside a line together."""
    ov = ov or {}
    strokes = page_strokes(page)
    cells, free, segs = {}, [], []
    for s in strokes:
        if s['cell']: cells.setdefault(s['cell'], []).append(s)
        else: free.append(s)
    cen = lambda s: ((s['bb'][0] + s['bb'][2]) / 2, (s['bb'][1] + s['bb'][3]) / 2)
    for r in ov.get('rects', []):
        got = [s for s in free if r[0] <= cen(s)[0] <= r[2] and r[1] <= cen(s)[1] <= r[3]]
        free = [s for s in free if s not in got]
        if got: segs.append(dict(strokes=got, kind='line'))
    if free:
        if 'cuts' in ov:
            cuts = sorted(ov['cuts']); rows = [[] for _ in range(len(cuts) + 1)]
            for s in free: rows[sum(cen(s)[1] > c for c in cuts)].append(s)
            rows = [r for r in rows if r]
        else:
            rows = temporal_groups(free, ov.get('jump', 70))
        for row in rows:
            segs.append(dict(strokes=row, kind='line'))
    for key in sorted(cells, key=lambda k: (k[1], k[2])):
        segs.append(dict(strokes=drop_rule_dashes(cells[key]), kind='cell', cell=list(key)))
    segs.sort(key=lambda g: (round(bbox(g['strokes'])[1] / 8), bbox(g['strokes'])[0]))
    def at(pt):  # nearest segment box to the point; the smallest one when several hold it
        def key(g):
            x0, y0, x1, y1 = bbox(g['strokes'])
            d = math.hypot(max(x0 - pt[0], 0, pt[0] - x1), max(y0 - pt[1], 0, pt[1] - y1))
            return (round(d), (x1 - x0) * (y1 - y0))
        c = min((g for g in segs if not g.get('gone')), key=key)
        if key(c)[0] > 15: raise SystemExit(f'join point {pt} hits no segment')
        return c
    for pts in ov.get('join', []):  # [[x,y],[x,y],...]: merge the segments at these points
        gs = [at(p) for p in pts]
        for g in gs[1:]:
            if g is not gs[0] and not g.get('gone'):
                gs[0]['strokes'] = gs[0]['strokes'] + g['strokes']; g['gone'] = True
    for grp in ov.get('merge', []):  # by number after sorting
        for i in grp[1:]:
            segs[grp[0]]['strokes'] = segs[grp[0]]['strokes'] + segs[i]['strokes']; segs[i]['gone'] = True
    segs = [g for g in segs if not g.get('gone')]
    segs.sort(key=lambda g: (round(bbox(g['strokes'])[1] / 8), bbox(g['strokes'])[0]))
    return segs


def drop_rule_dashes(strokes):
    """Table cells keep bits of the hand-drawn row rules (short flat dashes under the writing);
    drop strokes that are flat and lie below the rest of the cell's ink. A cell of dashes only
    is kept as is (and labelled as a skip)."""
    flat = lambda s: s['bb'][3] - s['bb'][1] <= 5 and s['bb'][2] - s['bb'][0] <= 45
    body = [s for s in strokes if not flat(s)]
    if not body: return strokes
    bottom = max(s['bb'][3] for s in body)
    keep = [s for s in strokes if not (flat(s) and (s['bb'][1] + s['bb'][3]) / 2 > bottom + 3)]
    return keep


def temporal_groups(strokes, jump=70):
    """Strokes are stored in writing order. A line ends where the pen jumps: back to the left and
    down (a new line), or anywhere farther than [jump] page units from the previous stroke.
    Superscripts, fraction parts and dots written in passing stay with their line."""
    groups = []
    prev = None
    for s in strokes:
        new = prev is None
        if prev is not None:
            g = groups[-1]
            gx = max(0, max(prev['bb'][0], s['bb'][0]) - min(prev['bb'][2], s['bb'][2]))
            gy = max(0, max(prev['bb'][1], s['bb'][1]) - min(prev['bb'][3], s['bb'][3]))
            cys = sorted((t['bb'][1] + t['bb'][3]) / 2 for t in g)
            med = cys[len(cys) // 2]
            cy = (s['bb'][1] + s['bb'][3]) / 2
            back = s['bb'][0] < prev['bb'][0] - 120 and cy > med + 12
            new = back or math.hypot(gx, gy) > jump
        if new: groups.append([s])
        else: groups[-1].append(s)
        prev = s
    return groups



def render(strokes, scale=2.0, pad=8, box=None):
    x0, y0, x1, y1 = box or bbox(strokes)
    x0 -= pad; y0 -= pad; x1 += pad; y1 += pad
    W, H = max(1, int((x1 - x0) * scale)), max(1, int((y1 - y0) * scale))
    im = Image.new('L', (W, H), 255)
    d = ImageDraw.Draw(im)
    for s in strokes:
        p = s['p']
        pts = [((p[i] - x0) * scale, (p[i + 1] - y0) * scale) for i in range(0, len(p), 3)]
        lw = max(1, int(round(s['w'] * scale * 0.8)))
        if len(pts) == 1: pts = pts * 2
        d.line(pts, fill=0, width=lw, joint='curve')
        r = lw / 2
        for (x, y) in (pts[0], pts[-1]):
            d.ellipse((x - r, y - r, x + r, y + r), fill=0)
    return im


def font(sz):
    for f in ('/System/Library/Fonts/Supplemental/Arial.ttf', '/System/Library/Fonts/Helvetica.ttc'):
        if os.path.exists(f): return ImageFont.truetype(f, sz)
    return ImageFont.load_default()


def all_segments():
    ovs = json.load(open(os.path.join(WORK, 'overrides.json'))) if os.path.exists(os.path.join(WORK, 'overrides.json')) else {}
    res = []
    for nid, short, title, pages in NOTES:
        d = load(nid)
        for pi, page in enumerate(d['pages']):
            if pages is not None and pi not in pages: continue
            if page.get('contents'): continue
            segs = segment_page(page, ovs.get(f'{short}:{pi}'))
            for n, g in enumerate(segs):
                res.append(dict(note=nid, short=short, title=title, page=pi, n=n, key=f'{short}:{pi}:{n}', **g))
    return res


def cmd_segment(only=None):
    os.makedirs(os.path.join(WORK, 'pages'), exist_ok=True)
    segs = all_segments()
    byp = {}
    for g in segs: byp.setdefault((g['short'], g['page']), []).append(g)
    f, fs = font(20), font(13)
    for (short, pi), gs in byp.items():
        if only and f'{short}:{pi}' != only: continue
        allst = [s for g in gs for s in g['strokes']]
        top = int(min(s['bb'][1] for s in allst)) // 20 * 20 - 10
        bot = int(max(s['bb'][3] for s in allst)) + 15
        S = 1.5
        im = render(allst, scale=S, pad=0, box=(-40, top, 1000, bot)).convert('RGB')
        d = ImageDraw.Draw(im)
        X = lambda x: (x + 40) * S; Y = lambda y: (y - top) * S
        for y in range(top // 10 * 10, bot, 10):
            if y < top: continue
            d.line([(0, Y(y)), (12 if y % 20 else 30, Y(y))], fill=(0, 150, 0))
            if y % 20 == 0: d.text((0, Y(y) + 1), str(y), fill=(0, 150, 0), font=fs)
        for x in range(0, 1001, 50):
            d.line([(X(x), 0), (X(x), 8)], fill=(0, 150, 0))
            if x % 100 == 0: d.text((X(x) + 2, 0), str(x), fill=(0, 150, 0), font=fs)
        for g in gs:
            x0, y0, x1, y1 = bbox(g['strokes'])
            c = (210, 0, 0) if g['n'] % 2 == 0 else (0, 90, 220)
            d.rectangle([X(x0) - 2, Y(y0) - 2, X(x1) + 2, Y(y1) + 2], outline=c, width=2)
            d.text((X(x1) + 4, Y(y0) - 2), str(g['n']), fill=c, font=f)
        h = im.height; n = max(1, math.ceil(h / 1100))
        for i in range(n):
            im.crop((0, i * h // n, im.width, min(h, (i + 1) * h // n + 30))).save(
                os.path.join(WORK, 'pages', f'{short}-p{pi:02d}-{i}.png'))
        print(short, pi, len(gs), 'segments', n, 'parts')
    print('total', len(segs))


def cmd_sheets(only=None):
    """Contact images: each segment big with its key, ~8 per image, for reading."""
    os.makedirs(os.path.join(WORK, 'sheets'), exist_ok=True)
    segs = [g for g in all_segments() if not g.get('skip')]
    if only: segs = [g for g in segs if g['key'].startswith(only)]
    f = font(26)
    batch, n = [], 0
    def flush():
        nonlocal batch, n
        if not batch: return
        W = max(min(im.width, 1500) for _, im in batch) + 20
        H = sum(min(im.height, 600) + 50 for _, im in batch)
        sh = Image.new('RGB', (W, H), 'white'); d = ImageDraw.Draw(sh); y = 0
        for key, im in batch:
            d.text((10, y + 8), key, fill=(200, 0, 0), font=f)
            im.thumbnail((1500, 600))
            sh.paste(im, (10, y + 45)); y += im.height + 50
        sh.save(os.path.join(WORK, 'sheets', f'{batch[0][0].replace(":", "_")}.png')); n += 1
        batch = []
    cur = None
    for g in segs:
        pg = (g['short'], g['page'])
        if cur and (pg != cur or len(batch) >= 12 or sum(min(i.height, 600) + 50 for _, i in batch) > 1500): flush()
        cur = pg
        batch.append((g['key'], render(g['strokes'], scale=1.6)))
    flush()
    print(n, 'sheets')


def load_labels():
    """labels.txt: one 'key<TAB>label[<TAB>remark]' per line; '#' comments; 'SKIP: why' marks a skip."""
    out = {}
    for ln in open(os.path.join(WORK, 'labels.txt'), encoding='utf-8'):
        ln = ln.rstrip('\n')
        if not ln.strip() or ln.startswith('#'): continue
        key, lab, *rest = ln.split('\t')
        if key in out: raise SystemExit('duplicate label ' + key)
        if lab.startswith('SKIP:'): out[key] = {'skip': lab[5:].strip()}
        else: out[key] = {'latex': lab, 'note': rest[0]} if rest else lab
    return out


def cmd_build():
    labels = load_labels()
    corr = {}
    cp = os.path.join(WORK, 'corrections.txt')
    if os.path.exists(cp):
        for ln in open(cp, encoding='utf-8'):
            if ln.strip() and not ln.startswith('#'):
                k, v = ln.rstrip('\n').split('\t', 1); corr[k] = v
    os.makedirs(OUT, exist_ok=True)
    for f in os.listdir(OUT):
        if f.startswith('pair-'): os.remove(os.path.join(OUT, f))
    rows, skipped, missing = [], [], []
    saved = 1796601600000  # 2026-12-06 fixed stamp so rebuilds are reproducible
    for g in all_segments():
        lab = labels.get(g['key'])
        if g.get('skip') or (isinstance(lab, dict) and lab.get('skip')):
            skipped.append((g['key'], g.get('skip') or lab['skip'])); continue
        if lab is None: missing.append(g['key']); continue
        mine = lab if isinstance(lab, str) else lab['latex']
        latex = corr.get(g['key'], mine)
        note = lab.get('note') if isinstance(lab, dict) else None
        ids = sorted(s['id'] for s in g['strokes'])
        key = int(hashlib.sha1((g['note'] + ':' + ','.join(map(str, ids))).encode()).hexdigest()[:13], 16)
        im = render(g['strokes'], scale=2.0)
        im.save(os.path.join(OUT, f'pair-{key}.png'))
        x0, y0, x1, y1 = bbox(g['strokes'])
        obj = {
            'version': 1, 'id': key, 'saved': saved, 'note': g['note'], 'page': g['page'],
            'scope': 'line', 'image': {'file': f'pair-{key}.png', 'w': im.width, 'h': im.height},
            'model': TRANSCRIBER, 'claude': mine, 'latex': latex, 'corrected': g['key'] in corr,
            'source': {'note': g['title'], 'page': g['page'], 'segment': g['n'], 'key': g['key'],
                       'kind': g['kind'], 'bbox': [round(v, 1) for v in (x0, y0, x1, y1)]},
            'strokes': [{'ink': s['ink'].lower(), 'w': round(s['w'], 1),
                         'p': [round(v, 2) if i % 3 == 2 else round(v, 1) for i, v in enumerate(s['p'])]}
                        for s in sorted(g['strokes'], key=lambda s: s['id'])],
        }
        if g.get('cell'): obj['source']['cell'] = {'table': g['cell'][0], 'row': g['cell'][1], 'col': g['cell'][2]}
        if note: obj['source']['remark'] = note
        json.dump(obj, open(os.path.join(OUT, f'pair-{key}.json'), 'w'), ensure_ascii=False)
        rows.append((g, key, latex, note))
    write_review(rows, skipped)
    print(len(rows), 'pairs;', len(skipped), 'skipped;', len(missing), 'unlabelled', missing[:20])
    counts = {}
    for g, *_ in rows: counts[g['title']] = counts.get(g['title'], 0) + 1
    print(counts)
    json.dump({'pairs': counts, 'skipped': skipped, 'missing': missing}, open(os.path.join(WORK, 'summary.json'), 'w'), indent=1, ensure_ascii=False)


def write_review(rows, skipped):
    """Rows listed in work/uncertainty.txt come first, in that order (most likely wrong first)."""
    order = []
    up = os.path.join(WORK, 'uncertainty.txt')
    if os.path.exists(up):
        order = [l.strip() for l in open(up) if l.strip() and not l.startswith('#')]
    rank = {k: i for i, k in enumerate(order)}
    rows = sorted(rows, key=lambda r: rank.get(r[0]['key'], len(order)))  # stable: the rest keep page order
    flagged = sum(r[0]['key'] in rank for r in rows)
    items = []
    for i, (g, key, latex, note) in enumerate(rows, 1):
        if i == flagged + 1 and flagged:
            items.append(f'<h3 class="sep">Rest, in page order (no particular doubt)</h3>')
        items.append(f'''<div class="row{' flag' if g['key'] in rank else ''}" id="r{i}" data-key="{g['key']}">
<div class="num"><label><input type="checkbox" class="bad" data-n="{i}"> {i}</label><small>{html.escape(g['title'][:12])} p{g['page']} · {g['n']}{' · cell' if g['kind']=='cell' else ''}</small></div>
<div class="ink"><img loading="lazy" src="lines/pair-{key}.png"></div>
<div class="tex"><div class="k" data-tex="{html.escape(latex)}"></div><code>{html.escape(latex)}</code>{f'<em>{html.escape(note)}</em>' if note else ''}
<input class="fix" placeholder="correct LaTeX (leave empty if fine)" data-n="{i}"></div></div>''')
    sk = ''.join(f'<li>{html.escape(k)}: {html.escape(w)}</li>' for k, w in skipped)
    page = f'''<!DOCTYPE html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Line Pairs Review</title>
<link rel="stylesheet" href="https://cdn.jsdelivr.net/npm/katex@0.16.11/dist/katex.min.css">
<script src="https://cdn.jsdelivr.net/npm/katex@0.16.11/dist/katex.min.js"></script>
<style>
:root{{--bg:#fafaf8;--fg:#1d1d1b;--mut:#777;--line:#e2e0da;--bad:#fde8e6}}
@media (prefers-color-scheme: dark){{:root:not([data-theme="light"]){{--bg:#1b1b1a;--fg:#ecebe7;--mut:#999;--line:#333;--bad:#4a2522}}}}
body{{background:var(--bg);color:var(--fg);font:14px -apple-system,system-ui,sans-serif;margin:0;padding:16px}}
header{{position:sticky;top:0;background:var(--bg);padding:8px 0;border-bottom:1px solid var(--line);z-index:2}}
.row{{display:grid;grid-template-columns:90px minmax(0,1fr) minmax(0,1fr);gap:14px;padding:10px 0;border-bottom:1px solid var(--line);align-items:center}}
h3.sep{{margin:24px 0 4px;color:var(--mut)}}
.row.flag .num{{border-left:3px solid #d08a00;padding-left:6px}}
.row.isbad{{background:var(--bad)}}
.num small{{display:block;color:var(--mut);font-size:11px}}
.ink img{{max-width:100%;max-height:170px;background:#fff;border-radius:4px}}
.k{{font-size:17px;overflow-x:auto}} code{{display:block;color:var(--mut);font-size:11px;margin-top:4px;word-break:break-all}}
em{{display:block;color:#b36b00;font-size:12px}}
.fix{{width:100%;margin-top:6px;font:12px ui-monospace,monospace;padding:4px;box-sizing:border-box}}
textarea{{width:100%;height:120px;font:12px ui-monospace,monospace}}
@media (max-width:700px){{.row{{grid-template-columns:1fr}}}}
</style></head><body>
<header><b>{len(rows)} line pairs</b> — the first {flagged} are sorted most-uncertain first; tick wrong ones or type the right LaTeX, then copy the list below and paste it back to Claude.
<button onclick="exp()">Export marks</button></header>
{''.join(items)}
<h3>Skipped ({len(skipped)})</h3><ul>{sk}</ul>
<h3>Marks</h3><textarea id="out" readonly></textarea>
<script>
const M={{"\\\\ket":"\\\\left|#1\\\\right\\\\rangle","\\\\bra":"\\\\left\\\\langle#1\\\\right|","\\\\textcircled":"\\\\text{{(}}#1\\\\text{{)}}"}};
document.querySelectorAll('.k').forEach(e=>{{try{{katex.render('\\\\text{{'+e.dataset.tex+'}}',e,{{throwOnError:true,macros:M}})}}catch(x){{e.textContent='(render error) '+x.message;e.style.color='#c33'}}}});
const S='linepairs-marks-v2';let m={{}};try{{m=JSON.parse(localStorage.getItem(S)||'{{}}')}}catch(e){{}}
function save(){{try{{localStorage.setItem(S,JSON.stringify(m))}}catch(e){{}};exp()}}
document.querySelectorAll('.bad').forEach(c=>{{const n=c.dataset.n;c.checked=!!(m[n]&&m[n].bad);c.closest('.row').classList.toggle('isbad',c.checked);c.onchange=()=>{{m[n]=Object.assign(m[n]||{{}},{{bad:c.checked}});c.closest('.row').classList.toggle('isbad',c.checked);save()}}}});
document.querySelectorAll('.fix').forEach(c=>{{const n=c.dataset.n;c.value=(m[n]&&m[n].fix)||'';c.oninput=()=>{{m[n]=Object.assign(m[n]||{{}},{{fix:c.value}});save()}}}});
function exp(){{const o=[];for(const n of Object.keys(m).sort((a,b)=>a-b)){{const r=document.getElementById('r'+n);if(!r)continue;if(m[n].bad||m[n].fix)o.push(n+' ['+r.dataset.key+']'+(m[n].fix?': '+m[n].fix:': wrong'))}}document.getElementById('out').value=o.join('\\n')}}
exp();
</script></body></html>'''
    open(os.path.join(ROOT, 'review.html'), 'w').write(page)


def cmd_zoom(key, frac0=0.0, frac1=1.0):
    """One segment, big, optionally only a horizontal slice (fractions of its width)."""
    g = [g for g in all_segments() if g['key'] == key][0]
    x0, y0, x1, y1 = bbox(g['strokes'])
    w = x1 - x0
    render(g['strokes'], scale=4, box=(x0 + w * frac0, y0, x0 + w * frac1, y1)).save(os.path.join(WORK, 'zoom.png'))


def cmd_list(only):
    for g in all_segments():
        if g['key'].startswith(only + ':'):
            print(g['key'], [round(v) for v in bbox(g['strokes'])], len(g['strokes']))


if __name__ == '__main__':
    {'segment': lambda: cmd_segment(sys.argv[2] if len(sys.argv) > 2 else None), 'sheets': lambda: cmd_sheets(sys.argv[2] if len(sys.argv) > 2 else None),
     'build': cmd_build, 'list': lambda: cmd_list(sys.argv[2]),
     'zoom': lambda: cmd_zoom(sys.argv[2], *map(float, sys.argv[3:5]))}[sys.argv[1]]()

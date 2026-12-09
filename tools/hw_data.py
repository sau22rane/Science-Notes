#!/usr/bin/env python3
"""Data prep for the stroke -> LaTeX line model (numpy only).

  python3 tools/hw_data.py split      fixed page-level train/val/test split -> dataset/manifest.json
  python3 tools/hw_data.py prep       normalised stroke sequences + tokenizer -> dataset/{train,val,test}.npz, vocab.json
  python3 tools/hw_data.py baseline   trivial baselines on val/test (CER, exact match)
  python3 tools/hw_data.py preview    picture of normalised + augmented samples -> dataset/augment-preview.png

Pairs come from training-data/lines/pair-*.json (TrainingData format, points in page units).
The split is by page (note + page), never by line, so neighbouring lines of one page can't leak
across splits. Once manifest.json exists, `split` refuses to change it unless --force is given.
"""
import glob, json, math, os, random, re, sys
import numpy as np

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'training-data')
LINES = os.path.join(ROOT, 'lines')
OUT = os.path.join(ROOT, 'dataset')
SEED = 20261206
FRACS = {'test': 0.15, 'val': 0.15}
STEP = 0.04          # resampling distance, in units of line height
SPECIALS = ['<pad>', '<bos>', '<eos>', '<unk>']


LINES_SAMSUNG = os.path.join(ROOT, 'lines-samsung')


def load_pairs():
    out = []
    for f in sorted(glob.glob(os.path.join(LINES, 'pair-*.json'))) + sorted(glob.glob(os.path.join(LINES_SAMSUNG, 'pair-*.json'))):
        o = json.load(open(f))
        out.append(o)
    return out


def page_of(o):
    return f"{o['note']}:{o['page']}"


# ---------------------------------------------------------------- split
def cmd_split(force=False):
    path = os.path.join(OUT, 'manifest.json')
    if os.path.exists(path) and not force:
        sys.exit('manifest.json exists; the split is fixed. Use --force to redo it.')
    pairs = load_pairs()
    pages = {}
    for o in pairs:
        pages.setdefault(page_of(o), []).append(o)
    order = sorted(pages)
    random.Random(SEED).shuffle(order)
    n = len(pairs); split_of = {}; i = 0
    for name, frac in FRACS.items():
        got = 0
        while i < len(order) and got < frac * n:
            split_of[order[i]] = name; got += len(pages[order[i]]); i += 1
    for p in order[i:]:
        split_of[p] = 'train'
    titles = {page_of(o): o['source']['note'] for o in pairs}
    man = {'seed': SEED, 'by': 'page',
           'pages': {p: {'split': split_of[p], 'title': titles[p], 'lines': len(pages[p])} for p in sorted(pages)},
           'pairs': sorted(({'id': o['id'], 'key': o['source']['key'], 'page': page_of(o),
                             'split': split_of[page_of(o)]} for o in pairs), key=lambda r: r['key'])}
    os.makedirs(OUT, exist_ok=True)
    json.dump(man, open(path, 'w'), indent=1, ensure_ascii=False)
    for s in ('train', 'val', 'test'):
        ps = [f"{titles[p][:10]} p{p.split(':')[1]} ({len(pages[p])})" for p in sorted(pages) if split_of[p] == s]
        print(f"{s:5} {sum(len(pages[p]) for p in pages if split_of[p] == s):4} lines  " + ', '.join(ps))


def manifest():
    return json.load(open(os.path.join(OUT, 'manifest.json')))


def cmd_split_add():
    """Give pages that aren't in manifest.json yet (e.g. new Samsung pages) a page-level split,
    15% test / 15% val by line count per notebook, seeded. Existing assignments never change."""
    path = os.path.join(OUT, 'manifest.json'); man = manifest()
    known = {r['id'] for r in man['pairs']}
    new = [o for o in load_pairs() if o['id'] not in known]
    pages = {}
    for o in new: pages.setdefault(page_of(o), []).append(o)
    by_note = {}
    for p in sorted(pages): by_note.setdefault(p.rsplit(':', 1)[0], []).append(p)
    split_of = {}
    for note, ps in sorted(by_note.items()):
        random.Random(f'{SEED}:{note}').shuffle(ps)
        n = sum(len(pages[p]) for p in ps); i = 0
        for name, frac in FRACS.items():
            got = 0
            while i < len(ps) - 1 and got < frac * n:
                split_of[ps[i]] = name; got += len(pages[ps[i]]); i += 1
        for p in ps[i:]: split_of[p] = 'train'
    for p, os_ in pages.items():
        man['pages'][p] = {'split': split_of[p], 'title': os_[0]['source']['note'], 'lines': len(os_)}
    man['pairs'] += [{'id': o['id'], 'key': o['source']['key'], 'page': page_of(o), 'split': split_of[page_of(o)]} for o in new]
    man['pairs'].sort(key=lambda r: r['key'])
    json.dump(man, open(path, 'w'), indent=1, ensure_ascii=False)
    for s in ('train', 'val', 'test'):
        print(s, sum(len(pages[p]) for p in pages if split_of[p] == s), 'new lines,', sum(split_of[p] == s for p in pages), 'pages')


# ---------------------------------------------------------------- strokes
def line_strokes(o):
    """List of (N,2) float arrays in page units, in writing order."""
    out = []
    for s in o['strokes']:
        p = np.asarray(s['p'], dtype=np.float64).reshape(-1, 3)[:, :2]
        if len(p): out.append(p)
    return out


def normalise(strokes):
    """Per-line: baseline/height from robust y-quantiles, so the core text band spans ~[0,1].
    Returns strokes in height units with x starting at 0 and the core band's bottom at y=0
    (y grows downward, as on the page)."""
    pts = np.concatenate(strokes)
    lo, hi = np.quantile(pts[:, 1], [0.10, 0.90])
    h = max(hi - lo, 1.0)
    x0 = pts[:, 0].min()
    return [np.stack([(s[:, 0] - x0) / h, (s[:, 1] - hi) / h], 1) for s in strokes]


def resample(s, step=STEP):
    """Equal arc-length resampling of one stroke; dots keep one point."""
    if len(s) < 2:
        return s[:1].copy()
    seg = np.linalg.norm(np.diff(s, axis=0), axis=1)
    L = np.concatenate([[0], np.cumsum(seg)])
    if L[-1] < step:
        return s[[0, -1]] if L[-1] > 1e-6 else s[:1].copy()
    t = np.arange(0, L[-1], step)
    if L[-1] - t[-1] > step * 0.3:
        t = np.append(t, L[-1])
    return np.stack([np.interp(t, L, s[:, 0]), np.interp(t, L, s[:, 1])], 1)


def to_sequence(strokes):
    """(T,3) float32: dx, dy, pen_up. pen_up=1 on the last point of each stroke; the
    following point's dx,dy is the jump to the next stroke."""
    rows, prev = [], None
    for s in strokes:
        for j, q in enumerate(s):
            d = q - prev if prev is not None else np.zeros(2)
            rows.append((d[0], d[1], 1.0 if j == len(s) - 1 else 0.0))
            prev = q
    return np.asarray(rows, dtype=np.float32)


def augment(strokes, rng):
    """Train-only geometric augmentation on normalised strokes: small rotation, anisotropic
    scale, slant (shear) and per-point jitter. Apply before resampling."""
    a = math.radians(rng.uniform(-3, 3))
    sx, sy = rng.uniform(0.9, 1.1), rng.uniform(0.9, 1.1)
    sh = rng.uniform(-0.15, 0.15)
    M = np.array([[math.cos(a), -math.sin(a)], [math.sin(a), math.cos(a)]]) @ np.array([[sx, sh], [0, sy]])
    out = []
    for s in strokes:
        t = s @ M.T
        t = t + rng.normal(0, 0.008, t.shape)
        out.append(t)
    return out


def featurise(o, rng=None):
    st = normalise(line_strokes(o))
    if rng is not None:
        st = augment(st, rng)
    return to_sequence([resample(s) for s in st])


# ---------------------------------------------------------------- tokenizer
TOK = re.compile(r'\\[A-Za-z]+\*?|\\.|\s+|.', re.S)


def tokenize(latex):
    """LaTeX -> tokens. Commands (\\frac, \\ket), escaped symbols (\\{, \\&, \\,), single
    characters; any run of whitespace becomes one ' ' token (spaces matter in text mode)."""
    return [' ' if t.isspace() else t for t in TOK.findall(latex.strip())]


def detokenize(toks):
    return ''.join(toks)  # spaces are their own tokens, so joining is exact


def canonical(latex):
    """Drop spaces inside $...$ (they don't change the rendered maths), keeping one where a
    control word is followed by a letter (\\cdot x). Text-mode spaces are kept, collapsed."""
    out, math = [], False
    toks = tokenize(latex)
    for i, t in enumerate(toks):
        if t == '$': math = not math
        if t == ' ' and math:
            prev = out[-1] if out else ''
            nxt = next((u for u in toks[i + 1:] if u != ' '), '')
            if re.match(r'\\[A-Za-z]+$', prev) and re.match(r'[A-Za-z]', nxt):
                out.append(' ')
            continue
        out.append(t)
    return ''.join(out).strip()


# ---------------------------------------------------------------- prep
def cmd_prep():
    man = manifest()
    split = {r['id']: r['split'] for r in man['pairs']}
    pairs = load_pairs()
    from collections import Counter
    cnt = Counter()
    for o in pairs:
        if split[o['id']] == 'train':
            cnt.update(tokenize(o['latex']))
    vocab = SPECIALS + sorted(cnt, key=lambda t: (-cnt[t], t))
    idx = {t: i for i, t in enumerate(vocab)}
    json.dump({'tokens': vocab, 'counts': {t: cnt[t] for t in vocab[len(SPECIALS):]}},
              open(os.path.join(OUT, 'vocab.json'), 'w'), indent=0, ensure_ascii=False)
    stats = {}
    for s in ('train', 'val', 'test'):
        xs, ys, ids, keys, unk = [], [], [], [], 0
        for o in pairs:
            if split[o['id']] != s: continue
            toks = tokenize(o['latex'])
            assert ''.join(toks).replace(' ', '') == o['latex'].strip().replace(' ', ''), o['latex']
            y = [idx.get(t, idx['<unk>']) for t in toks]
            unk += sum(v == idx['<unk>'] for v in y)
            xs.append(featurise(o)); ys.append(np.asarray(y, np.int32)); ids.append(o['id']); keys.append(o['source']['key'])
        np.savez_compressed(os.path.join(OUT, f'{s}.npz'),
                            x=np.array(xs, dtype=object), y=np.array(ys, dtype=object),
                            id=np.array(ids, dtype=np.int64), key=np.array(keys))
        L = [len(x) for x in xs]; T = [len(y) for y in ys]
        stats[s] = dict(lines=len(xs), points_median=int(np.median(L)), points_max=int(max(L)),
                        tokens_median=int(np.median(T)), tokens_max=int(max(T)), unk_tokens=int(unk))
        print(s, stats[s])
    print('vocab', len(vocab), '(train only, plus', len(SPECIALS), 'specials)')
    json.dump(stats, open(os.path.join(OUT, 'stats.json'), 'w'), indent=1)


# ---------------------------------------------------------------- metrics + baseline
def edit_distance(a, b):
    prev = list(range(len(b) + 1))
    for i, ca in enumerate(a, 1):
        cur = [i]
        for j, cb in enumerate(b, 1):
            cur.append(min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (ca != cb)))
        prev = cur
    return prev[-1]


def scores(preds, refs):
    """CER = total char edit distance / total reference chars (LaTeX source characters,
    whitespace collapsed); exact = share of lines matching exactly."""
    norm = lambda s: re.sub(r'\s+', ' ', s.strip())
    e = sum(edit_distance(norm(p), norm(r)) for p, r in zip(preds, refs))
    n = sum(len(norm(r)) for r in refs)
    ex = sum(norm(p) == norm(r) for p, r in zip(preds, refs))
    return {'cer': round(e / n, 4), 'exact': round(ex / len(refs), 4), 'lines': len(refs)}


def cmd_baseline():
    man = manifest()
    split = {r['id']: r['split'] for r in man['pairs']}
    pairs = load_pairs()
    by = {s: [o for o in pairs if split[o['id']] == s] for s in ('train', 'val', 'test')}
    from collections import Counter
    common = Counter(canonical(o['latex']) for o in by['train']).most_common(1)[0][0]
    # nearest train line by length of the ink sequence (a 'shape-only' baseline)
    tr = [(len(featurise(o)), canonical(o['latex'])) for o in by['train']]
    res = {}
    for s in ('val', 'test'):
        refs = [canonical(o['latex']) for o in by[s]]
        res[s] = {
            'empty': scores([''] * len(refs), refs),
            'most_common_train_label': dict(scores([common] * len(refs), refs), label=common),
            'nearest_train_by_ink_length': scores(
                [min(tr, key=lambda t: abs(t[0] - len(featurise(o))))[1] for o in by[s]], refs),
        }
        for k, v in res[s].items(): print(s, k, {a: b for a, b in v.items() if a != 'label'})
    json.dump(res, open(os.path.join(OUT, 'baseline.json'), 'w'), indent=1, ensure_ascii=False)


def cmd_preview():
    from PIL import Image, ImageDraw
    man = manifest(); split = {r['id']: r['split'] for r in man['pairs']}
    pairs = [o for o in load_pairs() if split[o['id']] == 'train']
    rng = np.random.default_rng(0); pick = [pairs[i] for i in rng.choice(len(pairs), 4, replace=False)]
    S, rows = 40, []
    for o in pick:
        for k in range(4):
            st = normalise(line_strokes(o))
            if k: st = augment(st, rng)
            st = [resample(s) for s in st]
            pts = np.concatenate(st); x0, y0 = pts.min(0); x1, y1 = pts.max(0)
            im = Image.new('L', (int((x1 - x0) * S) + 20, int((y1 - y0) * S) + 20), 255); d = ImageDraw.Draw(im)
            for s in st:
                q = [((x - x0) * S + 10, (y - y0) * S + 10) for x, y in s]
                if len(q) > 1: d.line(q, fill=0, width=2)
                else: d.point(q, fill=0)
            rows.append(im)
    W = min(max(r.width for r in rows), 1600); H = sum(r.height + 6 for r in rows)
    out = Image.new('L', (W, H), 255); y = 0
    for r in rows: out.paste(r, (0, y)); y += r.height + 6
    out.save(os.path.join(OUT, 'augment-preview.png')); print('ok', out.size)


if __name__ == '__main__':
    cmd, *a = sys.argv[1:] or ['help']
    if cmd == 'split': cmd_split('--force' in a)
    elif cmd == 'split-add': cmd_split_add()
    elif cmd == 'prep': cmd_prep()
    elif cmd == 'baseline': cmd_baseline()
    elif cmd == 'preview': cmd_preview()
    else: print(__doc__)

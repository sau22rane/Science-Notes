#!/usr/bin/env python3
"""Demo: tidy a handwritten line. Letters and digits are re-drawn from your glyph set on a straight
baseline; everything else (Greek, symbols, scripts, fractions, underlines...) keeps your original
ink, moved onto the same baseline.

  python tools/tidy_demo.py [--n 8] [--ckpt models/ft-samsung-ctc/best.pt]
      -> training-data/glyphs/tidy-demo.png

Steps per line:
 1. joint attention + CTC beam search -> LaTeX tokens (hw_decode.joint_beam)
 2. CTC forced alignment of those tokens -> the frame where each token fires
 3. frame -> resampled input point -> stroke (encoder subsamples 4x)
 4. units = strokes grouped by the tokens they carry (orphans such as i-dots join the unit they overlap)
 5. a unit whose tokens are all plain letters/digits is replaced by glyphs; other units keep their ink
"""
import argparse, json, os, random, re, sys
import numpy as np
import torch
import torch.nn.functional as F

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import hw_data as D
import hw_train as T
import hw_decode as HD

GLYPHS = os.path.join(D.ROOT, 'glyphs')
import local_config as LC
SAMSUNG = set(LC.SAMSUNG.values())  # the Samsung Notes sets, from tools/local.json
NEUTRAL = {' ', '$', '{', '}'}  # structure tokens: no ink of their own
PLAIN_GROUPS = {'\\ket', '\\bra', '\\text', '\\mathrm'}  # letters inside these may be re-drawn


def stroke_of_points(strokes):
    """Featurise exactly like training, and remember which stroke each point came from."""
    owner = []
    for i, s in enumerate(strokes):
        owner += [i] * len(D.resample(s.astype(np.float64), T.STEP))
    x = T.featurise(strokes, None); x[:, :2] = np.clip(x[:, :2], -8, 8)
    assert len(owner) == len(x)
    return x.astype(np.float32), np.array(owner)


def forced_align(logp, target, blank=0):
    """Viterbi CTC alignment. logp (T,V) log probs, target token ids. Returns the frame where each
    target token is emitted first (its peak)."""
    Tn, N = logp.shape[0], len(target)
    S = 2 * N + 1; lab = [blank if s % 2 == 0 else target[s // 2] for s in range(S)]
    NEG = -1e30; dp = np.full((Tn, S), NEG); bp = np.zeros((Tn, S), int)
    dp[0, 0] = logp[0, blank]
    if S > 1: dp[0, 1] = logp[0, lab[1]]
    for t in range(1, Tn):
        for s in range(S):
            cands = [(dp[t - 1, s], s)]
            if s >= 1: cands.append((dp[t - 1, s - 1], s - 1))
            if s >= 2 and lab[s] != blank and lab[s] != lab[s - 2]: cands.append((dp[t - 1, s - 2], s - 2))
            v, b = max(cands); dp[t, s] = v + logp[t, lab[s]]; bp[t, s] = b
    s = S - 1 if S == 1 or dp[-1, S - 1] >= dp[-1, S - 2] else S - 2
    path = [s]
    for t in range(Tn - 1, 0, -1):
        s = bp[t, s]; path.append(s)
    path = path[::-1]
    first = [None] * N
    for t, s in enumerate(path):
        if s % 2 == 1 and first[s // 2] is None: first[s // 2] = t
    return first


def glyphable(toks):
    """Per token: True if it is a letter/digit at plain level (not in a script, fraction, underline...)."""
    out, stack, pending = [], [], None
    for t in toks:
        if t == '{':
            stack.append(pending or '{'); pending = None; out.append(False); continue
        if t == '}':
            if stack: stack.pop()
            out.append(False); continue
        if t.startswith('\\') and len(t) > 1 and t[1].isalpha():
            pending = t; out.append(False); continue
        if t in '_^':
            pending = t; out.append(False); continue
        plain = all(g in PLAIN_GROUPS for g in stack)
        if pending in ('_', '^'): plain = False   # single-token script: x_i
        pending = None
        out.append(plain and bool(re.fullmatch(r'[A-Za-z0-9]', t)))
    return out


def units_for(strokes, toks, first, owner):
    """Group strokes into units carrying tokens. Returns list of (token indices, stroke indices)."""
    tok_stroke = {}
    for i, f in enumerate(first):
        if f is None or toks[i] in NEUTRAL: continue
        pts = np.where((np.arange(len(owner)) // 4) == f)[0]
        if len(pts): tok_stroke[i] = int(np.bincount(owner[pts]).argmax())
    by_stroke = {}
    for i, s in tok_stroke.items(): by_stroke.setdefault(s, []).append(i)
    units = [[sorted(ti), [s]] for s, ti in sorted(by_stroke.items())]
    if not units: return []
    xr = lambda ss: (min(strokes[s][:, 0].min() for s in ss), max(strokes[s][:, 0].max() for s in ss))
    for s in range(len(strokes)):
        if s in by_stroke: continue
        a, b = strokes[s][:, 0].min(), strokes[s][:, 0].max()
        ov = [max(0.0, min(b, xr(u[1])[1]) - max(a, xr(u[1])[0])) for u in units]
        if max(ov) > 0: k = int(np.argmax(ov))
        else:  # nearest in time: the unit holding the previous stroke
            prev = [i for i, u in enumerate(units) if min(u[1]) < s]; k = prev[-1] if prev else 0
        units[k][1].append(s)
    # merge units that share... (tokens are disjoint by construction); order by first token
    return sorted(units, key=lambda u: min(strokes[s][:, 0].min() for s in u[1]))


def render(strokes, toks, units, glyphs, rng):
    """Lay units on a straight baseline. Returns list of (N,2) arrays in x-height units, y down."""
    ok = glyphable(toks)
    # scale original ink (height-normalised: core band q10..q90 = 1, baseline ~ 0) to x-heights
    ratios = []
    for ti, ss in units:
        if all(ok[i] for i in ti) and len(ti) == 1 and re.fullmatch('[acemnorsuvwxz]', toks[ti[0]]):
            h = max(strokes[s][:, 1].max() for s in ss) - min(strokes[s][:, 1].min() for s in ss)
            if h > 1e-3: ratios.append(1.0 / h)
    k = float(np.median(ratios)) if ratios else 1.6
    out, shift = [], 0.0
    for ti, ss in units:
        x0 = min(strokes[s][:, 0].min() for s in ss) * k; x1 = max(strokes[s][:, 0].max() for s in ss) * k
        x = x0 + shift
        if all(ok[i] for i in ti):
            cx = x
            for j, i in enumerate(ti):
                g = rng.choice(glyphs[toks[i]])
                if j: cx += 0.12
                for st in g['strokes']:
                    p = np.asarray(st)[:, :2].copy(); p[:, 0] += cx; out.append(('glyph', p))
                cx += g['advance']
            shift += (cx - x) - (x1 - x0)          # later ink moves by what the re-drawn word gained/lost
        else:
            for st in sorted(ss):
                p = strokes[st][:, :2].copy() * k; p[:, 0] += shift; out.append(('ink', p))
    return out


def main():
    ap = argparse.ArgumentParser(); ap.add_argument('--n', type=int, default=8)
    ap.add_argument('--ckpt', default=os.path.join(T.MODELS, 'ft-samsung-ctc', 'best.pt')); ap.add_argument('--seed', type=int, default=3)
    a = ap.parse_args()
    glyphs = json.load(open(os.path.join(GLYPHS, 'glyphs.json')))['glyphs']
    model, vocab, idx = T.load_model(a.ckpt); model = model.to('cpu').eval()
    items = T.load_ours('test'); rng = random.Random(a.seed)
    texty = [it for it in items if len(re.findall('[A-Za-z]', re.sub(r'\\[A-Za-z]+', '', it[0]))) >= 12]
    pick = rng.sample([i for i in texty if i[2].split(':')[0] in SAMSUNG], a.n // 2) + \
           rng.sample([i for i in texty if i[2].split(':')[0] not in SAMSUNG], a.n - a.n // 2)
    import matplotlib; matplotlib.use('agg'); import matplotlib.pyplot as plt
    plt.rcParams['text.parse_math'] = False
    fig, axs = plt.subplots(len(pick), 1, figsize=(12, 2.3 * len(pick)))
    for ax, (lab, strokes, key) in zip(np.ravel(axs), pick):
        x, owner = stroke_of_points(strokes)
        with torch.no_grad():
            mem, mm = model.encode(torch.from_numpy(x[None]), torch.zeros((1, len(x)), dtype=torch.bool))
            ids = HD.joint_beam(model, mem, mm, vocab, idx, k=5, w=0.2, oov=0.0, beta=0.5)
            logp = F.log_softmax(model.ctc(mem)[0], -1).numpy()
        ids = [i for i in ids if i != idx['<eos>']]
        toks = [vocab[i] for i in ids]
        first = forced_align(logp, ids) if ids else []
        units = units_for(strokes, toks, first, owner)
        tidy = render(strokes, toks, units, glyphs, random.Random(key))
        # original on top (scaled to the same x-heights), tidy below
        ys = np.concatenate([s[:, 1] for s in strokes]); k = 1.6
        for s in strokes: ax.plot(s[:, 0] * k, s[:, 1] * k, '-', color='0.45', lw=0.9)
        off = (ys.max() - ys.min()) * k + 1.8
        for kind, s in tidy: ax.plot(s[:, 0], s[:, 1] + off, '-', color='k' if kind == 'glyph' else '#1f5fbf', lw=1.0)
        ax.set_aspect('equal'); ax.invert_yaxis(); ax.axis('off')
        ax.set_title(f'{key}   model: {"".join(toks)}', fontsize=8, loc='left')
    fig.tight_layout(); dst = os.path.join(GLYPHS, 'tidy-demo.png'); fig.savefig(dst, dpi=120); print('wrote', dst)


if __name__ == '__main__':
    main()

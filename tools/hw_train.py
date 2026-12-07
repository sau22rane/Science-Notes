#!/usr/bin/env python3
"""Train / evaluate the stroke -> LaTeX line model on the Mac GPU (MPS).

Run with the shared env:  ~/.venvs/ml/bin/python tools/hw_train.py <cmd> ...

  mw-prep                         parse MathWriting InkML -> external/mathwriting/prep/{train,valid,synthetic}.pkl
  vocab                           joint vocab (MathWriting train + our train lines) -> models/vocab.json
  pretrain --epochs N [--synthetic]   MathWriting only -> models/pretrain/
  finetune --init models/pretrain/best.pt --epochs N [--replay 0.3]  our lines -> models/finetune/
  scratch --epochs N              our lines only, no pretraining (for comparison) -> models/scratch/
  eval <ckpt> [--split test]      greedy decode, CER + exact match, writes predictions json

Labels are compared in canonical form (hw_data.canonical: no spaces inside $...$).
Labels: our lines are LaTeX text mode with inline $...$; MathWriting expressions are maths
only, so they are wrapped as "$...$" to share one output format.
"""
import argparse, glob, json, math, os, pickle, random, re, sys, time
import xml.etree.ElementTree as ET
import numpy as np
import torch
import torch.nn.functional as F

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import hw_data as D
from hw_model import Stroke2Latex, TokenLM, n_params

ROOT = D.ROOT
MW = os.path.join(ROOT, 'external', 'mathwriting')
MODELS = os.path.join(ROOT, 'models')
STEP = 0.08          # resampling distance in line heights (coarser than hw_data.STEP to keep sequences short)
MAX_T = 2400         # points; longer samples are skipped in pretraining, cropped never
DEV = 'mps' if torch.backends.mps.is_available() else 'cpu'


# ---------------------------------------------------------------- MathWriting
def parse_inkml(path):
    ns = {'i': 'http://www.w3.org/2003/InkML'}
    r = ET.parse(path).getroot()
    ann = {a.get('type'): (a.text or '') for a in r.findall('i:annotation', ns)}
    label = ann.get('normalizedLabel') or ann.get('label')
    strokes = []
    for t in r.findall('i:trace', ns):
        pts = [p.split() for p in (t.text or '').strip().split(',') if p.strip()]
        a = np.asarray([[float(p[0]), float(p[1])] for p in pts if len(p) >= 2], dtype=np.float64)
        if len(a): strokes.append(a)
    return label, strokes


def cmd_mw_prep(a):
    out = os.path.join(MW, 'prep'); os.makedirs(out, exist_ok=True)
    base = glob.glob(os.path.join(MW, '**', 'train'), recursive=True)
    if not base: sys.exit('MathWriting not extracted under ' + MW)
    base = os.path.dirname(base[0])
    for split in a.splits:
        files = sorted(glob.glob(os.path.join(base, split, '*.inkml')))
        rows, bad = [], 0
        t0 = time.time()
        for k, f in enumerate(files):
            try:
                lab, st = parse_inkml(f)
                if not lab or not st: bad += 1; continue
                st = D.normalise(st)
                rows.append(('$' + lab.strip() + '$', [s.astype(np.float16) for s in st]))
            except Exception:
                bad += 1
            if k % 20000 == 0: print(split, k, len(files), f'{time.time() - t0:.0f}s', flush=True)
        pickle.dump(rows, open(os.path.join(out, f'{split}.pkl'), 'wb'), protocol=4)
        print(split, len(rows), 'kept,', bad, 'bad')


IAM = os.path.join(ROOT, 'external', 'iam-ondb')
LATEX_ESC = {'&': r'\&', '%': r'\%', '#': r'\#', '$': r'\$', '_': r'\_', '{': r'\{', '}': r'\}'}


def cmd_iam_prep(a):
    """IAM-OnDB: lineStrokes-all/**/<form>-NN.xml (StrokeSet/Stroke/Point x,y) + ascii-all/**/<form>.txt
    (lines after 'CSR:' are the transcriptions, line NN = NN-th line). Labels become LaTeX text mode
    (special characters escaped). Writes external/iam-ondb/prep/iam.pkl."""
    asc = {os.path.splitext(os.path.basename(f))[0]: f for f in glob.glob(os.path.join(IAM, '**', 'ascii*', '**', '*.txt'), recursive=True)}
    xmls = sorted(glob.glob(os.path.join(IAM, '**', 'lineStrokes*', '**', '*.xml'), recursive=True))
    if not asc or not xmls: sys.exit(f'Need ascii-all and lineStrokes-all extracted under {IAM} (found {len(asc)} txt, {len(xmls)} xml)')
    texts = {}
    for form, f in asc.items():
        body = open(f, errors='ignore').read()
        if 'CSR:' not in body: continue
        lines = [l.strip() for l in body.split('CSR:', 1)[1].strip().split('\n') if l.strip()]
        texts[form] = lines
    rows, bad = [], collections_counter()
    for f in xmls:
        stem = os.path.splitext(os.path.basename(f))[0]          # e.g. a01-000u-01
        form, nn = stem.rsplit('-', 1)
        try: text = texts[form][int(nn) - 1]
        except (KeyError, IndexError, ValueError): bad['no_text'] += 1; continue
        r = ET.parse(f).getroot(); strokes = []
        for st in r.iter('Stroke'):
            pts = [(float(p.get('x')), float(p.get('y'))) for p in st.iter('Point')]
            if pts: strokes.append(np.asarray(pts, np.float64))
        if not strokes: bad['no_ink'] += 1; continue
        lab = ''.join(LATEX_ESC.get(c, c) for c in ' '.join(text.split()))
        rows.append((lab, [s.astype(np.float16) for s in D.normalise(strokes)], form.split('-')[0]))
    out = os.path.join(IAM, 'prep'); os.makedirs(out, exist_ok=True)
    pickle.dump(rows, open(os.path.join(out, 'iam.pkl'), 'wb'), protocol=4)
    print('IAM lines', len(rows), dict(bad), '| writers', len({w for *_, w in rows}))


BRUSH = os.path.join(ROOT, 'external', 'brush')
TEXT_ESC = dict(LATEX_ESC, **{'\\': r'\textbackslash{}', '~': r'\~{}', '^': r'\^{}'})


class SafeUnpickler(pickle.Unpickler):
    """BRUSH ships pickles; only allow numpy array reconstruction, nothing that can run code."""
    OK = {('numpy.core.multiarray', '_reconstruct'), ('numpy._core.multiarray', '_reconstruct'),
          ('numpy', 'ndarray'), ('numpy', 'dtype'), ('numpy.core.multiarray', 'scalar'),
          ('numpy._core.multiarray', 'scalar'), ('builtins', 'list'), ('builtins', 'str')}
    def find_class(self, module, name):
        if (module, name) not in self.OK: raise pickle.UnpicklingError(f'blocked {module}.{name}')
        return super().find_class(module, name)


def cmd_brush_prep(a):
    """BRUSH: <writer>/<drawing> pickles of [sentence, drawing (N,3: x, y, end-of-stroke), labels].
    Only the original files (not *_resample*). Labels -> LaTeX text mode. -> external/brush/prep/brush.pkl"""
    files = [f for f in glob.glob(os.path.join(BRUSH, '**', '*'), recursive=True)
             if os.path.isfile(f) and '_resample' not in f and not f.endswith(('.zip', '.pkl', '.png', '.md', '.txt')) and '/prep/' not in f]
    rows, bad = [], collections_counter()
    for f in sorted(files):
        try:
            sent, drawing, _ = SafeUnpickler(open(f, 'rb')).load()
        except Exception as e:
            bad[type(e).__name__] += 1; continue
        d = np.asarray(drawing, np.float64)
        if d.ndim != 2 or len(d) < 2 or not str(sent).strip(): bad['empty'] += 1; continue
        ends = np.where(d[:, 2] > 0.5)[0]
        starts = np.concatenate([[0], ends + 1]); stops = np.concatenate([ends + 1, [len(d)]])
        strokes = [d[s:e, :2] for s, e in zip(starts, stops) if e > s]
        lab = ''.join(TEXT_ESC.get(c, c) for c in ' '.join(str(sent).split()))
        rows.append((lab, [s.astype(np.float16) for s in D.normalise(strokes)], os.path.basename(os.path.dirname(f))))
    out = os.path.join(BRUSH, 'prep'); os.makedirs(out, exist_ok=True)
    pickle.dump(rows, open(os.path.join(out, 'brush.pkl'), 'wb'), protocol=4)
    print('BRUSH samples', len(rows), dict(bad), '| writers', len({w for *_, w in rows}))


def load_brush():
    """'"' -> '' (LaTeX quotes, as in your labels); samples with a literal $ are dropped."""
    rows = pickle.load(open(os.path.join(BRUSH, 'prep', 'brush.pkl'), 'rb'))
    return [(D.canonical(l.replace('"', "''")), st) for l, st, _ in rows if '\\$' not in l]


def collections_counter():
    from collections import Counter
    return Counter()


def load_iam():
    return [(D.canonical(l), st) for l, st, _ in pickle.load(open(os.path.join(IAM, 'prep', 'iam.pkl'), 'rb'))]


def load_mw(split):
    return [(D.canonical(l), st) for l, st in pickle.load(open(os.path.join(MW, 'prep', f'{split}.pkl'), 'rb'))]


def load_ours(split):
    man = D.manifest(); sp = {r['id']: r['split'] for r in man['pairs']}
    return [(D.canonical(o['latex']), D.normalise(D.line_strokes(o)), o['source']['key'])
            for o in D.load_pairs() if sp[o['id']] == split]


# ---------------------------------------------------------------- vocab
def cmd_vocab(a):
    from collections import Counter
    c = Counter()
    for lab, _ in load_mw('train'): c.update(D.tokenize(lab))
    mw = {t for t, n in c.items() if n >= a.min_count}
    ours = Counter()
    for lab, _, _ in load_ours('train'): ours.update(D.tokenize(lab))
    toks = sorted(mw | set(ours), key=lambda t: (-(c[t] + ours[t]), t))
    vocab = D.SPECIALS + toks
    os.makedirs(MODELS, exist_ok=True)
    json.dump(vocab, open(os.path.join(MODELS, 'vocab.json'), 'w'), ensure_ascii=False, indent=0)
    for s in ('val', 'test'):
        u = sum(t not in set(vocab) for lab, _, _ in load_ours(s) for t in D.tokenize(lab))
        print(s, 'unknown tokens:', u)
    print('vocab', len(vocab), '| from MathWriting', len(mw), '| from ours', len(ours), '| ours not in MW', len(set(ours) - mw))


def load_vocab():
    v = json.load(open(os.path.join(MODELS, 'vocab.json')))
    return v, {t: i for i, t in enumerate(v)}


# ---------------------------------------------------------------- batching
def featurise(strokes, rng):
    st = [s.astype(np.float64) for s in strokes]
    if rng is not None: st = D.augment(st, rng)
    return D.to_sequence([D.resample(s, STEP) for s in st])


def encode(lab, idx):
    return [idx['<bos>']] + [idx.get(t, idx['<unk>']) for t in D.tokenize(lab)] + [idx['<eos>']]


def batches(items, idx, budget, rng, augment, shuffle=True):
    """items: list of (label, strokes). Yields (x, xmask, y) with ~budget points per batch,
    grouping similar lengths."""
    feats = []
    for lab, st in items:
        x = featurise(st, rng if augment else None)
        if len(x) == 0 or len(x) > MAX_T: continue
        feats.append((x, encode(lab, idx)))
    order = sorted(range(len(feats)), key=lambda i: len(feats[i][0]) + (rng.random() * 30 if shuffle else 0))
    groups, cur, mx = [], [], 0
    for i in order:
        L = len(feats[i][0])
        if cur and max(mx, L) * (len(cur) + 1) > budget:
            groups.append(cur); cur, mx = [], 0
        cur.append(i); mx = max(mx, L)
    if cur: groups.append(cur)
    if shuffle: rng.shuffle(groups)
    for g in groups:
        xs = [feats[i][0] for i in g]; ys = [feats[i][1] for i in g]
        # round shapes up to a few sizes: MPS caches buffers per shape and leaks with many shapes
        T = -(-max(len(x) for x in xs) // 128) * 128; L = -(-max(len(y) for y in ys) // 16) * 16
        X = np.zeros((len(g), T, 3), np.float32); M = np.ones((len(g), T), bool)
        Y = np.zeros((len(g), L), np.int64)
        for k, (x, y) in enumerate(zip(xs, ys)):
            X[k, :len(x)] = x; M[k, :len(x)] = False; Y[k, :len(y)] = y
        X[..., :2] = np.clip(X[..., :2], -8, 8)
        yield torch.from_numpy(X), torch.from_numpy(M), torch.from_numpy(Y)


# ---------------------------------------------------------------- train / eval
def loss_on(model, X, M, Y, smoothing=0.1, ctc_w=0.0):
    X, M, Y = X.to(DEV), M.to(DEV), Y.to(DEV)
    if not ctc_w:
        logits = model(X, M, Y[:, :-1])
        return F.cross_entropy(logits.reshape(-1, logits.shape[-1]), Y[:, 1:].reshape(-1),
                               ignore_index=0, label_smoothing=smoothing)
    logits, cl, mm = model(X, M, Y[:, :-1], with_ctc=True)
    att = F.cross_entropy(logits.reshape(-1, logits.shape[-1]), Y[:, 1:].reshape(-1), ignore_index=0, label_smoothing=smoothing)
    # CTC targets: the label tokens without <bos>/<eos>/<pad>
    tgt = Y[:, 1:]; tl = ((tgt != 0) & (tgt != 2)).sum(1)
    tgt = torch.where(tgt == 2, torch.zeros_like(tgt), tgt)
    il = (~mm).sum(1)
    ctc = F.ctc_loss(cl.float().log_softmax(-1).transpose(0, 1), tgt, il, tl, blank=0, reduction='sum', zero_infinity=True) / tl.sum().clamp(min=1)
    return (1 - ctc_w) * att + ctc_w * ctc


def evaluate(model, items, vocab, idx, budget=30000, keys=None):
    model.eval(); preds, refs = [], []
    order = sorted(range(len(items)), key=lambda i: len(featurise(items[i][1], None)))
    out = [None] * len(items)
    for s in range(0, len(order), 32):
        g = order[s:s + 32]
        xs = [featurise(items[i][1], None) for i in g]
        T = -(-max(len(x) for x in xs) // 128) * 128
        X = np.zeros((len(g), T, 3), np.float32); M = np.ones((len(g), T), bool)
        for k, x in enumerate(xs): X[k, :len(x)] = x; M[k, :len(x)] = False
        X[..., :2] = np.clip(X[..., :2], -8, 8)
        Yh = model.greedy(torch.from_numpy(X).to(DEV), torch.from_numpy(M).to(DEV), idx['<bos>'], idx['<eos>'], max_len=220).cpu().tolist()
        for i, yh in zip(g, Yh):
            toks = []
            for t in yh:
                if t == idx['<eos>']: break
                if t > 3: toks.append(vocab[t])
            out[i] = ''.join(toks)
    model.train()
    if DEV == 'mps': torch.mps.empty_cache()
    refs = [it[0] for it in items]
    sc = D.scores(out, refs)
    return sc, out


def encode_items(model, items):
    """Encoder memory per item (for beam search, cached across decoding settings)."""
    model.eval(); mems = []
    with torch.no_grad():
        for lab, st in items:
            x = featurise(st, None); x[:, :2] = np.clip(x[:, :2], -8, 8)
            X = torch.from_numpy(x[None].astype(np.float32)).to(DEV)
            M = torch.zeros((1, len(x)), dtype=torch.bool, device=DEV)
            mems.append(model.encode(X, M))
    return mems


def beam_decode(model, mems, vocab, idx, k=5, lm=None, lam=0.0, beta=0.0, text_only=False):
    out = []
    for mem, mm in mems:
        toks = model.beam(mem, mm, idx['<bos>'], idx['<eos>'], k=k, lm=lm, lam=lam, beta=beta, dollar=idx['$'] if text_only else None)
        out.append(''.join(vocab[t] for t in toks if t > 3))
    return out


def load_model(path):
    ck = torch.load(path, map_location='cpu'); vocab = ck['vocab']
    model = Stroke2Latex(len(vocab)).to(DEV); model.load_state_dict(ck['model'], strict=False); model.eval()
    return model, vocab, {t: i for i, t in enumerate(vocab)}


def load_lm(path, nv):
    if not path: return None
    ck = torch.load(path, map_location='cpu')
    lm = TokenLM(nv, d=ck.get('d', 256), layers=ck.get('layers', 3)).to(DEV); lm.load_state_dict(ck['model']); lm.eval()
    return lm


def splice(items, n, rng):
    """n synthetic lines in your handwriting: two real train lines side by side, labels joined
    with a space. Strokes are already height-normalised with x from 0, so B shifts right."""
    out = []
    for _ in range(n):
        (la, sa), (lb, sb) = rng.sample(items, 2)
        x_end = max(float(s[:, 0].max()) for s in sa)
        gap = x_end + rng.uniform(0.6, 1.2)
        sb2 = [np.stack([s[:, 0] + gap, s[:, 1]], 1) for s in sb]
        out.append((D.canonical(la + ' ' + lb), list(sa) + sb2))
    return out


def train(a, run, train_items, val_items, replay_items=None):
    vocab, idx = load_vocab()
    torch.manual_seed(a.seed); rng = random.Random(a.seed); nrng = np.random.default_rng(a.seed)
    model = Stroke2Latex(len(vocab)).to(DEV)
    if a.init:
        sd = torch.load(a.init, map_location='cpu')['model']
        own = model.state_dict()
        for k, w in list(sd.items()):  # vocab grew: copy the old rows, keep the new rows' fresh init
            if k in own and w.shape != own[k].shape and w.shape[1:] == own[k].shape[1:] and w.shape[0] < own[k].shape[0]:
                t = own[k].clone(); t[:w.shape[0]] = w; sd[k] = t; print('grew', k, tuple(w.shape), '->', tuple(t.shape))
        miss = model.load_state_dict(sd, strict=False).missing_keys
        if miss: print('fresh (not in init checkpoint):', miss)
    print(run, 'params %.2fM' % (n_params(model) / 1e6), 'train', len(train_items), 'val', len(val_items), 'device', DEV, flush=True)
    opt = torch.optim.AdamW(model.parameters(), lr=a.lr, weight_decay=0.01, betas=(0.9, 0.98))
    out = os.path.join(MODELS, run); os.makedirs(out, exist_ok=True)
    log = open(os.path.join(out, 'log.txt'), 'a')
    best, step, t0 = None, a.start_step, time.time()
    for ep in range(a.epochs):
        items = list(train_items)
        if getattr(a, 'splice', 0): items += splice(train_items, int(len(train_items) * a.splice), rng)
        if replay_items:
            items += rng.sample(replay_items, min(len(replay_items), int(len(train_items) * a.replay / max(1e-6, 1 - a.replay))))
        nb = 0; run_loss = 0.0
        for X, M, Y in batches(items, idx, a.budget, nrng, augment=True):
            lr = a.lr * min(1.0, (step - a.start_step + 1) / a.warmup) * (0.5 * (1 + math.cos(math.pi * min(1.0, step / max(1, a.total_steps)))) if a.total_steps else 1.0)
            for g in opt.param_groups: g['lr'] = lr
            loss = loss_on(model, X, M, Y, ctc_w=getattr(a, 'ctc', 0.0))
            opt.zero_grad(); loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0); opt.step()
            run_loss += loss.item(); nb += 1; step += 1
            if DEV == 'mps' and step % 100 == 0: torch.mps.empty_cache()
            if step % a.log_every == 0:
                msg = f'ep {ep} step {step} loss {run_loss / nb:.3f} lr {lr:.2e} {time.time() - t0:.0f}s'
                print(msg, flush=True); log.write(msg + '\n'); log.flush()
        sc, _ = evaluate(model, val_items, vocab, idx)
        msg = f'== ep {ep} train_loss {run_loss / max(1, nb):.3f} val {sc} {time.time() - t0:.0f}s'
        print(msg, flush=True); log.write(msg + '\n'); log.flush()
        torch.save({'model': model.state_dict(), 'vocab': vocab, 'epoch': ep, 'val': sc}, os.path.join(out, 'last.pt'))
        if best is None or sc['cer'] < best:
            best = sc['cer']
            torch.save({'model': model.state_dict(), 'vocab': vocab, 'epoch': ep, 'val': sc}, os.path.join(out, 'best.pt'))
    print('best val cer', best)


def common_args(p):
    p.add_argument('--ctc', type=float, default=0.0, help='weight of the CTC loss on the encoder (0 = off)')
    p.add_argument('--epochs', type=int, default=10)
    p.add_argument('--lr', type=float, default=5e-4)
    p.add_argument('--budget', type=int, default=24000, help='points per batch')
    p.add_argument('--warmup', type=int, default=1000)
    p.add_argument('--total-steps', type=int, default=0, help='cosine decay length in steps (0 = constant after warmup)')
    p.add_argument('--log-every', type=int, default=200)
    p.add_argument('--seed', type=int, default=0)
    p.add_argument('--init', default=None)
    p.add_argument('--run', default=None, help='output folder name under models/')
    p.add_argument('--start-step', type=int, default=0, help='resume the lr schedule at this step')


def main():
    ap = argparse.ArgumentParser(); sub = ap.add_subparsers(dest='cmd')
    p = sub.add_parser('mw-prep'); p.add_argument('--splits', nargs='+', default=['train', 'valid'])
    p = sub.add_parser('iam-prep'); p = sub.add_parser('brush-prep')
    p = sub.add_parser('vocab'); p.add_argument('--min-count', type=int, default=5)
    p = sub.add_parser('pretrain'); common_args(p); p.add_argument('--synthetic', action='store_true')
    p.add_argument('--iam', type=int, default=0, help='repeat IAM-OnDB lines this many times per epoch alongside MathWriting')
    p.add_argument('--val-ours', action='store_true', help='pick the best epoch on your val lines instead of MathWriting val')
    p.add_argument('--brush', type=int, default=0, help='repeat BRUSH samples this many times per epoch')
    p.add_argument('--mw-frac', type=float, default=1.0, help='fraction of MathWriting train to use'); p.add_argument('--val-n', type=int, default=1500)
    p = sub.add_parser('finetune'); common_args(p); p.add_argument('--replay', type=float, default=0.0)
    p.add_argument('--splice', type=float, default=0.0, help='spliced lines per epoch, as a fraction of train lines')
    p = sub.add_parser('scratch'); common_args(p)
    p = sub.add_parser('eval'); p.add_argument('ckpt'); p.add_argument('--split', default='test')
    p.add_argument('--beam', type=int, default=0); p.add_argument('--lm', default=None)
    p.add_argument('--lam', type=float, default=0.0); p.add_argument('--beta', type=float, default=0.0)
    p.add_argument('--ctc-decode', action='store_true', help='read with the CTC head alone (greedy)')
    p.add_argument('--tag', default=None, help='suffix for the predictions file'); p.add_argument('--text-only', action='store_true')
    p = sub.add_parser('tune', help='grid lam/beta for beam (+LM) on val'); p.add_argument('ckpt')
    p.add_argument('--beam', type=int, default=5); p.add_argument('--lm', default=None)
    p.add_argument('--lams', type=float, nargs='+', default=[0.0]); p.add_argument('--betas', type=float, nargs='+', default=[0.0])
    p.add_argument('--split', default='val'); p.add_argument('--text-only', action='store_true')
    a = ap.parse_args()
    if a.cmd == 'mw-prep': cmd_mw_prep(a)
    elif a.cmd == 'iam-prep': cmd_iam_prep(a)
    elif a.cmd == 'brush-prep': cmd_brush_prep(a)
    elif a.cmd == 'vocab': cmd_vocab(a)
    elif a.cmd == 'pretrain':
        tr = load_mw('train') + (load_mw('synthetic') if a.synthetic else [])
        if a.mw_frac < 1: random.Random(0).shuffle(tr); tr = tr[:int(len(tr) * a.mw_frac)]
        if a.iam: tr += load_iam() * a.iam
        if a.brush: tr += load_brush() * a.brush
        va = load_mw('valid'); random.Random(0).shuffle(va)
        if a.val_ours: va = [(l, s) for l, s, _ in load_ours('val')]
        train(a, a.run or 'pretrain', tr, va[:a.val_n])
    elif a.cmd in ('finetune', 'scratch'):
        tr = [(l, s) for l, s, _ in load_ours('train')]
        va = [(l, s) for l, s, _ in load_ours('val')]
        rep = load_mw('train') if a.cmd == 'finetune' and a.replay > 0 else None
        train(a, a.run or a.cmd, tr, va, rep)
    elif a.cmd == 'eval':
        model, vocab, idx = load_model(a.ckpt)
        items = load_ours(a.split); its = [(l, s) for l, s, _ in items]
        if a.ctc_decode:
            out = [''.join(vocab[t] for t in model.ctc_greedy(mem, mm)[0] if t > 3) for mem, mm in encode_items(model, its)]
            sc = D.scores(out, [l for l, _ in its])
        elif a.beam:
            out = beam_decode(model, encode_items(model, its), vocab, idx, a.beam, load_lm(a.lm, len(vocab)), a.lam, a.beta, a.text_only)
            sc = D.scores(out, [l for l, _ in its])
        else:
            sc, out = evaluate(model, its, vocab, idx)
        print(a.split, sc)
        dst = os.path.splitext(a.ckpt)[0] + f'-{a.split}' + (f'-{a.tag}' if a.tag else '') + '-predictions.json'
        json.dump({'scores': sc, 'rows': [{'key': k, 'ref': l, 'pred': p} for (l, _, k), p in zip(items, out)]},
                  open(dst, 'w'), indent=1, ensure_ascii=False)
        print('wrote', dst)
    elif a.cmd == 'tune':
        model, vocab, idx = load_model(a.ckpt); lm = load_lm(a.lm, len(vocab))
        its = [(l, s) for l, s, _ in load_ours(a.split)]; mems = encode_items(model, its)
        res = []
        for lam in a.lams:
            for beta in a.betas:
                t0 = time.time()
                sc = D.scores(beam_decode(model, mems, vocab, idx, a.beam, lm, lam, beta, a.text_only), [l for l, _ in its])
                res.append((sc['cer'], lam, beta, sc)); print(f'lam {lam} beta {beta} {sc} {time.time() - t0:.0f}s', flush=True)
        print('best', min(res, key=lambda r: r[0]))
    else: ap.print_help()


if __name__ == '__main__':
    main()

#!/usr/bin/env python3
"""Joint attention + CTC beam search, with an optional word lexicon on text spans.

score(prefix) = (1 - w) * log p_att(prefix) + w * log p_ctc(prefix)   [CTC prefix probability]
              - oov * (# finished text-mode words not in the lexicon) + beta * length

The attention decoder supplies LaTeX structure ($, braces, \\frac ...); the CTC head keeps the
letters tied to the ink; the lexicon (words from your notes + Vault PDFs) penalises non-words
such as "difterent". Maths spans ($...$) are never checked against the lexicon.

  lexicon                       models/lm/lexicon.txt from models/lm/corpus.txt (+ train labels)
  tune <ckpt> --ws .. --oovs .. --betas ..   grid on val
  eval <ckpt> --w W --oov P --beta B [--split test]   writes <ckpt>-<split>-joint-predictions.json

Run: ~/.venvs/ml/bin/python tools/hw_decode.py ...
"""
import argparse, collections, json, os, re, sys, time
import numpy as np
import torch
import torch.nn.functional as F

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import hw_data as D
import hw_train as T

LEX = os.path.join(T.MODELS, 'lm', 'lexicon.txt')
NEG = -1e30
WORD = re.compile(r'[A-Za-z]+')


# ---------------------------------------------------------------- lexicon
def text_spans(line):
    return re.sub(r'\$[^$]*\$', ' ', line)


def cmd_lexicon(a):
    c = collections.Counter()
    for row in open(os.path.join(T.MODELS, 'lm', 'corpus.txt')):
        src, line = row.rstrip('\n').split('\t', 1)
        if src == 'mathwriting': continue
        c.update(w.lower() for w in WORD.findall(re.sub(r'\\[A-Za-z]+', ' ', text_spans(line))))
    for lab, _, _ in T.load_ours('train'):
        c.update({w.lower(): a.min_count for w in WORD.findall(re.sub(r'\\[A-Za-z]+', ' ', text_spans(lab)))})
    words = sorted(w for w, n in c.items() if n >= a.min_count)
    open(LEX, 'w').write('\n'.join(words) + '\n')
    cover = []
    for lab, _, _ in T.load_ours('val'):
        ws = [w.lower() for w in WORD.findall(re.sub(r'\\[A-Za-z]+', ' ', text_spans(lab))) if len(w) >= 2]
        cover += [w in set(words) for w in ws]
    print('lexicon', len(words), 'words | val text words covered %.1f%%' % (100 * np.mean(cover)))


def load_lexicon():
    return set(open(LEX).read().split())


# ---------------------------------------------------------------- CTC prefix scoring
class CTCPrefix:
    """Prefix probabilities of the CTC head (Watanabe et al. 2017), numpy, log space.
    State per hypothesis: (r_n, r_b) arrays over time, and the prefix log prob psi."""
    def __init__(self, x, blank=0, eos=2):
        self.x = x                         # (T, V) log probs
        self.T = x.shape[0]; self.blank = blank; self.eos = eos

    def initial(self):
        rn = np.full(self.T, NEG); rb = np.cumsum(self.x[:, self.blank])
        return rn, rb, 0.0

    def extend(self, state, last, cands):
        """state of prefix h; last = last token of h (None for <bos>); cands: array of tokens.
        Returns psi (len(cands),) and new states (rn, rb) of shape (len(cands), T)."""
        rn_h, rb_h, _ = state
        x = self.x; Tn = self.T; C = len(cands)
        xc = x[:, cands]                                     # (T, C)
        both = np.logaddexp(rn_h, rb_h)                      # (T,)
        phi = np.repeat(both[:, None], C, 1)
        if last is not None:
            same = cands == last
            phi[:, same] = rb_h[:, None]
        rn = np.full((Tn, C), NEG); rb = np.full((Tn, C), NEG)
        rn[0] = xc[0] if last is None else NEG
        psi = rn[0].copy()
        xb = x[:, self.blank]
        for t in range(1, Tn):
            rn[t] = np.logaddexp(rn[t - 1], phi[t - 1]) + xc[t]
            rb[t] = np.logaddexp(rb[t - 1], rn[t - 1]) + xb[t]
            psi = np.logaddexp(psi, phi[t - 1] + xc[t])
        eos = cands == self.eos
        if eos.any(): psi[eos] = both[-1]
        return psi, rn.T, rb.T


# ---------------------------------------------------------------- joint beam search
def word_state(tok, math, word):
    """Advance (math mode, current text word). Returns (math, word, finished_word or None)."""
    if tok == '$':
        return (not math), '', (word or None)
    if math: return math, word, None
    if re.fullmatch(r'[A-Za-z]+', tok): return math, word + tok, None
    return math, '', (word or None)


@torch.no_grad()
def joint_beam(model, mem, mm, vocab, idx, k=5, w=0.3, oov=0.0, beta=0.0, lex=None, cand=12, max_len=220):
    bos, eos = idx['<bos>'], idx['<eos>']
    x = F.log_softmax(model.ctc(mem)[0].float(), -1).cpu().numpy().astype(np.float64)
    ctc = CTCPrefix(x, 0, eos)
    # hyp: (tokens, att_logp, ctc_state, oov_count, math, word)
    alive = [([bos], 0.0, ctc.initial(), 0, False, '')]
    done = []
    def total(att, psi, n_oov, L): return (1 - w) * att + w * psi - oov * n_oov + beta * L
    for step in range(max_len):
        Y = torch.tensor([h[0] for h in alive], device=mem.device); n = len(alive)
        lp = F.log_softmax(model.decode(mem.expand(n, -1, -1), mm.expand(n, -1), Y)[:, -1].float(), -1).cpu().numpy()
        new = []
        for (toks, att, st, n_oov, math, word), l in zip(alive, lp):
            cands = np.argsort(-l)[:cand]
            if eos not in cands: cands = np.append(cands, eos)
            cands = np.array([c for c in cands if c != bos and c != 3])
            psi, rn, rb = ctc.extend(st, None if len(toks) == 1 else toks[-1], cands)
            for j, c in enumerate(cands):
                c = int(c); a2 = att + float(l[c])
                if c == eos:
                    fin = word if (word and not math) else None
                    o2 = n_oov + (1 if (lex is not None and fin and len(fin) >= 2 and fin.lower() not in lex) else 0)
                    done.append((toks[1:], total(a2, psi[j], o2, len(toks))))
                    continue
                m2, w2, fin = word_state(vocab[c], math, word)
                o2 = n_oov + (1 if (lex is not None and fin and len(fin) >= 2 and fin.lower() not in lex) else 0)
                new.append((toks + [c], a2, (rn[j], rb[j], psi[j]), o2, m2, w2, total(a2, psi[j], o2, len(toks))))
        new.sort(key=lambda h: -h[-1])
        alive = [h[:-1] for h in new[:k]]
        if not alive: break
        best_done = max((s for _, s in done), default=-1e18)
        best_alive = new[0][-1] + beta * (max_len - step)
        if len(done) >= k and best_alive < best_done: break
    if not done: done = [(h[0][1:], 0.0) for h in alive]
    return max(done, key=lambda d: d[1])[0]


def decode_all(model, mems, vocab, idx, **kw):
    out = []
    for mem, mm in mems:
        toks = joint_beam(model, mem, mm, vocab, idx, **kw)
        out.append(''.join(vocab[t] for t in toks if t > 3))
    return out


def main():
    ap = argparse.ArgumentParser(); sub = ap.add_subparsers(dest='cmd')
    p = sub.add_parser('lexicon'); p.add_argument('--min-count', type=int, default=2)
    for name in ('tune', 'eval'):
        p = sub.add_parser(name); p.add_argument('ckpt'); p.add_argument('--beam', type=int, default=5)
        p.add_argument('--split', default='val' if name == 'tune' else 'test'); p.add_argument('--limit', type=int, default=0)
        if name == 'tune':
            p.add_argument('--ws', type=float, nargs='+', default=[0.3]); p.add_argument('--oovs', type=float, nargs='+', default=[0.0])
            p.add_argument('--betas', type=float, nargs='+', default=[0.0])
        else:
            p.add_argument('--w', type=float, default=0.3); p.add_argument('--oov', type=float, default=0.0)
            p.add_argument('--beta', type=float, default=0.0)
    a = ap.parse_args()
    if a.cmd == 'lexicon': return cmd_lexicon(a)
    if a.cmd not in ('tune', 'eval'): return ap.print_help()
    model, vocab, idx = T.load_model(a.ckpt); lex = load_lexicon() if os.path.exists(LEX) else None
    items = T.load_ours(a.split)
    if a.limit: items = items[:a.limit]
    its = [(l, s) for l, s, _ in items]; refs = [l for l, _ in its]; mems = T.encode_items(model, its)
    if a.cmd == 'tune':
        res = []
        for w in a.ws:
            for o in a.oovs:
                for b in a.betas:
                    t0 = time.time()
                    sc = D.scores(decode_all(model, mems, vocab, idx, k=a.beam, w=w, oov=o, beta=b, lex=lex), refs)
                    res.append((sc['cer'], w, o, b)); print(f'w {w} oov {o} beta {b} {sc} {time.time() - t0:.0f}s', flush=True)
        print('best', min(res))
    else:
        out = decode_all(model, mems, vocab, idx, k=a.beam, w=a.w, oov=a.oov, beta=a.beta, lex=lex)
        sc = D.scores(out, refs); print(a.split, sc)
        dst = os.path.splitext(a.ckpt)[0] + f'-{a.split}-joint-predictions.json'
        json.dump({'scores': sc, 'settings': {'w': a.w, 'oov': a.oov, 'beta': a.beta, 'beam': a.beam},
                   'rows': [{'key': k, 'ref': l, 'pred': p} for (l, _, k), p in zip(items, out)]}, open(dst, 'w'), indent=1, ensure_ascii=False)
        print('wrote', dst)


if __name__ == '__main__':
    main()

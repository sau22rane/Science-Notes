#!/usr/bin/env python3
"""Spell correction for the text parts of recognised lines (maths inside $...$ is never touched).

Noisy-channel, word level:
  score(w | prev) = log P(w | prev)  [bigram, add-k backed off to unigram]  - mu * edits(word, w)
A word is replaced only when it is not in the dictionary (or a split into two dictionary words
explains it better) and the best candidate beats keeping it by a margin.

  build                     -> models/lm/spell.json (word counts + bigram counts) from the
                               Vault PDFs + your notes (models/lm/corpus.txt) + train labels
  eval <predictions.json>   CER before/after on a predictions file; --mu / --lam grid
Run: ~/.venvs/ml/bin/python tools/hw_spell.py build
"""
import argparse, collections, json, math, os, re, sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import hw_data as D
import hw_train as T

SPELL = os.path.join(T.MODELS, 'lm', 'spell.json')
WORD = re.compile(r"[A-Za-z]+")


def text_words(line):
    """Words of a LaTeX line outside $...$ and outside \\commands, lower-cased."""
    t = re.sub(r'\$[^$]*\$', ' ', line); t = re.sub(r'\\[A-Za-z]+', ' ', t)
    return [w.lower() for w in WORD.findall(t)]


def cmd_build(a):
    uni, bi = collections.Counter(), collections.Counter()
    def add(line, weight=1):
        ws = text_words(line)
        for w in ws: uni[w] += weight
        for p, w in zip(['<s>'] + ws, ws): bi[p + ' ' + w] += weight
    for row in open(os.path.join(T.MODELS, 'lm', 'corpus.txt'), encoding='utf-8'):
        src, line = row.rstrip('\n').split('\t', 1)
        if src in ('pdf', 'notes'): add(line)
    for lab, _, _ in T.load_ours('train'): add(lab, 3)
    uni = {w: n for w, n in uni.items() if n >= a.min_count and (len(w) > 1 or w in ('a', 'i'))}
    bi = {k: n for k, n in bi.items() if n >= 2 and all(x in uni or x == '<s>' for x in k.split(' '))}
    json.dump({'uni': uni, 'bi': bi}, open(SPELL, 'w'))
    print(len(uni), 'words,', len(bi), 'word pairs ->', SPELL, '%.1f MB' % (os.path.getsize(SPELL) / 1e6))


def edits(a, b, cap=3):
    """Damerau-Levenshtein distance (adjacent swaps count 1), stops early past cap."""
    if abs(len(a) - len(b)) > cap: return cap + 1
    prev2, prev = None, list(range(len(b) + 1))
    for i in range(1, len(a) + 1):
        cur = [i] + [0] * len(b)
        for j in range(1, len(b) + 1):
            c = 0 if a[i - 1] == b[j - 1] else 1
            cur[j] = min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + c)
            if prev2 is not None and i > 1 and j > 1 and a[i - 1] == b[j - 2] and a[i - 2] == b[j - 1]:
                cur[j] = min(cur[j], prev2[j - 2] + 1)
        if min(cur) > cap: return cap + 1
        prev2, prev = prev, cur
    return prev[-1]


class Speller:
    def __init__(self, path=SPELL, mu=2.5, lam=0.5, margin=1.0, first=1.0):
        d = json.load(open(path)); self.uni = d['uni']; self.bi = d['bi']
        self.N = sum(self.uni.values()); self.mu, self.lam, self.margin, self.first = mu, lam, margin, first
        self.prev_count = collections.Counter()
        for k, n in self.bi.items(): self.prev_count[k.split(' ')[0]] += n
        self.by_len = collections.defaultdict(list)
        for w in self.uni: self.by_len[len(w)].append(w)

    def lp(self, w, prev):
        pu = (self.uni.get(w, 0) + 0.1) / (self.N + 0.1 * len(self.uni))
        pc = self.prev_count.get(prev, 0)
        pb = self.bi.get(prev + ' ' + w, 0) / pc if pc else 0.0
        return math.log(self.lam * pb + (1 - self.lam) * pu)

    def best(self, word, prev):
        """Corrected form of one lower-case word (may be two words)."""
        if word in self.uni or len(word) < 3: return word
        cap = 1 if len(word) <= 4 else 2
        keep = self.lp(word, prev) - self.margin
        cands = []
        for L in range(len(word) - cap, len(word) + cap + 1):
            for w in self.by_len.get(L, ()):
                e = edits(word, w, cap)
                if e <= cap:
                    e += self.first * (w[0] != word[0])   # first letters are usually written clearly
                    cands.append((self.lp(w, prev) - self.mu * e, w))
        for i in range(1, len(word)):      # glued words: "aphoton" -> "a photon"
            l, r = word[:i], word[i:]
            if l in self.uni and r in self.uni and (len(l) > 1 or l in ('a', 'i')) and len(r) > 1:
                cands.append((self.lp(l, prev) + self.lp(r, l) - self.mu * 0.5, l + ' ' + r))
        if not cands: return word
        s, w = max(cands)
        return w if s > keep else word

    def correct(self, line):
        """Fix words outside $...$; keeps capitalisation and everything else as it was."""
        out, pos, prev = [], 0, '<s>'
        for m in re.finditer(r'\$[^$]*\$|\\[A-Za-z]+|[A-Za-z]+', line):
            tok = m.group(0)
            out.append(line[pos:m.start()]); pos = m.end()
            if tok[0] in '$\\': out.append(tok); continue
            w = self.best(tok.lower(), prev)
            if w != tok.lower():
                if tok[0].isupper(): w = w[0].upper() + w[1:]
            else: w = tok
            out.append(w); prev = w.split(' ')[-1].lower()
        out.append(line[pos:])
        return ''.join(out)


def cmd_eval(a):
    rows = json.load(open(a.preds))['rows']
    refs = [r['ref'] for r in rows]; preds = [r['pred'] for r in rows]
    base = D.scores(preds, refs); print('before', base)
    res = []
    for mu in a.mus:
        for lam in a.lams:
            for mg in a.margins:
                sp = Speller(mu=mu, lam=lam, margin=mg)
                out = [sp.correct(p) for p in preds]
                sc = D.scores(out, refs); res.append((sc['cer'], mu, lam, mg))
                print(f'mu {mu} lam {lam} margin {mg}', sc, flush=True)
    print('best', min(res))
    if a.show:
        sp = Speller(mu=min(res)[1], lam=min(res)[2], margin=min(res)[3])
        for p, r in zip(preds, refs):
            c = sp.correct(p)
            if c != p: print('  pred:', p, '\n  fix :', c, '\n  ref :', r)


if __name__ == '__main__':
    ap = argparse.ArgumentParser(); sub = ap.add_subparsers(dest='cmd')
    p = sub.add_parser('build'); p.add_argument('--min-count', type=int, default=2)
    p = sub.add_parser('eval'); p.add_argument('preds')
    p.add_argument('--mus', type=float, nargs='+', default=[2.5]); p.add_argument('--lams', type=float, nargs='+', default=[0.5])
    p.add_argument('--margins', type=float, nargs='+', default=[1.0]); p.add_argument('--show', action='store_true')
    a = ap.parse_args()
    {'build': cmd_build, 'eval': cmd_eval}[a.cmd](a)

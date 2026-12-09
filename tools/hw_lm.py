#!/usr/bin/env python3
"""Domain language model for shallow fusion with the stroke -> LaTeX model.

  corpus   build models/lm/corpus.txt from your Vault notes (.tex, .md) and PDFs (read only),
           in the same line format as the labels (text mode, inline $...$, canonical), plus your
           train labels and a sample of MathWriting labels. Lines overlapping val/test labels
           (any shared 20-character span) are dropped.
  train    train hw_model.TokenLM on it -> models/lm/best.pt (picked by loss on val labels)

Run: ~/.venvs/ml/bin/python tools/hw_lm.py corpus|train
"""
import argparse, collections, glob, hashlib, math, os, random, re, subprocess, sys, time, unicodedata
import numpy as np
import torch
import torch.nn.functional as F

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import hw_data as D
import hw_train as T
from hw_model import TokenLM, n_params

import local_config as LC
NOTES = LC.VAULT  # the vault, from tools/local.json
OUT = os.path.join(T.MODELS, 'lm')
SKIP_DIRS = ('.venv', '.claude', '.scinotes', '.stfolder', '.stversions', '.obsidian', 'Handwritten', 'figs', '.git')
MAX_TOK = 160

# unicode maths -> LaTeX (after NFKC, which already folds ligatures and maths-italic letters)
UMAP = {
    'α': r'\alpha', 'β': r'\beta', 'γ': r'\gamma', 'δ': r'\delta', 'ε': r'\epsilon', 'ϵ': r'\epsilon', 'ζ': r'\zeta',
    'η': r'\eta', 'θ': r'\theta', 'ϑ': r'\vartheta', 'ι': r'\iota', 'κ': r'\kappa', 'λ': r'\lambda', 'μ': r'\mu', 'µ': r'\mu',
    'ν': r'\nu', 'ξ': r'\xi', 'π': r'\pi', 'ρ': r'\rho', 'σ': r'\sigma', 'τ': r'\tau', 'υ': r'\upsilon', 'φ': r'\phi',
    'ϕ': r'\phi', 'χ': r'\chi', 'ψ': r'\psi', 'ω': r'\omega', 'Γ': r'\Gamma', 'Δ': r'\Delta', '∆': r'\Delta', 'Θ': r'\Theta',
    'Λ': r'\Lambda', 'Ξ': r'\Xi', 'Π': r'\Pi', 'Σ': r'\Sigma', 'Φ': r'\Phi', 'Ψ': r'\Psi', 'Ω': r'\Omega', 'Ω': r'\Omega',
    '⟩': r'\rangle', '⟨': r'\langle', '〉': r'\rangle', '〈': r'\langle', '∈': r'\in', '∉': r'\notin', '√': r'\sqrt',
    '·': r'\cdot', '⋅': r'\cdot', '→': r'\rightarrow', '←': r'\leftarrow', '↔': r'\leftrightarrow', '⇒': r'\Rightarrow',
    '⇔': r'\Leftrightarrow', '↦': r'\mapsto', '∗': '*', '†': r'\dagger', '′': "'", '⊗': r'\otimes', '⊕': r'\oplus',
    '≤': r'\le', '≥': r'\ge', '≠': r'\ne', '≈': r'\approx', '≡': r'\equiv', '∼': r'\sim', '≃': r'\simeq', '≅': r'\cong',
    '∝': r'\propto', '∂': r'\partial', '∇': r'\nabla', '×': r'\times', '±': r'\pm', '∓': r'\mp', '∞': r'\infty',
    '∑': r'\sum', '∏': r'\prod', '∫': r'\int', '∮': r'\oint', 'ħ': r'\hbar', '⊂': r'\subset', '⊆': r'\subseteq',
    '∪': r'\cup', '∩': r'\cap', '∀': r'\forall', '∃': r'\exists', '¬': r'\neg', '∧': r'\wedge', '∨': r'\vee',
    '⊥': r'\perp', '∅': r'\emptyset', '≪': r'\ll', '≫': r'\gg', '∘': r'\circ', '÷': r'\div', 'ℓ': r'\ell',
    '−': '-', '∶': ':',
}
PLAIN = {'’': "'", '‘': "'", '“': '"', '”': '"', '–': '-', '—': '-', '…': '...', '•': '', '\u00a0': ' '}


def unicode_line(s):
    """One PDF text line -> label-style line: math symbols become LaTeX inside $...$ spans."""
    s = ''.join(PLAIN.get(c, c) for c in s)
    s = unicodedata.normalize('NFKC', s)
    s = re.sub(r'[\u0300-\u036f]', '', s)          # combining accents (hats/bars lost in extraction)
    words, out, span = s.split(), [], []
    for w in words:
        if any(c in UMAP for c in w) or re.fullmatch(r'[=+<>^_|]+', w):
            t = ''.join((UMAP[c] + (' ' if UMAP[c][-1].isalpha() and UMAP[c].startswith('\\') else '')) if c in UMAP else c for c in w)
            span.append(t.strip())
        else:
            if span: out.append('$' + ' '.join(span) + '$'); span = []
            out.append(w)
    if span: out.append('$' + ' '.join(span) + '$')
    line = ' '.join(out)
    return line if all(ord(c) < 128 for c in line) else None


def prose_ok(line, min_words=4):
    """Keep PDF lines that read as text (equation fragments extract as garbage)."""
    plain = re.sub(r'\$[^$]*\$', ' ', line)
    words = plain.split()
    real = [w for w in words if re.fullmatch(r"[A-Za-z][a-z'\-]*[.,;:]?", w)]
    return len(words) >= min_words and len(real) >= 0.7 * len(words)


def tex_lines(text):
    """User LaTeX (.tex) / Markdown with LaTeX -> label-style lines."""
    text = re.sub(r'(?<!\\)%.*', '', text)
    text = re.sub(r'\\documentclass.*?\\begin\{document\}', '', text, flags=re.S)
    out = []
    def display(body):
        for row in re.split(r'\\\\', body):
            row = re.sub(r'\\(label|tag|nonumber|notag)\{?[^}\s]*\}?', '', row).replace('&', ' ').strip()
            row = re.sub(r'\\(begin|end)\{(aligned|split|gathered|cases)\}', '', row).strip()
            if row: out.append('\x00$' + ' '.join(row.split()) + '$')
        return '\n'
    env = r'(align|equation|gather|multline|eqnarray)\*?'
    text = re.sub(r'\\begin\{' + env + r'\}(.*?)\\end\{\1\*?\}', lambda m: display(m.group(2)), text, flags=re.S)
    text = re.sub(r'\\\[(.*?)\\\]', lambda m: display(m.group(1)), text, flags=re.S)
    text = re.sub(r'\$\$(.*?)\$\$', lambda m: display(m.group(1)), text, flags=re.S)
    text = re.sub(r'\\(sub)*section\*?\{([^}]*)\}', r'\2', text)
    text = re.sub(r'\\(textit|textbf|emph|underline|texttt)\{([^}]*)\}', r'\2', text)
    text = re.sub(r'\\(addcontentsline|label|ref|cite|includegraphics|usepackage|newcommand|input|caption)(\[[^]]*\])?\{[^}]*\}(\{[^}]*\})*', '', text)
    text = re.sub(r'\\(begin|end)\{[^}]*\}(\[[^]]*\])?', '', text)
    text = re.sub(r'\\(newpage|newline|itshape|noindent|item|centering|maketitle|hline|vspace\{[^}]*\})', ' ', text)
    text = re.sub(r'\\\((.*?)\\\)', r'$\1$', text)
    for raw in text.split('\n'):
        if raw.startswith('\x00'): continue
        s = re.sub(r'^\s*(#+|[-*+]|\d+\.|>)\s+', '', raw)                 # markdown structure
        s = re.sub(r'\*\*|__|`|\*(?=\S)|(?<=\S)\*', '', s)
        s = re.sub(r'\[([^\]]*)\]\([^)]*\)', r'\1', s)
        if s.count('&') >= 2 and '$' not in s: continue                   # stray tabular rows
        s = ' '.join(s.split())
        if s and s.count('$') % 2 == 0: out.append(s)
    return [map_unicode(l.lstrip('\x00')) for l in out]


def map_unicode(line):
    """Unicode maths in Markdown notes -> LaTeX: inside $...$ just the command, outside wrapped in $...$."""
    line = unicodedata.normalize('NFKC', ''.join(PLAIN.get(c, c) for c in line))
    parts = line.split('$')
    for i, part in enumerate(parts):
        f = (lambda c: UMAP[c] + ' ') if i % 2 else (lambda c: '$' + UMAP[c] + '$')
        parts[i] = ''.join(f(c) if c in UMAP else c for c in part)
    return '$'.join(parts)


def chunk(toks):
    """Split long token lines at spaces outside maths into <= MAX_TOK pieces (handwritten lines are short)."""
    if len(toks) <= MAX_TOK: return [toks]
    out, cur, math, cut = [], [], False, -1
    for t in toks:
        cur.append(t)
        if t == '$': math = not math
        if t == ' ' and not math: cut = len(cur)
        if len(cur) >= MAX_TOK:
            if cut <= 0: return out            # a single huge formula: drop the rest
            out.append(cur[:cut - 1]); cur = cur[cut:]; cut = -1
    if cur: out.append(cur)
    return out


def cmd_corpus(a):
    os.makedirs(OUT, exist_ok=True)
    vocab, idx = T.load_vocab()
    lines, stats = [], collections.Counter()
    seen = set()
    def walk(pat):
        for f in sorted(glob.glob(os.path.join(NOTES, '**', pat), recursive=True)):
            rel = os.path.relpath(f, NOTES)
            if any(p in SKIP_DIRS for p in rel.split(os.sep)) or '(LaTeX)' in rel or 'backup' in rel: continue
            yield f, rel
    for ext in ('*.tex', '*.md'):
        for f, rel in walk(ext):
            for l in tex_lines(open(f, errors='ignore').read()):
                lines.append(('notes', l))
    for ext in ('*.pdf', '*.PDF'):
        for f, rel in walk(ext):
            txt = subprocess.run(['pdftotext', '-q', '-enc', 'UTF-8', f, '-'], capture_output=True, text=True).stdout
            h = hashlib.md5(re.sub(r'\s+', '', txt)[:200000].encode()).hexdigest()
            if h in seen or len(txt) < 1000: stats['pdf_dup_or_empty'] += 1; continue
            seen.add(h); stats['pdfs'] += 1
            for raw in txt.split('\n'):
                l = unicode_line(raw)
                if l and prose_ok(l): lines.append(('pdf', l))
    # leakage guard: drop anything sharing a 20-char span with a val/test label
    grams = set()
    for sp in ('val', 'test'):
        for lab, _, _ in T.load_ours(sp):
            c = re.sub(r'\s+', '', lab)
            grams.update(c[i:i + 20] for i in range(len(c) - 19))
    out = []
    for src, l in lines:
        l = D.canonical(l)
        c = re.sub(r'\s+', '', l)
        if len(c) < 8: continue
        if any(c[i:i + 20] in grams for i in range(len(c) - 19)): stats['leak_dropped'] += 1; continue
        toks = D.tokenize(l)
        if sum(t not in idx for t in toks) > 0.02 * len(toks): stats['unk_dropped'] += 1; continue
        for ch in chunk(toks):
            out.append((src, ''.join(ch))); stats[src] += 1
    train_labels = [lab for lab, _, _ in T.load_ours('train')]
    mw = [lab for lab, _ in T.load_mw('train')]; random.Random(0).shuffle(mw)
    out += [('labels', l) for l in train_labels * a.label_repeat] + [('mathwriting', l) for l in mw[:a.mw]]
    stats['labels'] = len(train_labels) * a.label_repeat; stats['mathwriting'] = min(a.mw, len(mw))
    random.Random(1).shuffle(out)
    with open(os.path.join(OUT, 'corpus.txt'), 'w') as fh:
        for src, l in out: fh.write(f'{src}\t{l}\n')
    ntok = sum(len(D.tokenize(l)) + 2 for _, l in out)
    print(dict(stats), '| lines', len(out), '| tokens %.1fM' % (ntok / 1e6))


def batches(seqs, budget, rng):
    order = sorted(range(len(seqs)), key=lambda i: len(seqs[i]) + rng.random() * 8)
    groups, cur, mx = [], [], 0
    for i in order:
        L = len(seqs[i])
        if cur and max(mx, L) * (len(cur) + 1) > budget: groups.append(cur); cur, mx = [], 0
        cur.append(i); mx = max(mx, L)
    if cur: groups.append(cur)
    rng.shuffle(groups)
    for g in groups:
        L = -(-max(len(seqs[i]) for i in g) // 16) * 16
        Y = np.zeros((len(g), L), np.int64)
        for k, i in enumerate(g): Y[k, :len(seqs[i])] = seqs[i]
        yield torch.from_numpy(Y)


def lm_loss(lm, Y, smoothing=0.0):
    Y = Y.to(T.DEV); lo = lm(Y[:, :-1])
    return F.cross_entropy(lo.reshape(-1, lo.shape[-1]), Y[:, 1:].reshape(-1), ignore_index=0, label_smoothing=smoothing)


@torch.no_grad()
def val_loss(lm, seqs):
    lm.eval(); tot = n = 0
    for Y in batches(seqs, 16000, random.Random(0)):
        k = int((Y[:, 1:] != 0).sum()); tot += lm_loss(lm, Y).item() * k; n += k
    lm.train(); return tot / n


def cmd_train(a):
    vocab, idx = T.load_vocab()
    rows = [l.rstrip('\n').split('\t', 1) for l in open(os.path.join(OUT, 'corpus.txt'))]
    seqs = [T.encode(l, idx) for _, l in rows]
    val = [T.encode(lab, idx) for lab, _, _ in T.load_ours('val')]
    torch.manual_seed(a.seed); rng = random.Random(a.seed)
    lm = TokenLM(len(vocab), d=a.d, layers=a.layers).to(T.DEV)
    print('LM params %.2fM' % (n_params(lm) / 1e6), 'lines', len(seqs), 'device', T.DEV, flush=True)
    opt = torch.optim.AdamW(lm.parameters(), lr=a.lr, weight_decay=0.01, betas=(0.9, 0.98))
    steps_per_ep = sum(1 for _ in batches(seqs, a.budget, random.Random(0))); total = steps_per_ep * a.epochs
    best, step, t0 = None, 0, time.time()
    log = open(os.path.join(OUT, 'log.txt'), 'a')
    def check(tag):
        nonlocal best
        vl = val_loss(lm, val)
        msg = f'{tag} step {step} val-label loss {vl:.3f} (ppl/token {math.exp(vl):.2f}) {time.time() - t0:.0f}s'
        print(msg, flush=True); log.write(msg + '\n'); log.flush()
        if best is None or vl < best:
            best = vl; torch.save({'model': lm.state_dict(), 'd': a.d, 'layers': a.layers, 'val_loss': vl, 'step': step}, os.path.join(OUT, 'best.pt'))
        if T.DEV == 'mps': torch.mps.empty_cache()
    check('init')
    for ep in range(a.epochs):
        run = nb = 0
        for Y in batches(seqs, a.budget, rng):
            lr = a.lr * min(1.0, (step + 1) / a.warmup) * 0.5 * (1 + math.cos(math.pi * step / total))
            for g in opt.param_groups: g['lr'] = lr
            loss = lm_loss(lm, Y, 0.05)
            opt.zero_grad(); loss.backward(); torch.nn.utils.clip_grad_norm_(lm.parameters(), 1.0); opt.step()
            run += loss.item(); nb += 1; step += 1
            if T.DEV == 'mps' and step % 200 == 0: torch.mps.empty_cache()
            if step % a.log_every == 0:
                print(f'ep {ep} step {step}/{total} loss {run / nb:.3f} lr {lr:.1e} {time.time() - t0:.0f}s', flush=True)
            if step % a.eval_every == 0: check(f'ep {ep}')
        check(f'== end ep {ep}')
    print('best val-label loss', best)


def main():
    ap = argparse.ArgumentParser(); sub = ap.add_subparsers(dest='cmd')
    p = sub.add_parser('corpus'); p.add_argument('--mw', type=int, default=100000); p.add_argument('--label-repeat', type=int, default=5)
    p = sub.add_parser('train')
    p.add_argument('--epochs', type=int, default=3); p.add_argument('--lr', type=float, default=1e-3)
    p.add_argument('--budget', type=int, default=24000, help='tokens per batch'); p.add_argument('--warmup', type=int, default=500)
    p.add_argument('--d', type=int, default=256); p.add_argument('--layers', type=int, default=4)
    p.add_argument('--log-every', type=int, default=200); p.add_argument('--eval-every', type=int, default=1000)
    p.add_argument('--seed', type=int, default=0)
    a = ap.parse_args()
    {'corpus': cmd_corpus, 'train': cmd_train}.get(a.cmd, lambda _: ap.print_help())(a)


if __name__ == '__main__':
    main()

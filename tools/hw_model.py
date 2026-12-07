"""Small stroke-sequence -> LaTeX model, sized for an on-device runtime (Galaxy Tab S11, LiteRT later).

Encoder: two stride-2 Conv1d (4x subsampling) + Transformer encoder.
Decoder: Transformer decoder over LaTeX tokens, greedy decoding.
Only plain ops (conv1d, linear, layernorm, softmax attention, gelu) so a later TFLite/LiteRT
export stays straightforward. Sinusoidal positions (no learned tables tied to a max length).
"""
import math
import torch
import torch.nn as nn
import torch.nn.functional as F


def sinusoid(n, d, device):
    pos = torch.arange(n, device=device, dtype=torch.float32)[:, None]
    i = torch.arange(0, d, 2, device=device, dtype=torch.float32)
    ang = pos / torch.pow(10000.0, i / d)
    pe = torch.zeros(n, d, device=device)
    pe[:, 0::2] = torch.sin(ang); pe[:, 1::2] = torch.cos(ang)
    return pe


class Stroke2Latex(nn.Module):
    def __init__(self, vocab, d=256, heads=4, enc_layers=6, dec_layers=3, ff=1024, in_dim=3, drop=0.1):
        super().__init__()
        self.d = d
        self.inp = nn.Linear(in_dim, d)
        self.sub = nn.Sequential(
            nn.Conv1d(d, d, 5, stride=2, padding=2), nn.GELU(),
            nn.Conv1d(d, d, 5, stride=2, padding=2), nn.GELU())
        el = nn.TransformerEncoderLayer(d, heads, ff, drop, activation='gelu', batch_first=True, norm_first=True)
        self.enc = nn.TransformerEncoder(el, enc_layers, enable_nested_tensor=False)
        self.enc_norm = nn.LayerNorm(d)
        self.emb = nn.Embedding(vocab, d)
        dl = nn.TransformerDecoderLayer(d, heads, ff, drop, activation='gelu', batch_first=True, norm_first=True)
        self.dec = nn.TransformerDecoder(dl, dec_layers)
        self.dec_norm = nn.LayerNorm(d)
        self.out = nn.Linear(d, vocab)
        self.out.weight = self.emb.weight  # tied
        self.ctc = nn.Linear(d, vocab)      # CTC head on the encoder; blank = <pad> (index 0, never a target)
        nn.init.normal_(self.emb.weight, std=d ** -0.5)  # unit-scale after * sqrt(d); sane initial logits

    def encode(self, x, xmask):
        """x (B,T,3), xmask (B,T) True = padding. Returns memory (B,T',d), mem mask (B,T')."""
        h = self.inp(x).transpose(1, 2)
        h = self.sub(h).transpose(1, 2)
        m = xmask[:, ::2][:, ::2][:, :h.shape[1]]
        h = h + sinusoid(h.shape[1], self.d, h.device)
        h = self.enc(h, src_key_padding_mask=m)
        return self.enc_norm(h), m

    def decode(self, mem, mmask, y):
        L = y.shape[1]
        t = self.emb(y) * math.sqrt(self.d) + sinusoid(L, self.d, y.device)
        causal = torch.triu(torch.full((L, L), float('-inf'), device=y.device), 1)
        h = self.dec(t, mem, tgt_mask=causal, memory_key_padding_mask=mmask)
        return self.out(self.dec_norm(h))

    def forward(self, x, xmask, y_in, with_ctc=False):
        mem, mm = self.encode(x, xmask)
        out = self.decode(mem, mm, y_in)
        return (out, self.ctc(mem), mm) if with_ctc else out

    @torch.no_grad()
    def ctc_greedy(self, mem, mm):
        """Best path per sample: argmax per slice, merge repeats, drop blanks."""
        best = self.ctc(mem).argmax(-1).cpu().tolist(); lens = (~mm).sum(1).tolist()
        out = []
        for b, L in zip(best, lens):
            seq, prev = [], None
            for t in b[:L]:
                if t != prev and t != 0: seq.append(t)
                prev = t
            out.append(seq)
        return out

    @torch.no_grad()
    def greedy(self, x, xmask, bos, eos, max_len=200):
        mem, mm = self.encode(x, xmask)
        B = x.shape[0]
        y = torch.full((B, 1), bos, dtype=torch.long, device=x.device)
        done = torch.zeros(B, dtype=torch.bool, device=x.device)
        for _ in range(max_len):
            nxt = self.decode(mem, mm, y)[:, -1].argmax(-1)
            nxt = torch.where(done, torch.full_like(nxt, eos), nxt)
            y = torch.cat([y, nxt[:, None]], 1)
            done |= nxt == eos
            if done.all(): break
        return y[:, 1:]


    @torch.no_grad()
    def beam(self, mem, mm, bos, eos, k=5, max_len=220, lm=None, lam=0.0, beta=0.0, dollar=None):
        """Beam search for ONE sample. mem (1,T',d), mm (1,T'). Optional shallow fusion:
        score = log p(hw) + lam * log p(lm), ranked at the end with + beta per token.
        Returns the best token list (without bos/eos)."""
        dev = mem.device
        alive = [([bos], 0.0)]
        done = []
        for _ in range(max_len):
            Y = torch.tensor([t for t, _ in alive], device=dev)
            n = len(alive)
            lp = F.log_softmax(self.decode(mem.expand(n, -1, -1), mm.expand(n, -1), Y)[:, -1].float(), -1)
            if lm is not None and lam:
                w = torch.full((n, 1), lam, device=dev)
                if dollar is not None:   # fuse only in text mode: the LM is weak on maths
                    w = w * ((Y == dollar).sum(1, keepdim=True) % 2 == 0)
                lp = lp + w * lm.next_logprobs(Y)
            sc = torch.tensor([s for _, s in alive], device=dev)[:, None] + lp
            top = sc.flatten().topk(min(2 * k, sc.numel()))
            V = lp.shape[1]; nxt = []
            for v, i in zip(top.values.tolist(), top.indices.tolist()):
                b, t = divmod(i, V)
                toks = alive[b][0] + [t]
                if t == eos: done.append((toks[1:-1], v))
                else: nxt.append((toks, v))
                if len(nxt) == k: break
            alive = nxt
            if not alive: break
            best_done = max((s + beta * len(t) for t, s in done), default=-1e9)
            # alive scores only fall (log probs <= 0, beta bonus bounded by the remaining length)
            if len(done) >= k and max(s for _, s in alive) + beta * max_len < best_done: break
        if not done: done = [(t[1:], s) for t, s in alive]
        return max(done, key=lambda d: d[1] + beta * len(d[0]))[0]


class TokenLM(nn.Module):
    """Small causal Transformer LM over the same LaTeX token vocab (text only), for shallow fusion."""
    def __init__(self, vocab, d=256, heads=4, layers=3, ff=1024, drop=0.1):
        super().__init__()
        self.d = d
        self.emb = nn.Embedding(vocab, d)
        el = nn.TransformerEncoderLayer(d, heads, ff, drop, activation='gelu', batch_first=True, norm_first=True)
        self.body = nn.TransformerEncoder(el, layers, enable_nested_tensor=False)
        self.norm = nn.LayerNorm(d)
        self.out = nn.Linear(d, vocab)
        self.out.weight = self.emb.weight
        nn.init.normal_(self.emb.weight, std=d ** -0.5)

    def forward(self, y):
        L = y.shape[1]
        t = self.emb(y) * math.sqrt(self.d) + sinusoid(L, self.d, y.device)
        causal = torch.triu(torch.full((L, L), float('-inf'), device=y.device), 1)
        return self.out(self.norm(self.body(t, mask=causal)))

    @torch.no_grad()
    def next_logprobs(self, y):
        return F.log_softmax(self(y)[:, -1].float(), -1)


def n_params(m):
    return sum(p.numel() for p in m.parameters())

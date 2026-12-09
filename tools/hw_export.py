#!/usr/bin/env python3
"""Export a Stroke2Latex checkpoint to ONNX for the Android app (ONNX Runtime).

  export <ckpt> [--out DIR]   -> DIR/hw_encoder.onnx, DIR/hw_decoder.onnx, DIR/hw_vocab.json
  check  <ckpt> [--out DIR]   compare ONNX Runtime with PyTorch on some test lines

encoder: x (1,T,3) float32 [dx, dy, pen_up]  ->  ctc_logp (1,T',V), cross_k, cross_v (NL,H,T',dh)
         (each decoder layer's cross-attention keys/values over the encoder output, computed once)
step:    tok (B,) int64, pos (1,) int64, self_k, self_v (NL,B,H,P,dh), cross_k, cross_v
         ->  logp (B,V), new_k, new_v (NL,B,H,P+1,dh)
One token per call with a self-attention cache, so a line costs O(L) decoder work instead of
re-running the whole prefix for every beam at every step (that was ~98% of the time on the Tab).
Batch 1 on the encoder, so there is no padding mask.

Run: ~/.venvs/ml/bin/python tools/hw_export.py export training-data/models/ft-samsung-ctc/best.pt
"""
import argparse, json, os, sys
import numpy as np
import torch
import torch.nn.functional as F

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import hw_data as D
import hw_train as T
from hw_model import Stroke2Latex, sinusoid

DEFAULT_OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'android-app', 'app', 'src', 'main', 'assets', 'hw')


def mha(attn, q_in, kv_in, mask=None):
    """nn.MultiheadAttention (batch_first, eval) written out with plain ops so the export has no
    fused kernels or shape checks."""
    d = q_in.shape[-1]; H = attn.num_heads; dh = d // H
    W, b = attn.in_proj_weight, attn.in_proj_bias
    q = F.linear(q_in, W[:d], b[:d]); k = F.linear(kv_in, W[d:2 * d], b[d:2 * d]); v = F.linear(kv_in, W[2 * d:], b[2 * d:])
    B = q_in.shape[0]
    q = q.reshape(B, -1, H, dh).transpose(1, 2); k = k.reshape(B, -1, H, dh).transpose(1, 2); v = v.reshape(B, -1, H, dh).transpose(1, 2)
    s = q @ k.transpose(-1, -2) / (dh ** 0.5)
    if mask is not None: s = s + mask
    o = (torch.softmax(s, -1) @ v).transpose(1, 2).reshape(B, -1, d)
    return attn.out_proj(o)


def ff(l, x):
    return l.linear2(F.gelu(l.linear1(x)))


class Enc(torch.nn.Module):
    def __init__(self, m):
        super().__init__(); self.m = m

    def forward(self, x):
        m = self.m
        h = m.inp(x).transpose(1, 2)
        h = m.sub(h).transpose(1, 2)
        h = h + sinusoid(h.shape[1], m.d, h.device)
        for l in m.enc.layers:
            z = l.norm1(h); h = h + mha(l.self_attn, z, z)
            h = h + ff(l, l.norm2(h))
        h = m.enc_norm(h)
        return h, F.log_softmax(m.ctc(h), -1)


class EncX(torch.nn.Module):
    """Encoder plus each decoder layer's cross-attention K/V over its output."""
    def __init__(self, m):
        super().__init__(); self.e = Enc(m); self.m = m

    def forward(self, x):
        mem, ctc = self.e(x)
        d = mem.shape[-1]; ks, vs = [], []
        for l in self.m.dec.layers:
            a = l.multihead_attn; H = a.num_heads; dh = d // H; W, b = a.in_proj_weight, a.in_proj_bias
            ks.append(F.linear(mem[0], W[d:2 * d], b[d:2 * d]).reshape(-1, H, dh).transpose(0, 1))
            vs.append(F.linear(mem[0], W[2 * d:], b[2 * d:]).reshape(-1, H, dh).transpose(0, 1))
        return ctc, torch.stack(ks), torch.stack(vs)


class Step(torch.nn.Module):
    """One decoder step with a self-attention cache (same maths as Dec, the pre-norm layers)."""
    def __init__(self, m):
        super().__init__(); self.m = m
        self.register_buffer('pe', sinusoid(512, m.d, 'cpu'))

    def forward(self, tok, pos, self_k, self_v, cross_k, cross_v):
        m = self.m; d = m.d
        h = m.emb(tok)[:, None] * (d ** 0.5) + self.pe[pos][None]          # (B,1,d)
        B = h.shape[0]; nk, nv = [], []
        for i, l in enumerate(m.dec.layers):
            a = l.self_attn; H = a.num_heads; dh = d // H; W, b = a.in_proj_weight, a.in_proj_bias
            z = l.norm1(h)
            q = F.linear(z, W[:d], b[:d]).reshape(B, 1, H, dh).transpose(1, 2)
            k = torch.cat([self_k[i], F.linear(z, W[d:2 * d], b[d:2 * d]).reshape(B, 1, H, dh).transpose(1, 2)], 2)
            v = torch.cat([self_v[i], F.linear(z, W[2 * d:], b[2 * d:]).reshape(B, 1, H, dh).transpose(1, 2)], 2)
            nk.append(k); nv.append(v)
            o = (torch.softmax(q @ k.transpose(-1, -2) / (dh ** 0.5), -1) @ v).transpose(1, 2).reshape(B, 1, d)
            h = h + a.out_proj(o)
            c = l.multihead_attn; W2, b2 = c.in_proj_weight, c.in_proj_bias
            q = F.linear(l.norm2(h), W2[:d], b2[:d]).reshape(B, 1, H, dh).transpose(1, 2)
            o = (torch.softmax(q @ cross_k[i].transpose(-1, -2)[None] / (dh ** 0.5), -1) @ cross_v[i][None]).transpose(1, 2).reshape(B, 1, d)
            h = h + c.out_proj(o)
            h = h + ff(l, l.norm3(h))
        return F.log_softmax(m.out(m.dec_norm(h[:, -1])), -1), torch.stack(nk), torch.stack(nv)


class Dec(torch.nn.Module):
    def __init__(self, m):
        super().__init__(); self.m = m

    def forward(self, mem, y):
        m = self.m
        L = y.shape[1]
        h = m.emb(y) * (m.d ** 0.5) + sinusoid(L, m.d, y.device)
        causal = torch.triu(torch.full((L, L), -1e9, device=y.device), 1)
        for l in m.dec.layers:
            z = l.norm1(h); h = h + mha(l.self_attn, z, z, causal)
            h = h + mha(l.multihead_attn, l.norm2(h), mem)
            h = h + ff(l, l.norm3(h))
        return F.log_softmax(m.out(m.dec_norm(h[:, -1])), -1)


def load(ckpt):
    ck = torch.load(ckpt, map_location='cpu'); vocab = ck['vocab']
    m = Stroke2Latex(len(vocab)); m.load_state_dict(ck['model'], strict=False); m.eval()
    return m, vocab


def featurise(strokes):
    x = T.featurise(D.normalise(strokes), None); x[:, :2] = np.clip(x[:, :2], -8, 8)
    return x.astype(np.float32)


def cmd_export(a):
    m, vocab = load(a.ckpt); os.makedirs(a.out, exist_ok=True)
    enc, step = EncX(m).eval(), Step(m).eval()
    x = torch.randn(1, 400, 3)
    with torch.no_grad(): _, ck, cv = enc(x)
    NL, H, Tm, dh = ck.shape
    # grad stays on: under no_grad, eval transformer layers take PyTorch's fused fast path, which ONNX can't export
    torch.onnx.export(enc, (x,), os.path.join(a.out, 'hw_encoder.onnx'), input_names=['x'], output_names=['ctc_logp', 'cross_k', 'cross_v'],
                      dynamic_axes={'x': {1: 'T'}, 'ctc_logp': {1: 'Tm'}, 'cross_k': {2: 'Tm'}, 'cross_v': {2: 'Tm'}}, opset_version=18, dynamo=True)
    B, P = 5, 4
    args = (torch.ones(B, dtype=torch.long), torch.tensor([P]), torch.randn(NL, B, H, P, dh), torch.randn(NL, B, H, P, dh), ck.detach(), cv.detach())
    torch.onnx.export(step, args, os.path.join(a.out, 'hw_step.onnx'),
                      input_names=['tok', 'pos', 'self_k', 'self_v', 'cross_k', 'cross_v'], output_names=['logp', 'new_k', 'new_v'],
                      dynamic_shapes=(lambda Bd, Pd, Td: ({0: Bd}, None, {1: Bd, 3: Pd}, {1: Bd, 3: Pd}, {2: Td}, {2: Td}))(
                          torch.export.Dim('B', min=1, max=64), torch.export.Dim('P', min=0, max=500), torch.export.Dim('Tm', min=1, max=5000)),
                      opset_version=18, dynamo=True)
    import onnx
    for f in ('hw_encoder.onnx', 'hw_step.onnx'):   # one file each (no .data side files)
        pth = os.path.join(a.out, f); onnx.save_model(onnx.load(pth), pth, save_as_external_data=False)
        if os.path.exists(pth + '.data'): os.remove(pth + '.data')
    old = os.path.join(a.out, 'hw_decoder.onnx')
    if os.path.exists(old): os.remove(old)
    json.dump({'tokens': vocab, 'step': T.STEP, 'clip': 8.0, 'blank': 0, 'bos': vocab.index('<bos>'), 'eos': vocab.index('<eos>'),
               'unk': vocab.index('<unk>'), 'w': 0.4, 'beta': 0.5, 'beam': 3, 'cand': 8, 'layers': NL, 'heads': H, 'dh': dh,
               'source': os.path.relpath(a.ckpt, os.path.join(os.path.dirname(os.path.abspath(__file__)), '..'))},
              open(os.path.join(a.out, 'hw_vocab.json'), 'w'), ensure_ascii=False)
    for f in ('hw_encoder.onnx', 'hw_step.onnx'):
        print(f, '%.1f MB' % (os.path.getsize(os.path.join(a.out, f)) / 1e6))


def cmd_check(a):
    """The cached step model must give the same next-token log-probs as the full PyTorch decoder."""
    import onnxruntime as ort
    m, vocab = load(a.ckpt)
    se = ort.InferenceSession(os.path.join(a.out, 'hw_encoder.onnx'), providers=['CPUExecutionProvider'])
    ss = ort.InferenceSession(os.path.join(a.out, 'hw_step.onnx'), providers=['CPUExecutionProvider'])
    cfg = json.load(open(os.path.join(a.out, 'hw_vocab.json')))
    items = T.load_ours('test')[:20]; worst = 0.0
    for lab, st, key in items:
        x = T.featurise(st, None); x[:, :2] = np.clip(x[:, :2], -8, 8); x = x[None].astype(np.float32)
        y = [1, 5, 6, 7, 8]
        with torch.no_grad():
            mem_t, mm = m.encode(torch.from_numpy(x), torch.zeros((1, x.shape[1]), dtype=torch.bool))
            ctc_t = F.log_softmax(m.ctc(mem_t), -1)
            dec_t = [F.log_softmax(m.decode(mem_t, mm, torch.tensor([y[:i + 1]]))[:, -1], -1).numpy() for i in range(len(y))]
        ctc_o, ck, cv = se.run(None, {'x': x})
        k = np.zeros((cfg['layers'], 1, cfg['heads'], 0, cfg['dh']), np.float32); v = k.copy()
        d = np.abs(ctc_o - ctc_t.numpy()).max()
        for i, t in enumerate(y):
            lp, k, v = ss.run(None, {'tok': np.array([t], np.int64), 'pos': np.array([i], np.int64), 'self_k': k, 'self_v': v, 'cross_k': ck, 'cross_v': cv})
            d = max(d, np.abs(lp - dec_t[i]).max())
        worst = max(worst, float(d))
    print('max abs diff over', len(items), 'lines: %.2e' % worst)


if __name__ == '__main__':
    ap = argparse.ArgumentParser(); sub = ap.add_subparsers(dest='cmd')
    for n in ('export', 'check'):
        p = sub.add_parser(n); p.add_argument('ckpt'); p.add_argument('--out', default=DEFAULT_OUT)
    a = ap.parse_args()
    {'export': cmd_export, 'check': cmd_check}[a.cmd](a)

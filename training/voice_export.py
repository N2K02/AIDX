"""Writes the voice model (GTCRN, MIT, github.com/Xiaobin-Rong/gtcrn) as engine/src/main/cpp/voice_model.h.
Usage: python3 voice_export.py <folder with gtcrn.py and checkpoints> <output header>
Normalisation layers are folded into the convolutions and the turned-around convolutions of the decoder are flipped,
so that voice.cpp needs one kind of each."""
import sys, numpy as np, torch
sys.path.insert(0, sys.argv[1]); from gtcrn import GTCRN
m = GTCRN().eval(); m.load_state_dict(torch.load(sys.argv[1] + '/checkpoints/model_trained_on_dns3.tar', map_location='cpu', weights_only=True)['model'])
out = []
def put(*a):
    for x in a: out.append(np.asarray(x.detach() if torch.is_tensor(x) else x, np.float32).ravel())
def conv(c, bn, turned):
    w = c.weight.detach().numpy().copy(); b = c.bias.detach().numpy().copy(); g = c.groups
    if turned:  # in, out / g, kt, kf -> out, in / g, kt, kf, flipped
        i, o, a, k = w.shape; w = w.reshape(g, i // g, o, a, k).transpose(0, 2, 1, 3, 4).reshape(g * o, i // g, a, k)[:, :, ::-1, ::-1].copy()
    s = (bn.weight / torch.sqrt(bn.running_var + bn.eps)).detach().numpy()
    put(w * s[:, None, None, None], (b - bn.running_mean.numpy()) * s + bn.bias.detach().numpy())
def gru(r, tail=''): put(getattr(r, 'weight_ih_l0' + tail), getattr(r, 'weight_hh_l0' + tail), getattr(r, 'bias_ih_l0' + tail), getattr(r, 'bias_hh_l0' + tail))
def block(b, turned): conv(b.conv, b.bn, turned); put(b.act.weight) if hasattr(b.act, 'weight') else None
def gt(b, t):
    conv(b.point_conv1, b.point_bn1, t); put(b.point_act.weight); conv(b.depth_conv, b.depth_bn, t); put(b.depth_act.weight)
    conv(b.point_conv2, b.point_bn2, t); gru(b.tra.att_gru); put(b.tra.att_fc.weight, b.tra.att_fc.bias)
def dp(d):
    for r in (d.intra_rnn.rnn1, d.intra_rnn.rnn2): gru(r); gru(r, '_reverse')
    put(d.intra_fc.weight, d.intra_fc.bias, d.intra_ln.weight, d.intra_ln.bias)
    for r in (d.inter_rnn.rnn1, d.inter_rnn.rnn2): gru(r)
    put(d.inter_fc.weight, d.inter_fc.bias, d.inter_ln.weight, d.inter_ln.bias)
e, d = m.encoder.en_convs, m.decoder.de_convs
block(e[0], False); block(e[1], False)
for i in (2, 3, 4): gt(e[i], False)
dp(m.dpgrnn1); dp(m.dpgrnn2)
for i in (0, 1, 2): gt(d[i], True)
block(d[3], True); block(d[4], True)
w = np.concatenate(out); print(len(w), abs(m.erb.erb_fc.weight.T - m.erb.ierb_fc.weight).max().item())
lines = ['// Made by training/voice_export.py from GTCRN, Copyright (c) 2024 Rong Xiaobin, MIT licence (see licenses/GTCRN.txt).', '#pragma once', 'namespace aidx {', 'constexpr int kVoiceSize = %d;' % len(w), 'constexpr float kVoice[kVoiceSize] = {']
for i in range(0, len(w), 16): lines.append(','.join(('%.5g' % x) + ('f' if any(c in '%.5g' % x for c in '.e') else '') for x in w[i:i + 16]) + ',')
open(sys.argv[2], 'w').write('\n'.join(lines) + '\n};\n}  // namespace aidx\n')

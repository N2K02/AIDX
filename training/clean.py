"""Trains the network that looks at a piece of the picture and says how strongly the screen stage should clean it.

The answer it learns is not somebody's opinion: every piece is compressed with a real encoder, cleaned with the same
arithmetic as the shader at many strengths, and the strength that comes closest to the untouched picture is the target.
"""
import glob, subprocess, sys, time, numpy as np, jax, jax.numpy as jnp, optax
from PIL import Image
N = 256; LEVELS = np.linspace(0, 1, 11); REACH = .08  # difference between neighbours that still counts as damage at full strength

def clean(y, level):  # exactly the shader: each neighbour pulls by how close it already is
    t = level * REACH
    if t <= 0: return y
    p = np.pad(y, 1, 'edge'); up = w = 0
    for a in (p[:-2, 1:-1], p[2:, 1:-1], p[1:-1, :-2], p[1:-1, 2:]):
        d = a - y; k = np.maximum(0, 1 - np.abs(d) / t); up = up + k * d; w = w + k
    return y + up / (1 + w)

CODECS = [('libx264', [20, 26, 32, 38], ['-preset', 'veryfast']), ('libx265', [22, 28, 34, 40], ['-preset', 'ultrafast', '-x265-params', 'log-level=none']),
          ('mpeg4', [2, 5, 10, 18], []), ('mpeg2video', [2, 5, 10, 18], []), ('libvpx-vp9', [24, 36, 48, 58], ['-b:v', '0', '-cpu-used', '6', '-deadline', 'realtime'])]
def make():
    out = []
    for n, f in enumerate(sorted(glob.glob('/tmp/train/*'))):
        im = Image.open(f).convert('L')
        for c, (codec, qualities, extra) in enumerate(CODECS):
            for k, q in enumerate(qualities):
                rng = np.random.default_rng(n * 100 + c * 10 + k)
                wide = min(im.width, [720, 1280, 1920, 1280][k]); p = im.resize((wide, im.height * wide // im.width), Image.LANCZOS)
                w, h = min(640, (p.width - 24) // 16 * 16), min(384, (p.height - 24) // 16 * 16); s = np.asarray(p)
                grain = rng.normal(0, [0, 0, 2, 0][(k + n) % 4], (h, w)); film = []
                for t in range(6): film.append(np.clip(s[t:t + h, 2 * t:2 * t + w] + grain, 0, 255).round().astype(np.uint8))  # a slow camera move
                flag = '-crf' if codec.startswith('lib') else '-q:v'
                subprocess.run(['ffmpeg', '-v', 'error', '-y', '-f', 'rawvideo', '-pix_fmt', 'gray', '-s', f'{w}x{h}', '-r', '25', '-i', '-', '-vf', 'format=yuv420p', '-c:v', codec, flag, str(q), *extra, '/tmp/clean.mkv'], input=np.stack(film).tobytes(), check=True)
                d = np.frombuffer(subprocess.run(['ffmpeg', '-v', 'error', '-i', '/tmp/clean.mkv', '-vf', 'extractplanes=y', '-f', 'rawvideo', '-'], capture_output=True, check=True).stdout, np.uint8).reshape(-1, h, w)
                for t in (0, len(d) - 1): out.append((n, codec, q, film[t].astype(np.float32) / 255 * 219 / 255 + 16 / 255, d[t].astype(np.float32) / 255))
    return out
conv = lambda x, w, b, s: jax.lax.conv_general_dilated(x, w, (s, s), ((1, 1), (1, 1)), dimension_numbers=('NHWC', 'HWIO', 'NHWC')) + b
SHAPE = [(1, 8, 2), (8, 16, 2), (16, 16, 2), (16, 1, 2)]
def net(P, x):
    for k, (w, b) in enumerate(P): x = conv(x, w, b, SHAPE[k][2]); x = jax.nn.relu(x) if k < 3 else x
    return x[..., 0]
def fine(X):  # what the network sees: each pixel against the average around it, eight times stronger, in whole numbers
    x = np.round(X * 255); p = np.pad(x, ((0, 0), (1, 1), (1, 1), (0, 0)), 'edge'); m = sum(p[:, a:a + x.shape[1], b:b + x.shape[2]] for a in range(3) for b in range(3)).astype(np.int64)
    return (np.clip((9 * x.astype(np.int64) - m) * 8 // 9 + 128, 0, 255) / 255).astype(np.float32)
def quantise(P, X):
    acts, xs, Q = [1 / 255.], X, []
    for k in range(3): xs = np.asarray(jax.nn.relu(conv(xs, *P[k], SHAPE[k][2]))); acts.append(float(np.quantile(xs, .9999)) / 255)
    acts.append(1 / 128.)  # the answer, 0 to 1, around zero point 64
    for k, (w, b) in enumerate(P): w, b = np.asarray(w), np.asarray(b); s = float(np.abs(w).max()) / 127; Q.append((np.clip(np.round(w / s), -127, 127).astype(np.int64), np.round(b / (s * acts[k])).astype(np.int64), s, acts[k], acts[k + 1]))
    return Q
def run(Q, x):  # whole numbers, exactly as the phone does it; x: h, w, 1 in 0..255
    x = x.astype(np.int64)
    for k, (w, b, s, i, o) in enumerate(Q):
        h, wd, _ = x.shape; p = np.pad(x, ((0 + 1, 1), (1, 1), (0, 0))); acc = np.zeros((h // 2, wd // 2, w.shape[3]), np.int64)
        for r in range(3):
            for c in range(3): acc += p[r:r + h:2, c:c + wd:2][:h // 2, :wd // 2] @ w[r, c]
        v = np.floor((acc + b) * (s * i / o) + .5).astype(np.int64); x = np.clip(v, 0, 255) if k < 3 else np.clip(v + 64, 0, 255)
    return x[..., 0]
def curves(items):  # error of every piece at every strength, on 128 px pieces
    X, E, I = [], [], []
    for n, codec, q, o, d in items:
        c = [((clean(d, l) - o) ** 2) for l in LEVELS]
        for y in range(0, d.shape[0] - 127, 64):
            for x in range(0, d.shape[1] - 127, 64):
                X.append(d[y:y + 128, x:x + 128]); E.append([e[y + 1:y + 127, x + 1:x + 127].mean() for e in c]); I.append((n, codec, q))
    return np.array(X)[..., None], np.array(E), I
def fit(X, E, secs, seed=0):
    k = jax.random.PRNGKey(seed); P = [(jax.random.normal(jax.random.fold_in(k, j), (3, 3, i, o)) * np.sqrt(2 / (9 * i)) * (1 if o > 1 else .2), jnp.zeros(o) + (.3 if o == 1 else 0)) for j, (i, o, _) in enumerate(SHAPE)]
    steps = 4000; opt = optax.adam(optax.cosine_decay_schedule(2e-3, steps)); S = opt.init(P); rel = np.log(E / E[:, :1])  # what cleaning gains or costs, in relation to the damage
    def loss(P, x, e):
        v = net(P, x).mean((1, 2)); at = jnp.clip(v, 0, 1) * (len(LEVELS) - 1); a = jnp.clip(at.astype(int), 0, len(LEVELS) - 2); f = at - a; r = jnp.arange(len(x))
        return jnp.mean(e[r, a] * (1 - f) + e[r, a + 1] * f) + .05 * jnp.mean(jnp.maximum(0, v - 1) + jnp.maximum(0, -v))
    @jax.jit
    def step(P, S, x, e): g = jax.grad(loss)(P, x, e); u, S = opt.update(g, S); return optax.apply_updates(P, u), S
    rng = np.random.default_rng(seed); t = time.time()
    for i in range(steps):
        j = rng.integers(len(X), size=24); x = X[j]
        if i & 1: x = x[:, :, ::-1]
        if i & 2: x = x[:, ::-1]
        P, S = step(P, S, x, rel[j])
        if time.time() - t > secs: print('stopped at', i); break
    return P
def score(P, X, E, name, v=None):
    v = np.clip(np.concatenate([np.asarray(net(P, X[i:i + 64]).mean((1, 2))) for i in range(0, len(X), 64)]), 0, 1) if v is None else v
    g = np.array([np.interp(a, LEVELS, e) for a, e in zip(v, E)]); db = lambda e: (10 * np.log10(E[:, 0] / e))
    fixed = [db(E[:, i]).mean() for i in range(len(LEVELS))]
    print(f'{name}: network {db(g).mean():.3f} dB, best possible {db(E.min(1)).mean():.3f}, best fixed strength {max(fixed):.3f}, worst piece {db(g).min():.2f}', flush=True); return v, db(g)
if __name__ == '__main__':
    items = make(); X, E, I = curves(items); X = np.concatenate([fine(X[i:i + 200]) for i in range(0, len(X), 200)]); del items; print(len(X), 'pieces'); who = np.array([i[0] for i in I])
    hold = np.isin(who, [2, 7]); P = fit(X[~hold], E[~hold], 240); v, g = score(P, X[hold], E[hold], 'photos it never saw')
    Q = quantise(P, X[~hold][::40]); j = np.flatnonzero(hold)[::9]; r = np.array([np.clip((run(Q, np.round(X[i] * 255)).mean() - 64) / 128, 0, 1) for i in j]); score(P, X[j], E[j], 'the same in 8 bits', r)
    P = fit(X, E, 240, 1); Q = quantise(P, X[::50]); score(P, X, E, 'final, all photos')
    o = ['// Weights of the network that judges compression damage, from training/clean.py. Layers are 3x3 with stride 2;', '// output, row, column, input; stored with zero point 128. Answer: (mean - 64) / 128.', '#pragma once', '#include "upscale_model.h"', 'namespace aidx {']
    for k, (w, b, *_) in enumerate(Q):
        o.append(f'static const uint8_t kCleanW{k}[{w.size}] = {{' + ','.join(map(str, w.transpose(3, 0, 1, 2).ravel() + 128)) + '};'); o.append(f'static const int32_t kCleanB{k}[{len(b)}] = {{' + ','.join(map(str, b)) + '};')
    o.append('static const Layer kClean[4] = {' + ', '.join(f'{{{w.shape[2]}, {w.shape[3]}, kCleanW{k}, kCleanB{k}, {s:.9g}f, {i:.9g}f, {q:.9g}f}}' for k, (w, b, s, i, q) in enumerate(Q)) + '};'); o.append('}  // namespace aidx')
    open('clean_model.h', 'w').write('\n'.join(o) + '\n')
    t = np.clip(np.add.outer(np.arange(64) * 2, np.arange(64) * 3) + np.random.default_rng(5).integers(0, 9, (64, 64)), 0, 255); f = np.round(fine(t[None, ..., None] / 255.)[0] * 255); y = run(Q, f)
    open('clean_check.h', 'w').write('// Input and expected output of the network that judges compression damage, from the training script.\n#pragma once\n#include <cstdint>\nstatic const uint8_t kCleanIn[64 * 64] = {' + ','.join(map(str, t.ravel())) + '};\nstatic const uint8_t kCleanOut[16] = {' + ','.join(map(str, y.ravel())) + '};\n')

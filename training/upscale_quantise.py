import pickle,numpy as np,jax
from upscale import *
L,H,I,base=pickle.load(open('sr.pkl','rb')); data=[(l,h-b) for l,h,b in zip(L,H,base)]; hold={2,7}
def quantise(P,cal):
    # activations: percentiles over the calibration pictures; weights: symmetric around 128
    acts=[1/255.]; f=[]
    xs=[l[None,...,None] for l in cal]
    for k in range(len(P)-1):
        ys=[np.asarray(jax.nn.relu(conv(x,*P[k]))) for x in xs]; m=max(np.quantile(y,.9999) for y in ys); acts.append(float(m)/255); xs=ys
    acts.append(1/255.); Q=[]
    for k,(w,b) in enumerate(P):
        w=np.asarray(w);b=np.asarray(b); s=float(np.abs(w).max())/127; Q.append((np.clip(np.round(w/s),-127,127).astype(np.int32),np.round(b/(s*acts[k])).astype(np.int64),s,acts[k],acts[k+1]))
    return Q
def run(Q,l):  # integer arithmetic exactly as the test device does it
    x=np.round(l*255).astype(np.int64)[...,None]
    for k,(w,b,s,ai,ao) in enumerate(Q):
        h,wd,ci=x.shape; p=np.pad(x,((1,1),(1,1),(0,0))); acc=np.zeros((h,wd,w.shape[3]),np.int64)
        for r in range(3):
            for c in range(3): acc+=p[r:r+h,c:c+wd]@w[r,c].astype(np.int64)
        v=np.floor((acc+b)*(s*ai/ao)+.5).astype(np.int64); x=np.clip(v,0,255) if k<len(Q)-1 else np.clip(v+128,0,255)
    d=x.astype(np.float32)-128; d=np.asarray(d2s(d[None]))[0]/255; d[:8]=0;d[-8:]=0;d[:,:8]=0;d[:,-8:]=0; return d
P=train([d for d,i in zip(data,I) if i[0] not in hold],16,3,9000,190); Q=quantise(P,[l for l,i in zip(L,I) if i[0] not in hold]); f=jax.jit(net); g=[]
for l,h,b,i in zip(L,H,base,I):
    if i[0] in hold: g.append((psnr(b,h),psnr(np.clip(b+np.asarray(d2s(f(P,l[None,...,None])))[0],0,1),h),psnr(np.clip(b+run(Q,l),0,1),h)))
print('held-out: current %.2f  network %.2f  8-bit network %.2f'%tuple(np.mean(g,0)), 'worst gain',round(min(c-a for a,_,c in g),2),flush=True)
P=train(data,16,3,9000,190,1); Q=quantise(P,L); g=[(psnr(b,h),psnr(np.clip(b+run(Q,l),0,1),h)) for l,h,b in zip(L,H,base)]; print('final on all',np.mean(g,0).round(2))
o=['// Weights of the 2x upscaling network, trained for AIDX on five CC0 photos and four public-domain test pictures.','// Layout per layer: output, row, column, input; stored with zero point 128.','#pragma once','#include <cstdint>','namespace aidx {','struct Layer { int in, out; const uint8_t* weights; const int32_t* bias; float weightScale, inScale, outScale; };']
for k,(w,b,s,ai,ao) in enumerate(Q):
    o.append(f'static const uint8_t kUpW{k}[{w.size}] = {{'+','.join(map(str,(w.transpose(3,0,1,2).ravel()+128)))+'};'); o.append(f'static const int32_t kUpB{k}[{len(b)}] = {{'+','.join(map(str,b))+'};')
o.append('static const Layer kUpscale[4] = {'+', '.join(f'{{{w.shape[2]}, {w.shape[3]}, kUpW{k}, kUpB{k}, {s:.9g}f, {ai:.9g}f, {ao:.9g}f}}' for k,(w,b,s,ai,ao) in enumerate(Q))+'};')
# a reference picture for the unit test
rng=np.random.default_rng(3); t=np.clip(np.add.outer(np.arange(24)*6,np.arange(32)*4)+rng.integers(0,40,(24,32)),0,255); d=np.round(run(Q,t/255.)*255).astype(int)
o.append('}  // namespace aidx'); open('upscale_model.h','w').write('\n'.join(o)+'\n')
open('upscale_check.h','w').write('// Input and expected output of the upscaling network, from the training script.\n#pragma once\n#include <cstdint>\nstatic const uint8_t kCheckIn[24 * 32] = {'+','.join(map(str,t.ravel()))+'};\nstatic const uint8_t kCheckOut[48 * 64] = {'+','.join(map(str,(d+128).ravel()))+'};\n')
z=np.load('/tmp/colour.npz'); n=int(z['n']); a=lambda v:'{'+','.join(f'{x:.6g}f' for x in np.asarray(v).ravel())+'}'
c=['// Weights of the colour correction model, trained on the same photos with known faults added.','// kTrust: how far each output may act, measured on photos left out of the training.','#pragma once','namespace aidx {',f'static const float kColourMean[11] = {a(z["mu"])}, kColourSpread[11] = {a(z["sd"])}, kColourTrust[6] = {a(z["alpha"])};']
for k in range(n): w,b=z[f'w{k}'],z[f'b{k}']; c.append(f'static const float kColourW{k}[{w.shape[0]}][{w.shape[1]}] = '+'{'+',\n'.join(a(r) for r in w)+'};'); c.append(f'static const float kColourB{k}[{len(b)}] = {a(b)};')
c.append('}  // namespace aidx'); open('colour_model.h','w').write('\n'.join(c)+'\n')

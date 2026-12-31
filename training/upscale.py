import subprocess,glob,os,sys,time,numpy as np,jax,jax.numpy as jnp,optax
from PIL import Image
from scipy.ndimage import convolve1d
def make():
    L=[];H=[];I=[]
    for n,f in enumerate(sorted(glob.glob('/tmp/train/*'))):
        im=Image.open(f).convert('L')
        for k,(wid,crf) in enumerate(((1280,18),(1920,21),(1280,24),(1920,27),(2560,23),(2560,20))):
            w=min(wid,im.width); q=im.resize((w,int(im.height*w/im.width)),Image.LANCZOS); cw,ch=min(960,q.width//4*4-8),min(640,q.height//4*4-8)
            rng=np.random.default_rng(n*10+k); x=int(rng.integers(0,q.width-cw+1));y=int(rng.integers(0,q.height-ch+1)); h=q.crop((x,y,x+cw,y+ch)); lo=h.resize((cw//2,ch//2),Image.BICUBIC if k%2 else Image.LANCZOS)
            subprocess.run(['ffmpeg','-v','error','-y','-f','rawvideo','-pix_fmt','gray','-s',f'{cw//2}x{ch//2}','-i','-','-pix_fmt','yuvj420p','-c:v','libx264','-crf',str(crf),'l.mkv'],input=lo.tobytes(),check=True)
            d=np.frombuffer(subprocess.run(['ffmpeg','-v','error','-i','l.mkv','-vf','extractplanes=y','-f','rawvideo','-'],capture_output=True,check=True).stdout,np.uint8).reshape(ch//2,cw//2)
            L.append(d/np.float32(255));H.append(np.asarray(h,np.float32)/255);I.append((n,crf))
    return L,H,I
def cat(a):  # Catmull-Rom 2x, pixel centres aligned: exactly what the screen shader does
    k0=np.array([-.0234375,.2265625,.8671875,-.0703125],np.float32)  # taps at -1,0,1,2 reversed below
    def up(a,ax):
        p=np.pad(a,[(2,2) if i==ax else (0,0) for i in range(2)],'edge'); t=lambda f:np.array([f*(-.5+f*(1-.5*f)),1+f*f*(-2.5+1.5*f),f*(.5+f*(2-1.5*f)),f*f*(-.5+.5*f)],np.float32); n=a.shape[ax]
        s=lambda o:np.take(p,np.arange(n)+2+o,ax)
        e=sum(w*s(o-1) for o,w in zip(range(-1,3),t(.75))); o_=sum(w*s(o) for o,w in zip(range(-1,3),t(.25)))
        return np.stack([e,o_],ax+1).reshape([2*n if i==ax else a.shape[i] for i in range(2)])
    return up(up(a,0),1)
s2d=lambda x:x.reshape(x.shape[0],x.shape[1]//2,2,x.shape[2]//2,2).transpose(0,1,3,2,4).reshape(x.shape[0],x.shape[1]//2,x.shape[2]//2,4)
d2s=lambda x:x.reshape(*x.shape[:3],2,2).transpose(0,1,3,2,4).reshape(x.shape[0],x.shape[1]*2,x.shape[2]*2)
conv=lambda x,w,b:jax.lax.conv_general_dilated(x,w,(1,1),'SAME',dimension_numbers=('NHWC','HWIO','NHWC'))+b
def net(P,x):
    for w,b in P[:-1]: x=jax.nn.relu(conv(x,w,b))
    return conv(x,*P[-1])
def train(trainset,C,D,N,secs,seed=0):
    rng=np.random.default_rng(seed); k=jax.random.PRNGKey(seed); ch=[1]+[C]*D+[4]
    P=[(jax.random.normal(jax.random.fold_in(k,j),(3,3,i,o))*(np.sqrt(2/(9*i)) if o!=4 else .03),jnp.zeros(o)) for j,(i,o) in enumerate(zip(ch,ch[1:]))]
    opt=optax.adam(optax.cosine_decay_schedule(2e-3,N)); S=opt.init(P)
    def loss(P,x,y): return jnp.mean(jnp.sqrt((net(P,x)-y)**2+1e-6))
    @jax.jit
    def step(P,S,x,y): l,g=jax.value_and_grad(loss)(P,x,y); u,S=opt.update(g,S); return optax.apply_updates(P,u),S
    t=time.time(); s=32
    for i in range(N):
        x=np.empty((16,s,s,1),np.float32); y=np.empty((16,2*s,2*s),np.float32)
        for b in range(16):
            l,d=trainset[rng.integers(len(trainset))]; r,c=rng.integers(0,l.shape[0]-s),rng.integers(0,l.shape[1]-s); p,q=l[r:r+s,c:c+s],d[2*r:2*r+2*s,2*c:2*c+2*s]
            f=rng.integers(8)
            if f&1:p,q=p[:,::-1],q[:,::-1]
            if f&2:p,q=p[::-1],q[::-1]
            if f&4:p,q=p.T,q.T
            x[b,...,0],y[b]=p,q
        P,S=step(P,S,x,s2d(y))
        if time.time()-t>secs: print('stopped at',i); break
    return P
psnr=lambda a,b:-10*np.log10(np.mean((a[4:-4,4:-4]-b[4:-4,4:-4])**2))
if __name__=='__main__':
    L,H,I=make(); base=[cat(l) for l in L]; data=[(l,h-b) for l,h,b in zip(L,H,base)]
    np.savez('sr_data.npz',I=np.array(I)); import pickle; pickle.dump((L,H,I,base),open('sr.pkl','wb'))
    for C,D in((12,2),(16,3)):
        hold={2,7}; P=train([d for d,i in zip(data,I) if i[0] not in hold],C,D,9000,200); f=jax.jit(net); g=[]
        for l,h,b,i in zip(L,H,base,I):
            if i[0] in hold: g.append((psnr(b,h),psnr(np.clip(b+np.asarray(d2s(f(P,l[None,...,None])))[0],0,1),h)))
        g=np.array(g); print(C,D,'Catmull-Rom %.2f dB, network %.2f dB, gain per clip'%tuple(g.mean(0)),(g[:,1]-g[:,0]).round(2),flush=True)

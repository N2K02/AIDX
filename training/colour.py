import numpy as np, glob, jax, jax.numpy as jnp, optax, sys
from PIL import Image
rng=np.random.default_rng(1)
def load(f):
    im=Image.open(f).convert('RGB'); im.thumbnail((1600,1600)); a=np.asarray(im,np.float32)/255
    y=.2126*a[...,0]+.7152*a[...,1]+.0722*a[...,2]; return np.stack([y,(a[...,2]-y)/1.8556,(a[...,0]-y)/1.5748],-1)
files=sorted(glob.glob('/tmp/train/*')); pics=[load(f) for f in files]
def feats(p):  # p: n x 3
    y,u,v=np.clip(p[:,0],0,1),p[:,1],p[:,2]; s=np.hypot(u,v); q=np.quantile(y,[.01,.1,.5,.9,.99])
    n=s<.095; share=n.mean(); cu,cv=(u[n].mean(),v[n].mean()) if share>.02 else (0,0)
    return np.array([*q,y.mean(),s.mean(),np.quantile(s,.9),cu*8*min(1,share*4),cv*8*min(1,share*4),share],np.float32)
def crop(p):
    h,w,_=p.shape; k=rng.uniform(.25,1); a,b=int(h*k),int(w*k); y,x=rng.integers(0,h-a+1),rng.integers(0,w-b+1); c=p[y:y+a,x:x+b].reshape(-1,3); return c[rng.integers(0,len(c),900)]
def scene():  # invented but well-graded scenes: a few patches of light and colour with full range and no cast
    k=rng.integers(3,9); w=rng.dirichlet(np.ones(k)); m=np.sort(rng.beta(1.3,1.7,k)); m[0]=rng.uniform(0,.05); m[-1]=rng.uniform(.8,1)
    ang=rng.uniform(0,2*np.pi,k); sat=rng.beta(1.2,5,k)*.3; sat[rng.integers(0,k)]*=.1
    i=rng.choice(k,900,p=w); y=np.clip(m[i]+rng.normal(0,.06,900),0,1); r=np.abs(rng.normal(sat[i],.02)); return np.stack([y,r*np.cos(ang[i]),r*np.sin(ang[i])],-1)
def sample(src):
    p=crop(src) if src is not None and rng.random()<.6 else scene() if src is not None else None
    b=wt=0.;g=1.;s=1.;cu=cv=0.
    if rng.random()<.8:  # one in five stays untouched: good pictures must be left alone
        if rng.random()<.5: b=rng.uniform(0,.14)
        if rng.random()<.5: wt=rng.uniform(0,.3)
        if rng.random()<.5: g=np.exp(rng.uniform(-.35,.55))
        if rng.random()<.5: s=np.exp(rng.uniform(-.7,.25))
        if rng.random()<.5: cu,cv=rng.normal(0,.028,2)
    q=p.copy(); q[:,0]=b+(1-wt-b)*np.clip(p[:,0],0,1)**g; q[:,1]=p[:,1]*s+cu; q[:,2]=p[:,2]*s+cv
    q+=rng.normal(0,.004,q.shape)
    return feats(q),np.array([b/.14,wt/.3,np.log(g)/.55,-np.log(s)/.7,cu/.06,cv/.06],np.float32)
def batch(srcs,n): 
    d=[sample(srcs[rng.integers(len(srcs))]) for _ in range(n)]; return np.stack([a for a,_ in d]),np.stack([b for _,b in d])

def init(k,sz): return [(jax.random.normal(jax.random.fold_in(k,i),(a,b))*np.sqrt(1/a),jnp.zeros(b)) for i,(a,b) in enumerate(zip(sz,sz[1:]))]
def net(p,x,mu,sd):
    x=jnp.clip((x-mu)/sd,-3,3)
    for i,(w,b) in enumerate(p): x=x@w+b; x=jnp.tanh(x) if i<len(p)-1 else x
    return x
def fit(trainp,n=30000,ep=40,wd=3e-2,seed=0):
    X,Y=batch(trainp,n); mu,sd=X.mean(0),X.std(0)+1e-3
    def loss(p,x,y): return jnp.mean(optax.huber_loss(net(p,x,mu,sd)-y,delta=.3))
    P=init(jax.random.PRNGKey(seed),[11,16,16,6]); B=n//500; opt=optax.adamw(optax.cosine_decay_schedule(3e-3,ep*B),weight_decay=wd); S=opt.init(P)
    @jax.jit
    def step(P,S,x,y): g=jax.grad(loss)(P,x,y); u,S=opt.update(g,S,P); return optax.apply_updates(P,u),S
    for e in range(ep):
        o=rng.permutation(n)
        for i in range(B): j=o[i*500:(i+1)*500]; P,S=step(P,S,X[j],Y[j])
    return P,mu,sd
A=[];B_=[]
for h in range(len(pics)):
    P,mu,sd=fit([p for i,p in enumerate(pics) if i!=h])
    # held-out crops of the photo only, no invented scenes
    d=[]
    while len(d)<1500:
        r=rng.random; st=rng.bit_generator.state; f,t=None,None
        p=crop(pics[h]); 
        b=wt=0.;g=1.;s=1.;cu=cv=0.
        if r()<.8:
            if r()<.5: b=rng.uniform(0,.14)
            if r()<.5: wt=rng.uniform(0,.3)
            if r()<.5: g=np.exp(rng.uniform(-.35,.55))
            if r()<.5: s=np.exp(rng.uniform(-.7,.25))
            if r()<.5: cu,cv=rng.normal(0,.028,2)
        q=p.copy(); q[:,0]=b+(1-wt-b)*np.clip(p[:,0],0,1)**g; q[:,1]=p[:,1]*s+cu; q[:,2]=p[:,2]*s+cv
        d.append((feats(q),np.array([b/.14,wt/.3,np.log(g)/.55,-np.log(s)/.7,cu/.06,cv/.06],np.float32)))
    Xv=np.stack([a for a,_ in d]);Yv=np.stack([b for _,b in d]); pr=np.asarray(net(P,Xv,mu,sd)); A.append(pr);B_.append(Yv)
    print(files[h].split('/')[-1], 'err',np.abs(pr-Yv).mean(0).round(2),'nothing',np.abs(Yv).mean(0).round(2),flush=True)
Pv=np.concatenate(A);T=np.concatenate(B_)
al=[]
for k in range(6):
    best=min((np.mean([np.sqrt(np.mean((a*A[h][:,k]-B_[h][:,k])**2)) for h in range(len(pics))]),a) for a in np.linspace(0,1,41)); base=np.mean([np.sqrt(np.mean(B_[h][:,k]**2)) for h in range(len(pics))])
    al.append(best[1]); print('output',k,'trust',round(best[1],2),'rms',round(best[0],3),'doing nothing',round(base,3))
P,mu,sd=fit(pics,60000,60)
np.savez('/tmp/colour.npz',mu=mu,sd=sd,alpha=np.array(al),n=len(P),**{f'w{i}':np.asarray(w) for i,(w,_) in enumerate(P)},**{f'b{i}':np.asarray(b) for i,(_,b) in enumerate(P)})

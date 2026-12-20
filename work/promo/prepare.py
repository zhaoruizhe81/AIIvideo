"""从真机图取材，离线生成分层山景和胶片颗粒。"""
from pathlib import Path
import shutil
import numpy as np
from PIL import Image, ImageSequence
from scipy.ndimage import gaussian_filter1d

root = Path(__file__).parent
public = root / 'public'
source = root.parents[1] / 'docs/screenshots/cinema'
for name in ('featured','history','episodes','import','preferences'):
    shutil.copyfile(source / (name+'.jpg'), public / (name+'.jpg'))
for i,img in enumerate(ImageSequence.Iterator(Image.open(source/'fountain.gif'))):
    img.convert('L').save(public/f'qr{i}.png')

rng = np.random.default_rng(1138)
W,H = 2400,1350
X,Y = np.arange(W,dtype='f')[None,:]/W, np.arange(H,dtype='f')[:,None]/H
def noise(w,h):
    return np.asarray(Image.fromarray(rng.standard_normal((h,w)).astype('f')).resize((W,H),Image.Resampling.BICUBIC))

def ramp(x, colors):
    return np.stack([np.interp(x, np.linspace(0,1,len(c)), c).astype('f') for c in zip(*colors)],axis=-1)

def save(rgb,name,alpha=None):
    pix = np.clip(rgb+rng.normal(0,1.9,(H,W,1)).astype('f'),0,255).astype('uint8')
    im = Image.fromarray(pix)
    if alpha is not None:
        im.putalpha(Image.fromarray(alpha.astype('uint8')*255)); im.save(public/(name+'.png'))
    else:
        im.save(public/(name+'.jpg'),quality=95,subsampling=0)

sun = .64
dist = np.hypot((X-sun)*W/H,Y-.425)
glow = np.exp(-dist*4.5)
sky = ramp(Y[:,0]/.53,[(19,33,51),(116,111,119),(238,154,97),(255,212,139)])[:,None,:]
vapour = sum(noise(4*2**i,32*2**i)*.52**i for i in range(7))
sky = sky + (glow*1.6)[:,:,None]*[97,60,21]+np.maximum(vapour-.1,0)[:,:,None]*[23,19,14]
sky += (np.exp(-dist*22)*1.2)[:,:,None]*[100,110,145]
sky[dist<.046] = [255,255,236]
save(sky,'dawn')

# 由远及近，每条山脊叠上不同频率的岩面、背光、雾与林线。
for k,points in enumerate([
    [.34,.31,.405,.34,.4,.39,.46,.47,.44,.37,.41],
    [.34,.35,.23,.39,.47,.44,.49,.50,.45,.40,.34],
    [.43,.45,.42,.46,.51,.56,.56,.55,.47,.37,.43],
    [.53,.40,.51,.54,.61,.66,.65,.56,.57,.51,.49],
    [.47,.56,.6,.69,.72,.74,.68,.64,.54,.48,.50],
    [.58,.64,.70,.76,.82,.80,.78,.73,.69,.63,.57],
    [.65,.75,.8,.86,.88,.93,.89,.83,.78,.73,.66],
]):
    profile = np.interp(X,np.linspace(0,1,len(points)),points)
    for f in range(10):
        n=14*2**f
        profile += np.interp(X,np.linspace(0,1,n),rng.normal(size=n))*(.021-.0016*k)*.54**f
    if k>=4:
        profile-=rng.random((1,W))**3*.002*(k-3)
    depth = np.maximum(Y-profile,0)
    ridge = gaussian_filter1d(profile,5,axis=1)
    terrain = sum(abs(noise(12*2**i,6*2**i))*.55**i for i in range(7))
    rock = terrain*.013 + ridge
    shade = np.clip(np.gradient(rock,axis=1)*430*np.sign(X-sun)+.12,0,1)
    base=np.array([(148,98,81),(97,72,74),(62,54,63),(39,40,51),(22,30,41),(13,21,32),(6,11,19)][k])
    tint=np.exp(-abs(X-sun)*6)*(1-k*.145)
    rgb=base + tint[:,:,None]*[174,106,46]+(shade*np.exp(-depth*12)*(1-k/6))[:,:,None]*[69,42,20]
    haze=np.clip((depth+.009*vapour+.01*terrain)*6,0,1)*(1-k/6)**.7
    rgb+=haze[:,:,None]*[164,109,60]
    if k in [0,2,4,6]:
        layer=np.zeros_like(rgb); mask=Y>=profile
    layer[Y>=profile]=rgb[Y>=profile]
    mask|=Y>=profile
    if k in [1,3,5,6]:
        save(layer,'hills'+str(k//2),mask)

grain=Image.fromarray(np.clip(rng.normal(128,42,(420,420)),0,255).astype('uint8'))
grain.save(public/'grain.png')

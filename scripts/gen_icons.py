#!/usr/bin/env python3
"""生成小智音箱的启动图标（无第三方素材，纯绘制）。"""
from PIL import Image, ImageDraw
import os, math

BASE = os.path.join(os.path.dirname(__file__), "..", "android/app/src/main/res")
SIZES = {"mipmap-mdpi":48,"mipmap-hdpi":72,"mipmap-xhdpi":96,"mipmap-xxhdpi":144,"mipmap-xxxhdpi":192}

def lerp(a,b,t): return tuple(int(a[i]+(b[i]-a[i])*t) for i in range(3))

def make(size):
    S = size*4  # 超采样
    img = Image.new("RGBA",(S,S),(0,0,0,0))
    d = ImageDraw.Draw(img)
    # 圆角方形底
    r = int(S*0.235)
    d.rounded_rectangle([0,0,S-1,S-1], radius=r, fill=(11,11,15,255))
    # 顶部蓝色光晕
    glow = Image.new("RGBA",(S,S),(0,0,0,0))
    gd = ImageDraw.Draw(glow)
    for i in range(24,0,-1):
        t = i/24
        rad = int(S*0.62*t)
        a = int(46*(1-t)**1.6)
        gd.ellipse([S//2-rad, -int(S*0.30)-rad//2, S//2+rad, int(S*0.30)+rad//2],
                   fill=(10,132,255,a))
    img = Image.alpha_composite(img, glow)
    d = ImageDraw.Draw(img)
    # 声波圆环（细环）
    cx, cy = S/2, S*0.52
    for i,(rr,w,a) in enumerate([(0.335,0.016,70),(0.255,0.020,120),(0.175,0.026,190)]):
        rad = S*rr
        d.ellipse([cx-rad, cy-rad, cx+rad, cy+rad], outline=(10,132,255,a), width=int(S*w))
    # 中央波形（5 根竖条）
    heights = [0.10,0.20,0.30,0.20,0.10]
    bw = S*0.045
    gap = S*0.028
    total = len(heights)*bw + (len(heights)-1)*gap
    x = cx - total/2
    for h in heights:
        hh = S*h
        d.rounded_rectangle([x, cy-hh/2, x+bw, cy+hh/2], radius=bw/2, fill=(245,245,247,255))
        x += bw+gap
    # 底部渐变收边
    img = img.resize((size,size), Image.LANCZOS)
    return img

for d_, s in SIZES.items():
    p = os.path.join(BASE, d_)
    os.makedirs(p, exist_ok=True)
    make(s).save(os.path.join(p, "ic_launcher.png"))
    print("wrote", os.path.join(p,"ic_launcher.png"))

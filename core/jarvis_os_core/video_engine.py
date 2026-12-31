"""Lightweight Studio Video Engine (MoneyPrinterTurbo B-Roll + Shotcraft/HTML5 WAAPI).

Designed for low-RAM/low-CPU Linux desktops (Core 2 Duo / 2GB RAM safe: -threads 2 -preset ultrafast)
and Termux/mobile backends using only Python stdlib + FFmpeg.
"""

from __future__ import annotations

import json
import math
import os
import re
import shutil
import struct
import subprocess
import tempfile
import time
import urllib.parse
import urllib.request
import wave
from pathlib import Path
from typing import Any

from .voice_tts import estimate_word_timings, synthesize_best_voice

_FILLER_RE = re.compile(
    r"\b(hai|hain|ka|ki|ke|ko|se|mein|par|kya|aur|bhai|yeh|woh|toh|bhi|ab|hi|nahi|nahin|kar|karo|raha|rhi|the|and|for|with|from|this|that|your|into|only)\b",
    re.I,
)


_HINGLISH_MAP = {
    "paisa": "cash finance", "paise": "cash finance", "rupay": "cash finance",
    "income": "finance growth", "kamai": "finance growth", "earning": "finance growth",
    "mobile": "smartphone", "phone": "smartphone", "app": "software app",
    "apk": "android app", "android": "android",
    "ai": "artificial intelligence", "jarvis": "futuristic hologram",
    "robot": "robotics futuristic", "coding": "software code",
    "duniya": "earth skyline", "world": "earth skyline", "city": "city skyline",
    "shehar": "city skyline", "success": "modern startup", "growth": "modern startup",
}


def extract_scene_keywords(prompt: str, scene_idx: int = 0) -> str:
    """Normalize Hinglish/English prompts into sharp ASCII B-roll keywords per scene beat."""
    parts = [p.strip() for p in re.split(r"[.!?\n।|]+", str(prompt or "")) if p.strip()]
    raw = parts[scene_idx % len(parts)] if parts else str(prompt or "futuristic technology")
    cleaned = re.sub(r"[^a-zA-Z0-9\s]", " ", re.sub(r"[#*_`\[\]{}()]+", " ", raw)).lower()
    toks: list[str] = []
    for w in cleaned.split():
        if _FILLER_RE.fullmatch(w):
            continue
        rep = _HINGLISH_MAP.get(w, w)
        for rw in rep.split():
            if len(rw) >= 3 and rw not in toks:
                toks.append(rw)
                if len(toks) >= 5:
                    break
        if len(toks) >= 5:
            break
    return " ".join(toks) if toks else "futuristic technology neon city"


_PALETTES = (
    ("#040814", "#101A3A", "#22D3EE", "#A855F7"),
    ("#12040B", "#2D0A1B", "#FB7185", "#F59E0B"),
    ("#040D12", "#0B2930", "#34D399", "#38BDF8"),
    ("#0B071A", "#261248", "#C084FC", "#F472B6"),
    ("#0F0A04", "#291D06", "#FBBF24", "#FB923C"),
    ("#060918", "#161B38", "#38BDF8", "#818CF8"),
)
_DIVERSE_CYCLE = (
    "kinetic_hook_split", "phone_hud_orb", "dot_matrix_100", "progress_ring",
    "growth_bar_chart", "node_network", "terminal_code", "bento_stagger",
    "metric_counter", "warning_hazard", "social_follow_cta", "documentary_cut",
    "hero_spotlight", "finale_group",
)


def _resolve_shot_recipe(
    prompt: str, idx: int, total: int, seed: int = 0, prev_recipe: str = "", used: set[str] | None = None, explicit: str = ""
) -> str:
    ex = str(explicit or "").strip().lower()
    if ex in _DIVERSE_CYCLE:
        return ex
    low = str(prompt or "").lower()
    cand = ""
    if idx == total - 1 and total >= 3:
        cand = "social_follow_cta" if any(k in low for k in ("follow", "comment", "join")) else "finale_group"
    elif idx == 0:
        cand = "phone_hud_orb" if any(k in low for k in ("jarvis", "app", "mode", "voice")) else (
            "dot_matrix_100" if re.search(r"\b\d{1,5}\b", low) else "hero_spotlight"
        )
    elif any(k in low for k in ("follow", "comment", "subscribe")):
        cand = "social_follow_cta"
    elif any(k in low for k in ("warning", "rule", "alert", "lekin", "nahi")):
        cand = "warning_hazard"
    elif any(k in low for k in ("limit", "%", "circle", "000")):
        cand = "progress_ring"
    elif any(k in low for k in ("group", "team", "network", "connect", "mcp")):
        cand = "node_network"
    elif any(k in low for k in ("grow", "profit", "chart", "fast", "tarakki")):
        cand = "growth_bar_chart"
    elif any(k in low for k in ("code", "api", "terminal", "python", "linux")):
        cand = "terminal_code"
    elif re.search(r"\b\d{1,4}(?:\.\d+)?\s*(?:%|x|k|m|cr|rs|\$|₹|\+)?\b", low):
        cand = "metric_counter"

    used_set = used if used is not None else set()
    if not cand or cand == prev_recipe or (cand in used_set and idx < total - 1):
        for off in range(len(_DIVERSE_CYCLE) - 1):
            pick = _DIVERSE_CYCLE[(idx + seed + off) % (len(_DIVERSE_CYCLE) - 1)]
            if pick != prev_recipe and pick not in used_set:
                return pick
        return _DIVERSE_CYCLE[(idx + seed) % (len(_DIVERSE_CYCLE) - 1)]
    return cand


def _extract_stat(txt: str) -> str:
    m = re.search(r"([\$₹]?\s?[0-9]{1,5}(?:[,\.][0-9]+)?\s*(?:%|x|X|K|M|CR|Rs|\+)?)", str(txt or ""))
    if m and len(m.group(1).strip()) >= 2:
        return m.group(1).strip()
    return "10x"


THREE_3D_RECIPES = (
    "three_orb_reactor",
    "three_holo_city",
    "three_poly_prism",
    "three_breakdown_layers",
    "three_voxel_stack",
    "three_data_pillars",
    "three_orbital_rings",
    "three_map_flyover",
)


def _resolve_three_recipe(prompt: str, idx: int, total: int, seed: int = 0, prev_recipe: str = "", explicit: str = "") -> str:
    ex = str(explicit or "").strip().lower()
    if ex in THREE_3D_RECIPES:
        return ex
    low = str(prompt or "").lower()
    cand = ""
    if idx == 0 or any(k in low for k in ("jarvis", "core", "ai", "orb", "reactor")):
        cand = "three_orb_reactor" if idx == 0 else ""
    if not cand and any(k in low for k in ("breakdown", "explode", "phone", "layer", "component", "hardware")):
        cand = "three_breakdown_layers"
    elif not cand and any(k in low for k in ("map", "route", "gps", "km", "travel", "path", "vox")):
        cand = "three_map_flyover"
    elif not cand and any(k in low for k in ("city", "skyline", "gta", "ps2", "sims", "building", "house")):
        cand = "three_holo_city"
    elif not cand and any(k in low for k in ("minecraft", "voxel", "roblox", "block", "cube")):
        cand = "three_voxel_stack"
    elif not cand and any(k in low for k in ("space", "planet", "earth", "orbit", "kurzgesagt", "solar")):
        cand = "three_orbital_rings"
    elif not cand and any(k in low for k in ("chart", "graph", "grow", "100", "metric", "%", "bar")):
        cand = "three_data_pillars"
    elif not cand and any(k in low for k in ("zach", "low-poly", "prism", "3d", "crystal")):
        cand = "three_poly_prism"
    if not cand or cand == prev_recipe:
        for off in range(len(THREE_3D_RECIPES)):
            pick = THREE_3D_RECIPES[(idx + seed + off) % len(THREE_3D_RECIPES)]
            if pick != prev_recipe:
                return pick
    return cand or THREE_3D_RECIPES[idx % len(THREE_3D_RECIPES)]


def build_threejs_hybrid_html(
    prompt: str,
    scenes: list[dict[str, Any]],
    words: list[dict[str, Any]],
    w: int = 720,
    h: int = 1280,
    total_dur: float = 16.0,
    custom_html: str = "",
) -> str:
    """Build deterministic Three.js WebGL + 3D Software Projection Hybrid + Remotion-Three style player."""
    if custom_html and len(custom_html.strip()) > 160 and "__seekTo" in custom_html:
        return custom_html
    portrait = h > w
    seed = abs(sum(ord(c) for c in str(prompt or "jarvis")) + int(time.time() // 3))
    c_top, c_bot, c_acc, c_sec = _PALETTES[seed % len(_PALETTES)]
    payload = json.dumps({
        "title": str(prompt or "JarvisOS 3D Studio")[:72],
        "total": max(1.0, float(total_dur)),
        "w": w,
        "h": h,
        "portrait": portrait,
        "cTop": c_top,
        "cBot": c_bot,
        "cAcc": c_acc,
        "cSec": c_sec,
        "scenes": scenes,
        "words": words,
    })
    return (
        "<!doctype html><html><head><meta charset='utf-8'>"
        f"<meta name='viewport' content='width={w},initial-scale=1,maximum-scale=1,user-scalable=no'>"
        "<style>*{box-sizing:border-box;margin:0;padding:0}"
        f"html,body{{width:{w}px;height:{h}px;overflow:hidden;background:{c_top};font-family:system-ui,-apple-system,sans-serif}}"
        "canvas{display:block;width:100%;height:100%}</style></head><body>"
        f"<canvas id='stage2d' width='{w}' height='{h}'></canvas>"
        f"<canvas id='gl3d' width='{w}' height='{h}' style='display:none'></canvas>"
        "<script>"
        "window.JARVIS_THREE_COMPAT=window.THREE||{"
        "Color:function(c){this.v=c;},Vector3:function(x,y,z){this.x=x||0;this.y=y||0;this.z=z||0;},"
        "Scene:function(){this.children=[];this.add=function(o){this.children.push(o);};},"
        "PerspectiveCamera:function(fov,asp,n,f){this.fov=fov;this.aspect=asp;this.position={x:0,y:0,z:5,set:function(x,y,z){this.x=x;this.y=y;this.z=z;}};},"
        "Group:function(){this.children=[];this.rotation={x:0,y:0,z:0};this.add=function(o){this.children.push(o);};},"
        "WebGLRenderer:function(){this.setSize=function(){};this.render=function(){};}"
        "};if(!window.THREE)window.THREE=window.JARVIS_THREE_COMPAT;"
        f"const DATA={payload};"
        "const cv=document.getElementById('stage2d'),ctx=cv.getContext('2d');"
        "const glCv=document.getElementById('gl3d');"
        "function hexRgb(hx){const m=String(hx||'#22D3EE').replace('#','');const n=parseInt(m.length===6?m:'22D3EE',16);return [(n>>16)&255,(n>>8)&255,n&255];}"
        "const ACC=hexRgb(DATA.cAcc),SEC=hexRgb(DATA.cSec),TOP=hexRgb(DATA.cTop),BOT=hexRgb(DATA.cBot);"
        "let glState=null;"
        "function initGl(){"
        "  if(glState!==null)return glState;"
        "  try{"
        "    const gl=glCv.getContext('webgl',{preserveDrawingBuffer:true,alpha:true,antialias:true});"
        "    if(!gl){glState=false;return false;}"
        "    const vs='attribute vec3 p;attribute vec3 n;uniform mat4 mvp;varying vec3 vN;varying vec3 vP;void main(){vN=n;vP=p;gl_Position=mvp*vec4(p,1.0);}';"
        "    const fs='precision mediump float;varying vec3 vN;varying vec3 vP;uniform vec3 uCol;uniform vec3 uSec;void main(){vec3 L=normalize(vec3(0.6,0.8,0.9));float d=max(0.2,abs(dot(normalize(vN),L)));vec3 c=mix(uSec,uCol,d*0.8+0.2);float rim=pow(1.0-abs(normalize(vN).z),2.0);gl_FragColor=vec4(c+vec3(0.22)*rim,0.88);}';"
        "    function sh(tp,src){const s=gl.createShader(tp);gl.shaderSource(s,src);gl.compileShader(s);return s;}"
        "    const pr=gl.createProgram();gl.attachShader(pr,sh(gl.VERTEX_SHADER,vs));gl.attachShader(pr,sh(gl.FRAGMENT_SHADER,fs));gl.linkProgram(pr);"
        "    if(!gl.getProgramParameter(pr,gl.LINK_STATUS)){glState=false;return false;}"
        "    const rawV=[[0,1.15,0],[1.05,0,0],[0,0,1.05],[-1.05,0,0],[0,0,-1.05],[0,-1.15,0]];"
        "    const tri=[[0,1,2],[0,2,3],[0,3,4],[0,4,1],[5,2,1],[5,3,2],[5,4,3],[5,1,4]];"
        "    const pos=[],nrm=[];"
        "    tri.forEach(f=>{const a=rawV[f[0]],b=rawV[f[1]],c=rawV[f[2]];"
        "      const ux=b[0]-a[0],uy=b[1]-a[1],uz=b[2]-a[2],vx=c[0]-a[0],vy=c[1]-a[1],vz=c[2]-a[2];"
        "      let nx=uy*vz-uz*vy,ny=uz*vx-ux*vz,nz=ux*vy-uy*vx;const ln=Math.hypot(nx,ny,nz)||1;nx/=ln;ny/=ln;nz/=ln;"
        "      pos.push(...a,...b,...c);nrm.push(nx,ny,nz,nx,ny,nz,nx,ny,nz);});"
        "    const bp=gl.createBuffer();gl.bindBuffer(gl.ARRAY_BUFFER,bp);gl.bufferData(gl.ARRAY_BUFFER,new Float32Array(pos),gl.STATIC_DRAW);"
        "    const bn=gl.createBuffer();gl.bindBuffer(gl.ARRAY_BUFFER,bn);gl.bufferData(gl.ARRAY_BUFFER,new Float32Array(nrm),gl.STATIC_DRAW);"
        "    glState={gl,pr,bp,bn,cnt:tri.length*3,uMvp:gl.getUniformLocation(pr,'mvp'),uCol:gl.getUniformLocation(pr,'uCol'),uSec:gl.getUniformLocation(pr,'uSec')};"
        "    return glState;"
        "  }catch(e){glState=false;return false;}"
        "}"
        "function mat4Mul(a,b){const o=new Float32Array(16);for(let r=0;r<4;r++)for(let c=0;c<4;c++){let s=0;for(let k=0;k<4;k++)s+=a[r+k*4]*b[k+c*4];o[r+c*4]=s;}return o;}"
        "function renderWebGlCore(t,energy){"
        "  const g=initGl();if(!g)return false;"
        "  const gl=g.gl;gl.viewport(0,0,DATA.w,DATA.h);gl.enable(gl.DEPTH_TEST);gl.clearColor(0,0,0,0);gl.clear(gl.COLOR_BUFFER_BIT|gl.DEPTH_BUFFER_BIT);"
        "  const asp=DATA.w/DATA.h,f=1/Math.tan(0.45),nf=-1/99;"
        "  const proj=new Float32Array([f/asp,0,0,0,0,f,0,0,0,0,100.1*nf,-1,0,0,0.2*nf,0]);"
        "  const ay=t*1.25,ax=0.45+Math.sin(t*0.8)*0.22,cy=Math.cos(ay),sy=Math.sin(ay),cx=Math.cos(ax),sx=Math.sin(ax);"
        "  const sc=1.0+energy*0.18;"
        "  const rotY=new Float32Array([cy*sc,0,-sy*sc,0,0,sc,0,0,sy*sc,0,cy*sc,0,0,0.18,-4.5,1]);"
        "  const rotX=new Float32Array([1,0,0,0,0,cx,sx,0,0,-sx,cx,0,0,0,0,1]);"
        "  const mvp=mat4Mul(proj,mat4Mul(rotY,rotX));"
        "  gl.useProgram(g.pr);"
        "  const lp=gl.getAttribLocation(g.pr,'p');gl.bindBuffer(gl.ARRAY_BUFFER,g.bp);gl.enableVertexAttribArray(lp);gl.vertexAttribPointer(lp,3,gl.FLOAT,false,0,0);"
        "  const ln=gl.getAttribLocation(g.pr,'n');gl.bindBuffer(gl.ARRAY_BUFFER,g.bn);gl.enableVertexAttribArray(ln);gl.vertexAttribPointer(ln,3,gl.FLOAT,false,0,0);"
        "  gl.uniformMatrix4fv(g.uMvp,false,mvp);"
        "  gl.uniform3f(g.uCol,ACC[0]/255,ACC[1]/255,ACC[2]/255);"
        "  gl.uniform3f(g.uSec,SEC[0]/255,SEC[1]/255,SEC[2]/255);"
        "  gl.drawArrays(gl.TRIANGLES,0,g.cnt);gl.finish();"
        "  const px=new Uint8Array(4);gl.readPixels(Math.floor(DATA.w/2),Math.floor(DATA.h/2),1,1,gl.RGBA,gl.UNSIGNED_BYTE,px);"
        "  if(px[3]<5){glState=false;return false;}"
        "  ctx.drawImage(glCv,0,0);return true;"
        "}"
        "function proj3(x,y,z,yaw,pitch,fov,cx,cy,dist){"
        "  const cyy=Math.cos(yaw),syy=Math.sin(yaw),x1=x*cyy-z*syy,z1=x*syy+z*cyy;"
        "  const cpx=Math.cos(pitch),spx=Math.sin(pitch),y2=y*cpx-z1*spx,z2=y*spx+z1*cpx+dist;"
        "  if(z2<=0.2)return null;const k=fov/z2;return {x:cx+x1*k,y:cy-y2*k,z:z2};"
        "}"
        "function drawFloorGrid(t,cx,cy,fov){"
        "  ctx.save();ctx.strokeStyle=`rgba(${ACC[0]},${ACC[1]},${ACC[2]},0.22)`;ctx.lineWidth=1.4;"
        "  const dz=(t*1.6)%1.0;const yaw=Math.sin(t*0.35)*0.12;"
        "  for(let z=1;z<=12;z++){const zz=z-dz+1.4;const a=proj3(-5,-1.55,zz,yaw,0.22,fov,cx,cy,3.6),b=proj3(5,-1.55,zz,yaw,0.22,fov,cx,cy,3.6);"
        "    if(a&&b){ctx.beginPath();ctx.moveTo(a.x,a.y);ctx.lineTo(b.x,b.y);ctx.stroke();}}"
        "  for(let x=-5;x<=5;x++){const a=proj3(x,-1.55,1.2,yaw,0.22,fov,cx,cy,3.6),b=proj3(x,-1.55,13,yaw,0.22,fov,cx,cy,3.6);"
        "    if(a&&b){ctx.beginPath();ctx.moveTo(a.x,a.y);ctx.lineTo(b.x,b.y);ctx.stroke();}}"
        "  ctx.restore();"
        "}"
        "function drawCube3(cx3,cy3,cz3,sx,sy,sz,yaw,pitch,fov,cx,cy,dist,col){"
        "  const hx=sx/2,hy=sy/2,hz=sz/2;"
        "  const pts=[[cx3-hx,cy3-hy,cz3-hz],[cx3+hx,cy3-hy,cz3-hz],[cx3+hx,cy3+hy,cz3-hz],[cx3-hx,cy3+hy,cz3-hz],"
        "    [cx3-hx,cy3-hy,cz3+hz],[cx3+hx,cy3-hy,cz3+hz],[cx3+hx,cy3+hy,cz3+hz],[cx3-hx,cy3+hy,cz3+hz]].map(v=>proj3(v[0],v[1],v[2],yaw,pitch,fov,cx,cy,dist));"
        "  if(pts.some(p=>!p))return;"
        "  const faces=[[0,1,2,3,0.55],[4,5,6,7,0.92],[0,4,7,3,0.72],[1,5,6,2,0.78],[3,2,6,7,1.0]];"
        "  faces.sort((a,b)=>(pts[b[0]].z+pts[b[2]].z)-(pts[a[0]].z+pts[a[2]].z));"
        "  faces.forEach(f=>{ctx.beginPath();ctx.moveTo(pts[f[0]].x,pts[f[0]].y);for(let k=1;k<4;k++)ctx.lineTo(pts[f[k]].x,pts[f[k]].y);ctx.closePath();"
        "    ctx.fillStyle=`rgba(${Math.round(col[0]*f[4])},${Math.round(col[1]*f[4])},${Math.round(col[2]*f[4])},0.78)`;ctx.fill();"
        "    ctx.strokeStyle=`rgba(${ACC[0]},${ACC[1]},${ACC[2]},0.65)`;ctx.lineWidth=1.5;ctx.stroke();});"
        "}"
        "function drawSoftware3D(sc,p,t,energy,glOk){"
        "  const w=DATA.w,h=DATA.h,cx=w*0.5,cy=h*0.42,fov=Math.min(w,h)*0.78;"
        "  drawFloorGrid(t,cx,cy,fov);"
        "  const rec=sc.three_recipe||'three_orb_reactor';"
        "  if(rec==='three_holo_city'){"
        "    const yaw=0.45+t*0.35;for(let ix=-2;ix<=2;ix++)for(let iz=-1;iz<=1;iz++){"
        "      const bh=0.55+((Math.abs(ix*7+iz*13)%5)*0.32)*(0.4+0.6*Math.min(1,p*1.6));"
        "      drawCube3(ix*0.62,-1.1+bh/2,iz*0.62,0.42,bh,0.42,yaw,0.32,fov,cx,cy,4.8,(ix+iz)%2===0?ACC:SEC);}"
        "  }else if(rec==='three_breakdown_layers'){"
        "    const sep=Math.min(1,p*1.6)*0.58;const yaw=0.55+Math.sin(t*1.1)*0.45;"
        "    [-1.5,-0.5,0.5,1.5].forEach((lv,k)=>drawCube3(0,lv*sep,0,1.65,0.14,0.95,yaw,0.42,fov,cx,cy,4.6,k%2===0?ACC:SEC));"
        "  }else if(rec==='three_voxel_stack'){"
        "    const lit=Math.max(2,Math.round(12*Math.min(1,p*1.5)));const yaw=0.6+t*0.55;"
        "    for(let k=0;k<lit;k++){const bx=(k%3-1)*0.52,by=((Math.floor(k/3)%2)-0.5)*0.52,bz=(Math.floor(k/6)-0.5)*0.52;"
        "      drawCube3(bx,by,bz,0.44,0.44,0.44,yaw,0.38,fov,cx,cy,4.5,k%2===0?ACC:SEC);}"
        "  }else if(rec==='three_data_pillars'){"
        "    const yaw=0.35+Math.sin(t*0.6)*0.25;"
        "    [0.5,0.85,1.2,1.55,1.95,2.3].forEach((th,k)=>{const ch=th*Math.min(1,Math.max(0.15,p*1.5-k*0.08));"
        "      drawCube3((k-2.5)*0.48,-1.1+ch/2,0,0.32,ch,0.32,yaw,0.3,fov,cx,cy,4.9,k%2===0?ACC:SEC);});"
        "  }else{"
        "    if(!glOk){"
        "      const yaw=t*1.2,pitch=0.45+Math.sin(t*0.8)*0.22,sc0=1.15+energy*0.18;"
        "      const rawV=[[0,sc0,0],[sc0,0,0],[0,0,sc0],[-sc0,0,0],[0,0,-sc0],[0,-sc0,0]];"
        "      const pts=rawV.map(v=>proj3(v[0],v[1],v[2],yaw,pitch,fov,cx,cy,4.2));"
        "      const tri=[[0,1,2,0.95],[0,2,3,0.75],[0,3,4,0.55],[0,4,1,0.8],[5,2,1,0.7],[5,3,2,0.5],[5,4,3,0.45],[5,1,4,0.65]];"
        "      tri.sort((a,b)=>(pts[b[0]].z+pts[b[1]].z+pts[b[2]].z)-(pts[a[0]].z+pts[a[1]].z+pts[a[2]].z));"
        "      tri.forEach(f=>{const a=pts[f[0]],b=pts[f[1]],c=pts[f[2]];if(!a||!b||!c)return;"
        "        ctx.beginPath();ctx.moveTo(a.x,a.y);ctx.lineTo(b.x,b.y);ctx.lineTo(c.x,c.y);ctx.closePath();"
        "        ctx.fillStyle=`rgba(${Math.round(ACC[0]*f[3])},${Math.round(ACC[1]*f[3])},${Math.round(ACC[2]*f[3])},0.82)`;ctx.fill();"
        "        ctx.strokeStyle='#fff';ctx.lineWidth=1.4;ctx.stroke();});"
        "    }"
        "    for(let ring=0;ring<3;ring++){"
        "      ctx.beginPath();const ry=t*(0.9+ring*0.4),rp=ring*0.65+0.3;"
        "      for(let s=0;s<=36;s++){const ang=(s/36)*Math.PI*2;const r3=1.55+ring*0.24;"
        "        const q=proj3(Math.cos(ang)*r3,Math.sin(ang)*r3*0.35,Math.sin(ang)*r3*0.92,ry,rp,fov,cx,cy,4.3);"
        "        if(q){if(s===0)ctx.moveTo(q.x,q.y);else ctx.lineTo(q.x,q.y);}}"
        "      ctx.strokeStyle=`rgba(${(ring%2?SEC:ACC).join(',')},0.72)`;ctx.lineWidth=2.4;ctx.stroke();"
        "    }"
        "  }"
        "}"
        "function drawRounded(x,y,rw,rh,rad,fill,stroke,lw){"
        "  ctx.beginPath();ctx.roundRect(x,y,rw,rh,rad);if(fill){ctx.fillStyle=fill;ctx.fill();}"
        "  if(stroke){ctx.strokeStyle=stroke;ctx.lineWidth=lw||1.5;ctx.stroke();}"
        "}"
        "function wrapCenter(text,cx,y,maxW,lh,col,font,strokeCol){"
        "  ctx.font=font;ctx.textAlign='center';ctx.textBaseline='top';"
        "  const ws=String(text||'').split(/\\s+/).filter(Boolean);let line='',lines=[];"
        "  for(const wd of ws){const test=line?(line+' '+wd):wd;if(ctx.measureText(test).width>maxW&&line){lines.push(line);line=wd;}else line=test;}"
        "  if(line)lines.push(line);lines.slice(0,3).forEach((ln,i)=>{if(strokeCol){ctx.strokeStyle=strokeCol;ctx.lineWidth=5;ctx.strokeText(ln,cx,y+i*lh);}ctx.fillStyle=col;ctx.fillText(ln,cx,y+i*lh);});"
        "}"
        "window.__seekTo=function(t,energy,wordIdx){"
        "  window.__manual=true;t=Math.max(0,t||0);const w=DATA.w,h=DATA.h,e=Math.max(0,Math.min(1,energy||0.3));"
        "  const grd=ctx.createLinearGradient(0,0,0,h);grd.addColorStop(0,DATA.cTop);grd.addColorStop(1,DATA.cBot);ctx.fillStyle=grd;ctx.fillRect(0,0,w,h);"
        "  const aura=ctx.createRadialGradient(w*0.5,h*0.42,10,w*0.5,h*0.42,w*0.65);aura.addColorStop(0,`rgba(${ACC[0]},${ACC[1]},${ACC[2]},${0.28+e*0.18})`);aura.addColorStop(1,'rgba(0,0,0,0)');ctx.fillStyle=aura;ctx.fillRect(0,0,w,h);"
        "  let si=0;for(let i=0;i<DATA.scenes.length;i++){if(t>=DATA.scenes[i].start)si=i;}"
        "  const sc=DATA.scenes[si]||DATA.scenes[0];const p=Math.max(0,Math.min(1,(t-sc.start)/Math.max(0.4,sc.dur)));"
        "  const glOk=renderWebGlCore(t,e);"
        "  drawSoftware3D(sc,p,t,e,glOk);"
        "  ctx.fillStyle='rgba(255,255,255,0.12)';ctx.fillRect(0,0,w,5);ctx.fillStyle=DATA.cAcc;ctx.fillRect(0,0,w*Math.min(1,t/DATA.total),5);"
        "  drawRounded(24,28,260,38,19,'rgba(8,14,28,0.84)',DATA.cAcc,1.4);"
        "  ctx.font='800 15px system-ui';ctx.textAlign='left';ctx.textBaseline='middle';ctx.fillStyle='#f8fafc';ctx.fillText('◆ JARVIS 3D // THREE.JS',40,47);"
        "  drawRounded(w-150,28,126,38,19,'rgba(15,23,42,0.84)','rgba(148,163,184,0.35)',1.2);"
        "  ctx.textAlign='center';ctx.fillStyle=DATA.cAcc;ctx.fillText(`${si+1}/${DATA.scenes.length} · ${sc.stat||'3D'}`,w-87,47);"
        "  const cardY=h*(DATA.portrait?0.60:0.56);drawRounded(32,cardY,w-64,h*0.18,24,'rgba(8,13,28,0.88)',DATA.cAcc,1.6);"
        "  wrapCenter((sc.badge||'3D SCENE').toUpperCase(),w/2,cardY+16,w-110,24,DATA.cAcc,'900 15px system-ui');"
        "  wrapCenter(sc.title||DATA.title,w/2,cardY+46,w-100,40,'#ffffff','900 32px system-ui','#020617');"
        "  let ws=DATA.words||[];if(!ws.length){const tk=(sc.text||sc.title||'').trim().split(/\\s+/).filter(Boolean);const stp=sc.dur/Math.max(1,tk.length);ws=tk.map((wd,k)=>({w:wd,s:sc.start+k*stp,e:sc.start+(k+1)*stp}));}"
        "  let wi=(wordIdx!=null&&wordIdx>=0)?wordIdx:-1;if(wi<0&&ws.length){for(let i=0;i<ws.length;i++){if(t>=ws[i].s-0.04&&t<=ws[i].e+0.08){wi=i;break;}if(ws[i].s<=t)wi=i;}}"
        "  if(ws.length&&wi>=0){const st=Math.floor(wi/3)*3;const chunk=ws.slice(st,st+3);const cyCap=h-(DATA.portrait?112:64);"
        "    ctx.font=`900 ${DATA.portrait?42:34}px system-ui`;ctx.textBaseline='middle';let tw=0;const widths=chunk.map(o=>ctx.measureText(o.w.toUpperCase()).width+26);widths.forEach(x=>tw+=x);let cxW=(w-tw)/2;"
        "    chunk.forEach((o,k)=>{const on=(st+k)===wi;const ww=widths[k];if(on)drawRounded(cxW-4,cyCap-28,ww,56,14,'rgba(6,17,36,0.92)',DATA.cAcc,2.4);"
        "      ctx.textAlign='center';ctx.strokeStyle='#020617';ctx.lineWidth=5;ctx.strokeText(o.w.toUpperCase(),cxW+ww/2-2,cyCap);ctx.fillStyle=on?'#FFFFFF':'#F1F5F9';ctx.fillText(o.w.toUpperCase(),cxW+ww/2-2,cyCap);cxW+=ww;});}"
        "};let _t0=performance.now();window.__seekTo(0,0.3,-1);"
        "(function tick(now){if(window.__manual)return;window.__seekTo(((now-_t0)/1000)%DATA.total,0.35,-1);requestAnimationFrame(tick);})(performance.now());"
        "</script></body></html>"
    )


def _render_threejs_3d_segment(
    mp4_out: Path, w: int, h: int, seg_dur: float, si: int, three_rec: str, acc_rgb: tuple[int, int, int], sec_rgb: tuple[int, int, int], fps: int = 24
) -> bool:
    """Pure-stdlib 3D perspective wireframe+shaded animator piped directly to FFmpeg H.264."""
    if not shutil.which("ffmpeg"):
        return False
    pw = 270 if h > w else 480
    ph = 480 if h > w else 270
    render_fps = 10
    n_frames = max(6, int(math.ceil(seg_dur * render_fps)))
    ar, ag, ab = acc_rgb
    sr, sg, sb = sec_rgb
    fov = min(pw, ph) * 0.85
    cx, cy = pw // 2, int(ph * 0.42)

    # Prebuild static #040814 cosmic background template for instant per-frame copy
    bg_template = bytearray(pw * ph * 3)
    for py in range(ph):
        ty = py / float(max(1, ph - 1))
        br, bg_c, bb = int(5 + 7 * ty), int(8 + 9 * ty), int(20 + 18 * ty)
        row = bytes((br, bg_c, bb)) * pw
        bg_template[py * pw * 3 : (py + 1) * pw * 3] = row

    def _put(buf: bytearray, x: int, y: int, col: tuple[int, int, int]) -> None:
        if 0 <= x < pw and 0 <= y < ph:
            o = (y * pw + x) * 3
            buf[o], buf[o + 1], buf[o + 2] = col

    def _line(buf: bytearray, x0: int, y0: int, x1: int, y1: int, col: tuple[int, int, int]) -> None:
        dx, dy = abs(x1 - x0), abs(y1 - y0)
        sx = 1 if x0 < x1 else -1
        sy = 1 if y0 < y1 else -1
        err = dx - dy
        for _ in range(max(dx, dy) + 1):
            _put(buf, x0, y0, col)
            if x0 == x1 and y0 == y1:
                break
            e2 = 2 * err
            if e2 > -dy:
                err -= dy
                x0 += sx
            if e2 < dx:
                err += dx
                y0 += sy

    def _proj(x: float, y: float, z: float, yaw: float, pitch: float, dist: float = 4.2) -> tuple[int, int] | None:
        cyy, syy = math.cos(yaw), math.sin(yaw)
        x1, z1 = x * cyy - z * syy, x * syy + z * cyy
        cpx, spx = math.cos(pitch), math.sin(pitch)
        y2, z2 = y * cpx - z1 * spx, y * spx + z1 * cpx + dist
        if z2 <= 0.25:
            return None
        k = fov / z2
        return int(cx + x1 * k), int(cy - y2 * k)

    def _cube_wire(buf: bytearray, x0: float, y0: float, z0: float, sx: float, sy: float, sz: float, yaw: float, pitch: float, dist: float, col: tuple[int, int, int]) -> None:
        hx, hy, hz = sx * 0.5, sy * 0.5, sz * 0.5
        verts = (
            (x0 - hx, y0 - hy, z0 - hz), (x0 + hx, y0 - hy, z0 - hz),
            (x0 + hx, y0 + hy, z0 - hz), (x0 - hx, y0 + hy, z0 - hz),
            (x0 - hx, y0 - hy, z0 + hz), (x0 + hx, y0 - hy, z0 + hz),
            (x0 + hx, y0 + hy, z0 + hz), (x0 - hx, y0 + hy, z0 + hz),
        )
        pts = [_proj(v[0], v[1], v[2], yaw, pitch, dist) for v in verts]
        edges = ((0, 1), (1, 2), (2, 3), (3, 0), (4, 5), (5, 6), (6, 7), (7, 4), (0, 4), (1, 5), (2, 6), (3, 7))
        for a, b in edges:
            pa, pb = pts[a], pts[b]
            if pa and pb:
                _line(buf, pa[0], pa[1], pb[0], pb[1], col)

    cmd = [
        "ffmpeg", "-y", "-threads", "2", "-f", "image2pipe", "-vcodec", "ppm",
        "-framerate", str(render_fps), "-i", "-",
        "-vf", f"scale={w}:{h}:flags=lanczos,fps={fps},format=yuv420p",
        "-an", "-c:v", "libx264", "-preset", "ultrafast", str(mp4_out),
    ]
    header = f"P6\n{pw} {ph}\n255\n".encode("ascii")
    try:
        proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        assert proc.stdin is not None
        grid_col = (min(255, ar // 3 + 12), min(255, ag // 3 + 18), min(255, ab // 3 + 30))
        for fi in range(n_frames):
            t = si * seg_dur + fi / float(render_fps)
            p = fi / float(max(1, n_frames - 1))
            buf = bytearray(bg_template)
            dz = (t * 1.4) % 1.0
            for gz in range(1, 10):
                p0 = _proj(-4.5, -1.5, gz - dz + 1.2, 0.0, 0.24, 3.8)
                p1 = _proj(4.5, -1.5, gz - dz + 1.2, 0.0, 0.24, 3.8)
                if p0 and p1:
                    _line(buf, p0[0], p0[1], p1[0], p1[1], grid_col)
            for gx in range(-4, 5):
                p0 = _proj(float(gx), -1.5, 1.2, 0.0, 0.24, 3.8)
                p1 = _proj(float(gx), -1.5, 10.5, 0.0, 0.24, 3.8)
                if p0 and p1:
                    _line(buf, p0[0], p0[1], p1[0], p1[1], grid_col)
            yaw = t * 1.1 + si * 0.4
            if three_rec == "three_holo_city":
                for ix in (-2, -1, 0, 1, 2):
                    for iz in (-1, 0, 1):
                        bh = (0.6 + ((abs(ix * 7 + iz * 13) % 4) * 0.35)) * (0.35 + 0.65 * min(1.0, p * 1.5))
                        _cube_wire(buf, ix * 0.65, -1.1 + bh * 0.5, iz * 0.65, 0.4, bh, 0.4, yaw * 0.45, 0.35, 4.9, acc_rgb if (ix + iz) % 2 == 0 else sec_rgb)
            elif three_rec == "three_breakdown_layers":
                sep = 0.22 + min(1.0, p * 1.4) * 0.42
                for k in range(4):
                    _cube_wire(buf, 0.0, (k - 1.5) * sep, 0.0, 1.6, 0.14, 0.9, 0.5 + math.sin(t) * 0.5, 0.42, 4.6, acc_rgb if k % 2 == 0 else sec_rgb)
            elif three_rec == "three_data_pillars":
                for k, th in enumerate((0.5, 0.85, 1.2, 1.65, 2.0, 2.35)):
                    ch = th * min(1.0, max(0.15, p * 1.45 - k * 0.07))
                    _cube_wire(buf, (k - 2.5) * 0.48, -1.1 + ch * 0.5, 0.0, 0.32, ch, 0.32, 0.35 + math.sin(t * 0.7) * 0.25, 0.3, 4.9, acc_rgb if k % 2 == 0 else sec_rgb)
            elif three_rec == "three_voxel_stack":
                for k in range(max(2, int(12 * min(1.0, p * 1.4)))):
                    _cube_wire(buf, ((k % 3) - 1) * 0.52, (((k // 3) % 2) - 0.5) * 0.52, ((k // 6) - 0.5) * 0.52, 0.42, 0.42, 0.42, yaw * 0.6, 0.38, 4.5, acc_rgb if k % 2 == 0 else sec_rgb)
            else:
                oct_v = ((0.0, 1.15, 0.0), (1.05, 0.0, 0.0), (0.0, 0.0, 1.05), (-1.05, 0.0, 0.0), (0.0, 0.0, -1.05), (0.0, -1.15, 0.0))
                pts = [_proj(v[0], v[1], v[2], yaw, 0.4 + math.sin(t) * 0.2, 4.1) for v in oct_v]
                for a, b in ((0, 1), (0, 2), (0, 3), (0, 4), (5, 1), (5, 2), (5, 3), (5, 4), (1, 2), (2, 3), (3, 4), (4, 1)):
                    pa, pb = pts[a], pts[b]
                    if pa and pb:
                        _line(buf, pa[0], pa[1], pb[0], pb[1], acc_rgb)
                for ring in range(2):
                    r3 = 1.55 + ring * 0.28
                    prev_pt = None
                    for s in range(21):
                        ang = (s / 20.0) * math.pi * 2.0
                        pt = _proj(math.cos(ang) * r3, math.sin(ang) * r3 * 0.32, math.sin(ang) * r3 * 0.92, yaw * (0.8 + ring * 0.4), 0.3 + ring * 0.6, 4.1)
                        if prev_pt and pt:
                            _line(buf, prev_pt[0], prev_pt[1], pt[0], pt[1], sec_rgb if ring else (226, 232, 240))
                        prev_pt = pt
            for st_i in range(16):
                sx = int((math.sin(st_i * 1.9 + t * 0.3) * 0.44 + 0.5) * pw)
                sy = int((st_i * 37 + int(t * 24)) % ph)
                _put(buf, sx, sy, (226, 232, 240))
            proc.stdin.write(header)
            proc.stdin.write(bytes(buf))
        proc.stdin.close()
        proc.wait(timeout=35)
        return proc.returncode == 0 and mp4_out.is_file()
    except Exception:
        return False


def scaffold_remotion_three_project(
    prompt: str,
    out_dir: Path,
    scenes: list[dict[str, Any]] | None = None,
    aspect: int = 0,
    dur: int = 16,
    words: list[dict[str, Any]] | None = None,
) -> dict[str, Any]:
    """Generate a ready-to-render @remotion/three <ThreeCanvas> + useCurrentFrame() workspace."""
    out_dir.mkdir(parents=True, exist_ok=True)
    stamp = int(time.time())
    proj_dir = out_dir / f"remotion_three_{stamp}"
    src_dir = proj_dir / "src"
    src_dir.mkdir(parents=True, exist_ok=True)
    w, h = (1080, 1920) if int(aspect or 0) == 0 else (1920, 1080)
    fps = 30
    total_frames = max(60, int(dur or 16) * fps)
    clean_title = str(prompt or "JarvisOS 3D Studio").strip()[:80]
    sc_list = scenes or [{"badge": "3D CORE", "title": clean_title, "text": clean_title, "start": 0.0, "dur": float(dur or 16)}]

    (proj_dir / "package.json").write_text(
        json.dumps(
            {
                "name": f"jarvis-remotion-three-{stamp}",
                "version": "1.0.0",
                "private": True,
                "scripts": {
                    "studio": "remotion studio src/index.ts",
                    "render": "remotion render src/index.ts JarvisThree3D out.mp4 --gl=angle",
                },
                "dependencies": {
                    "@react-three/fiber": "^8.17.10",
                    "@remotion/cli": "^4.0.0",
                    "@remotion/three": "^4.0.0",
                    "react": "^18.3.1",
                    "react-dom": "^18.3.1",
                    "remotion": "^4.0.0",
                    "three": "^0.169.0",
                },
                "devDependencies": {"@types/react": "^18.3.1", "@types/three": "^0.169.0", "typescript": "^5.6.0"},
            },
            indent=2,
        ),
        encoding="utf-8",
    )
    (proj_dir / "remotion.config.ts").write_text(
        'import { Config } from "@remotion/cli/config";\n'
        'Config.setChromiumOpenGlRenderer("angle");\n'
        'Config.setVideoImageFormat("jpeg");\n',
        encoding="utf-8",
    )
    (proj_dir / "tsconfig.json").write_text(
        json.dumps(
            {
                "compilerOptions": {
                    "target": "ES2022",
                    "module": "ESNext",
                    "moduleResolution": "bundler",
                    "jsx": "react-jsx",
                    "strict": True,
                    "skipLibCheck": True,
                },
                "include": ["src"],
            },
            indent=2,
        ),
        encoding="utf-8",
    )
    (proj_dir / "src" / "index.ts").write_text(
        'import { registerRoot } from "remotion";\n'
        'import { RemotionRoot } from "./Root";\n'
        "registerRoot(RemotionRoot);\n",
        encoding="utf-8",
    )
    (proj_dir / "src" / "Root.tsx").write_text(
        'import React from "react";\n'
        'import { Composition } from "remotion";\n'
        'import { JarvisThreeScene } from "./JarvisThreeScene";\n\n'
        "export const RemotionRoot: React.FC = () => (\n"
        "  <Composition\n"
        '    id="JarvisThree3D"\n'
        "    component={JarvisThreeScene}\n"
        f"    durationInFrames={{{total_frames}}}\n"
        f"    fps={{{fps}}}\n"
        f"    width={{{w}}}\n"
        f"    height={{{h}}}\n"
        "  />\n"
        ");\n",
        encoding="utf-8",
    )
    scenes_json = json.dumps(sc_list, ensure_ascii=False)
    words_json = json.dumps(words or [], ensure_ascii=False)
    (proj_dir / "src" / "JarvisThreeScene.tsx").write_text(
        'import React from "react";\n'
        'import { ThreeCanvas } from "@remotion/three";\n'
        'import { AbsoluteFill, Sequence, useCurrentFrame, useVideoConfig } from "remotion";\n\n'
        f"const TITLE = {json.dumps(clean_title)};\n"
        f"const SCENES = {scenes_json} as Array<{{badge:string;title:string;text:string;start:number;dur:number}}>;\n"
        f"const WORDS = {words_json} as Array<{{word:string;start:number;end:number}}>;\n\n"
        "export const JarvisThreeScene: React.FC = () => {\n"
        "  const frame = useCurrentFrame();\n"
        "  const { width, height, fps } = useVideoConfig();\n"
        "  const t = frame / fps;\n"
        "  const rotY = frame * 0.035;\n"
        "  const rotX = 0.35 + Math.sin(t * 0.9) * 0.2;\n"
        "  let activeSc = SCENES[0];\n"
        "  for (const s of SCENES) { if (t >= (s.start || 0)) activeSc = s; }\n"
        "  const activeWord = WORDS.find((wd) => t >= wd.start && t <= wd.end)?.word || activeSc?.title || TITLE;\n"
        "  return (\n"
        '    <AbsoluteFill style={{ backgroundColor: "#040814" }}>\n'
        "      <ThreeCanvas width={width} height={height} camera={{ position: [0, 0.5, 5.2], fov: 48 }}>\n"
        "        <ambientLight intensity={0.45} />\n"
        "        <directionalLight position={[4, 6, 5]} intensity={1.1} color=\"#22D3EE\" />\n"
        "        <pointLight position={[-4, -2, 3]} intensity={0.8} color=\"#A855F7\" />\n"
        '        <Sequence layout="none">\n'
        "          <group rotation={[rotX, rotY, 0]}>\n"
        "            <mesh>\n"
        "              <icosahedronGeometry args={[1.25, 0]} />\n"
        '              <meshStandardMaterial color="#22D3EE" metalness={0.7} roughness={0.2} />\n'
        "            </mesh>\n"
        "            <mesh rotation={[Math.PI / 2.2, 0, rotY * 0.6]}>\n"
        "              <torusGeometry args={[1.85, 0.04, 16, 64]} />\n"
        '              <meshStandardMaterial color="#A855F7" emissive="#6366F1" emissiveIntensity={0.6} />\n'
        "            </mesh>\n"
        "          </group>\n"
        "          <gridHelper args={[14, 14, \"#22D3EE\", \"#1E293B\"]} position={[0, -1.9, 0]} />\n"
        "        </Sequence>\n"
        "      </ThreeCanvas>\n"
        '      <AbsoluteFill style={{ justifyContent: "space-between", padding: 36, pointerEvents: "none" }}>\n'
        '        <div style={{ color: "#22D3EE", fontWeight: 900, fontSize: 22 }}>JARVIS // @REMOTION/THREE</div>\n'
        '        <div style={{ textAlign: "center", color: "#FFFFFF", fontSize: 44, fontWeight: 900, textShadow: "0 6px 20px #000" }}>\n'
        "          {String(activeWord).toUpperCase()}\n"
        "        </div>\n"
        "      </AbsoluteFill>\n"
        "    </AbsoluteFill>\n"
        "  );\n"
        "};\n",
        encoding="utf-8",
    )
    (proj_dir / "render_three.sh").write_text(
        "#!/usr/bin/env bash\nset -e\n"
        "cd \"$(dirname \"$0\")\"\n"
        "if command -v pnpm >/dev/null 2>&1; then\n"
        "  [ -d node_modules ] || pnpm install\n"
        "  pnpm exec remotion render src/index.ts JarvisThree3D out.mp4 --gl=angle\n"
        "else\n"
        "  [ -d node_modules ] || npm install --no-audit --no-fund\n"
        "  npx remotion render src/index.ts JarvisThree3D out.mp4 --gl=angle\n"
        "fi\n",
        encoding="utf-8",
    )
    try:
        os.chmod(proj_dir / "render_three.sh", 0o755)
    except Exception:
        pass
    return {
        "ok": True,
        "project_dir": str(proj_dir),
        "entry_file": str(proj_dir / "src" / "JarvisThreeScene.tsx"),
        "render_script": str(proj_dir / "render_three.sh"),
        "render_cmd": f"cd '{proj_dir}' && bash render_three.sh",
        "files": [
            "package.json",
            "remotion.config.ts",
            "tsconfig.json",
            "src/index.ts",
            "src/Root.tsx",
            "src/JarvisThreeScene.tsx",
            "render_three.sh",
        ],
    }


def build_motion_html(
    prompt: str,
    scenes: list[dict[str, Any]],
    words: list[dict[str, Any]],
    w: int = 720,
    h: int = 1280,
    total_dur: float = 16.0,
    custom_html: str = "",
) -> str:
    """Build deterministic self-contained 12-template HTML5 + CSS3 + SVG WAAPI studio animation preview."""
    if custom_html and len(custom_html.strip()) > 160 and "__seekTo" in custom_html:
        return custom_html
    portrait = h > w
    seed = abs(sum(ord(c) for c in str(prompt or "jarvis")) + int(time.time() // 3))
    c_top, c_bot, c_acc, c_sec = _PALETTES[seed % len(_PALETTES)]
    payload = json.dumps({
        "title": str(prompt or "JarvisOS Studio")[:72],
        "total": max(1.0, float(total_dur)),
        "w": w,
        "h": h,
        "cAcc": c_acc,
        "cSec": c_sec,
        "scenes": scenes,
        "words": words,
    })
    return (
        "<!doctype html><html><head><meta charset='utf-8'>"
        f"<meta name='viewport' content='width={w},initial-scale=1'>"
        "<style>"
        "*{box-sizing:border-box;margin:0;padding:0}"
        f"html,body{{width:100%;height:100%;background:{c_top};color:#f8fafc;font-family:system-ui,-apple-system,sans-serif;overflow:hidden}}"
        f".stage{{position:relative;width:100vw;height:100vh;background:radial-gradient(circle at 22% 18%,{c_acc}2e,transparent 48%),radial-gradient(circle at 80% 78%,{c_sec}2c,transparent 52%),linear-gradient(165deg,{c_top},{c_bot});display:flex;flex-direction:column;align-items:center;justify-content:center;padding:28px;overflow:hidden}}"
        ".grid{position:absolute;inset:-48px;opacity:.16;background-image:linear-gradient(rgba(255,255,255,.16) 1px,transparent 1px),linear-gradient(90deg,rgba(255,255,255,.16) 1px,transparent 1px);background-size:44px 44px}"
        f".prog{{position:absolute;top:0;left:0;height:5px;background:linear-gradient(90deg,{c_acc},{c_sec});width:0%;z-index:30}}"
        ".topHook{font-size:38px;font-weight:900;text-align:center;line-height:1.12;margin-bottom:16px;text-transform:uppercase}"
        f".pill{{display:inline-block;padding:6px 16px;border-radius:999px;background:{c_acc}24;border:1px solid {c_acc}88;color:{c_acc};font-size:14px;font-weight:900;margin-bottom:12px}}"
        f".card{{position:relative;width:min(92vw,660px);border-radius:26px;overflow:hidden;padding:28px;background:rgba(12,19,38,.94);border:1.5px solid {c_acc}88;box-shadow:0 24px 64px rgba(0,0,0,.58);z-index:10}}"
        f".phone{{width:min(84vw,380px);border-radius:36px;padding:18px;background:linear-gradient(180deg,#0b1224,#050814);border:3px solid rgba(255,255,255,.22);box-shadow:0 24px 64px rgba(0,0,0,.7),0 0 36px {c_acc}33;z-index:10}}"
        f".statVal{{font-size:70px;font-weight:900;font-variant-numeric:tabular-nums;color:{c_acc};text-align:center;line-height:1}}"
        f".h1{{font-size:{36 if portrait else 32}px;font-weight:900;line-height:1.16;margin-bottom:10px}}"
        ".bento{display:flex;flex-direction:column;gap:10px}.tile{padding:12px 14px;border-radius:14px;background:rgba(255,255,255,.06);border:1px solid rgba(255,255,255,.1)}"
        ".term{padding:14px;border-radius:14px;background:#020617;font-family:ui-monospace,monospace;font-size:16px;color:#93c5fd}"
        ".hazard{position:absolute;left:-40px;right:-40px;height:26px;background:repeating-linear-gradient(-45deg,#fbbf24,#fbbf24 18px,#111827 18px,#111827 36px)}"
        f".cap{{position:absolute;bottom:30px;left:20px;right:20px;text-align:center;font-size:{44 if portrait else 36}px;font-weight:950;z-index:25}}"
        ".capBox{display:inline-block;padding:4px 8px}"
        f".wOn{{display:inline-block;color:#FACC15;-webkit-text-stroke:3px #020617;paint-order:stroke fill;transform:scale(1.12);text-shadow:0 8px 20px rgba(0,0,0,.95);margin:0 5px}}.wOff{{display:inline-block;color:#fff;-webkit-text-stroke:2.5px #020617;paint-order:stroke fill;text-shadow:0 6px 16px rgba(0,0,0,.9);margin:0 5px}}"
        ".wm{margin-top:4px;font-size:12px;font-weight:800;letter-spacing:2px;color:rgba(255,255,255,.45)}"
        "</style></head><body><div class='stage'><div class='grid' id='bg'></div><div class='prog' id='pb'></div><div id='hero'></div>"
        "<div class='cap'><div class='capBox' id='cap'></div><div class='wm'>@JARVIS.STUDIO</div></div></div><script>"
        f"const DATA={payload};const ease=t=>1-Math.pow(1-Math.max(0,Math.min(1,t)),3);"
        "const esc=s=>String(s||'').replace(/[&<>]/g,c=>c==='&'?'&amp;':c==='<'?'&lt;':'&gt;');"
        "function renderScene(sc,p,eo,t){"
        "  const r=sc.recipe||'hero_spotlight';"
        "  if(r==='phone_hud_orb'){const r1=(t*52)%360,r2=-(t*36)%360;"
        "    return `<div class='topHook'>${esc(sc.title)}</div><div class='phone' style='opacity:${eo};transform:scale(${0.93+0.07*eo})'>"
        "      <svg viewBox='0 0 280 210' style='width:100%;display:block'>"
        "        <circle cx='140' cy='102' r='70' fill='none' stroke='${DATA.cAcc}' stroke-width='3' stroke-dasharray='16 9' transform='rotate(${r1} 140 102)'/>"
        "        <circle cx='140' cy='102' r='50' fill='none' stroke='${DATA.cSec}' stroke-width='4' stroke-dasharray='10 8' transform='rotate(${r2} 140 102)'/>"
        "        <circle cx='140' cy='102' r='22' fill='${DATA.cAcc}' opacity='.85'/>"
        "      </svg><div style='text-align:center;font-weight:800;color:${DATA.cAcc}'>${esc(sc.badge)}</div>"
        "      <div style='margin-top:8px;font-size:14px;color:#e2e8f0;text-align:center'>${esc(sc.text)}</div></div>`;}"
        "  if(r==='dot_matrix_100'){const lit=Math.max(8,Math.round(100*Math.min(1,ease(p*1.5))));let ds='';"
        "    for(let row=0;row<10;row++)for(let col=0;col<10;col++){const idx=row*10+col;ds+=`<circle cx='${22+col*28}' cy='${18+row*22}' r='9' fill='${idx<lit?(idx<25?DATA.cAcc:DATA.cSec):'rgba(255,255,255,.15)'}'/>`;}"
        "    return `<div class='pill'>${esc(sc.badge)}</div><div class='statVal'>${esc(sc.stat||'100+')}</div><div class='card'><svg viewBox='0 0 300 236' style='width:100%'>${ds}</svg><div class='h1' style='text-align:center;font-size:28px'>${esc(sc.title)}</div></div>`;}"
        "  if(r==='progress_ring'){const pr=Math.min(1,ease(p*1.5));const C=2*Math.PI*100;return `<div class='pill'>${esc(sc.badge)}</div><svg viewBox='0 0 300 250' style='width:min(80vw,360px)'><circle cx='150' cy='125' r='100' fill='none' stroke='rgba(255,255,255,.14)' stroke-width='16'/><circle cx='150' cy='125' r='100' fill='none' stroke='${DATA.cAcc}' stroke-width='16' stroke-linecap='round' stroke-dasharray='${C}' stroke-dashoffset='${C*(1-pr*0.86)}' transform='rotate(-90 150 125)'/><text x='150' y='136' text-anchor='middle' fill='#fff' font-size='44' font-weight='900'>${esc(sc.stat||'99%')}</text></svg><div class='topHook' style='font-size:30px'>${esc(sc.title)}</div>`;}"
        "  if(r==='node_network'){const pr=Math.min(1,ease(p*1.5));let ln='',nd='';for(let k=0;k<8;k++){const a=(k/8)*Math.PI*2;const x=150+94*pr*Math.cos(a),y=125+94*pr*Math.sin(a);ln+=`<line x1='150' y1='125' x2='${x}' y2='${y}' stroke='rgba(255,255,255,.5)' stroke-width='2.5'/>`;nd+=`<circle cx='${x}' cy='${y}' r='15' fill='${k%2?DATA.cAcc:DATA.cSec}' stroke='#fff' stroke-width='2'/>`;}return `<div class='pill'>${esc(sc.badge)}</div><svg viewBox='0 0 300 250' style='width:min(82vw,360px)'>${ln}${nd}<circle cx='150' cy='125' r='32' fill='${DATA.cAcc}'/><text x='150' y='131' text-anchor='middle' fill='#040814' font-size='14' font-weight='900'>CORE</text></svg><div class='topHook' style='font-size:28px'>${esc(sc.title)}</div>`;}"
        "  if(r==='growth_bar_chart'){const pr=Math.min(1,ease(p*1.5));let br='',pts=[];[40,68,94,126,162,198].forEach((hv,k)=>{const bh=Math.round(hv*Math.min(1,Math.max(0,pr*1.3-k*0.09)));const x=26+k*44,y=218-bh;pts.push(`${x+16},${y-10}`);br+=`<rect x='${x}' y='${y}' width='32' height='${bh}' rx='8' fill='${k%2?DATA.cSec:DATA.cAcc}'/>`;});return `<div class='card'><div class='pill'>${esc(sc.badge)}</div><svg viewBox='0 0 300 230' style='width:100%'>${br}<polyline points='${pts.join(' ')}' fill='none' stroke='#22c55e' stroke-width='5' stroke-linecap='round'/></svg><div class='h1' style='text-align:center'>${esc(sc.title)}</div></div>`;}"
        "  if(r==='social_follow_cta'){const cl=p>0.4;return `<div class='card' style='text-align:center'><div class='pill'>${esc(sc.badge)}</div><div><span style='display:inline-block;padding:14px 28px;border-radius:999px;font-size:24px;font-weight:900;background:${cl?'#22c55e':'#2563eb'};color:#fff'>${cl?'✓ Following':'+ Follow'}</span></div><div style='margin-top:20px;padding:12px 16px;border-radius:999px;background:#fff;color:#0f172a;font-weight:800'>💬 ${esc(sc.title)}</div></div>`;}"
        "  if(r==='warning_hazard'){return `<div class='hazard' style='top:88px'></div><div class='pill' style='background:#ef444433;border-color:#ef4444;color:#fca5a5'>${esc(sc.badge)}</div><svg viewBox='0 0 140 120' style='width:140px;display:block;margin:8px auto'><polygon points='70,10 130,110 10,110' fill='#fbbf24' stroke='#111827' stroke-width='6'/><text x='70' y='92' text-anchor='middle' fill='#111827' font-size='54' font-weight='900'>!</text></svg><div class='topHook'>${esc(sc.title)}</div><div class='hazard' style='bottom:135px'></div>`;}"
        "  if(r==='terminal_code'){return `<div class='card'><div class='pill'>${esc(sc.badge)}</div><div class='h1'>${esc(sc.title)}</div><div class='term'>$ jarvis --motion<br>&gt; ${esc(sc.text.slice(0,Math.max(6,Math.round(sc.text.length*Math.min(1,p*1.4)))))}_</div></div>`;}"
        "  if(r==='bento_stagger'){const pts=sc.text.split(/[,;.।]/).filter(Boolean).slice(0,3);return `<div class='card'><div class='pill'>${esc(sc.badge)}</div><div class='h1'>${esc(sc.title)}</div><div class='bento'>`+pts.map(x=>`<div class='tile'>${esc(x.trim())}</div>`).join('')+`</div></div>`;}"
        "  if(r==='kinetic_hook_split'){const wds=(sc.title||DATA.title).split(/\\s+/);const hf=Math.max(1,Math.ceil(wds.length/2));return `<div class='pill'>${esc(sc.badge)}</div><div class='topHook' style='font-size:46px'>${esc(wds.slice(0,hf).join(' '))}</div><div class='topHook' style='font-size:48px;color:${DATA.cAcc}'>${esc(wds.slice(hf).join(' ')||sc.badge)}</div>`;}"
        "  if(r==='documentary_cut'){return `<div class='pill' style='background:#ef444433;border-color:#ef4444;color:#fca5a5'>● ARCHIVE // ${esc(sc.badge)}</div><div class='card' style='border-left:5px solid ${DATA.cAcc}'><div class='h1'>${esc(sc.title)}</div><div style='color:#cbd5e1;font-size:18px'>${esc(sc.text)}</div></div>`;}"
        "  return `<div class='card'><div class='pill'>${esc(sc.badge)}</div><div class='h1'>${esc(sc.title)}</div><div style='color:#cbd5e1;font-size:19px'>${esc(sc.text)}</div></div>`;"
        "}"
        "window.__seekTo=function(t,energy,wordIdx){"
        "  window.__manual=true;t=Math.max(0,t||0);document.getElementById('pb').style.width=Math.min(100,(t/DATA.total)*100)+'%';"
        "  document.getElementById('bg').style.transform=`translate3d(0,${(-t*22)%44}px,0)`;"
        "  let si=0;for(let i=0;i<DATA.scenes.length;i++){if(t>=DATA.scenes[i].start)si=i;}"
        "  const sc=DATA.scenes[si]||DATA.scenes[0];const p=Math.max(0,Math.min(1,(t-sc.start)/Math.max(.4,sc.dur)));"
        "  const eo=ease(Math.min(1,(t-sc.start)/.35));"
        "  document.getElementById('hero').innerHTML=renderScene(sc,p,eo,t);"
        "  let ws=DATA.words||[];if(!ws.length){const tk=(sc.text||sc.title||'').trim().split(/\\s+/).filter(Boolean);const stp=sc.dur/Math.max(1,tk.length);ws=tk.map((w,k)=>({w,s:sc.start+k*stp,e:sc.start+(k+1)*stp}));}"
        "  let wi=(wordIdx!=null&&wordIdx>=0)?wordIdx:-1;"
        "  if(wi<0&&ws.length){for(let i=0;i<ws.length;i++){if(t>=ws[i].s-0.04&&t<=ws[i].e+0.08){wi=i;break;}if(ws[i].s<=t)wi=i;}}"
        "  const cap=document.getElementById('cap');"
        "  if(ws.length&&wi>=0){const st=Math.floor(wi/2)*2;cap.innerHTML=ws.slice(st,st+2).map((o,k)=>`<span class='${(st+k)===wi?'wOn':'wOff'}'>${esc(o.w.toUpperCase())}</span>`).join(' ');}"
        "  else{cap.innerHTML=`<span class='wOff'>${esc(sc.title)}</span>`;}"
        "};let _t0=performance.now();window.__seekTo(0,0.2,-1);"
        "(function tick(now){if(window.__manual)return;window.__seekTo(((now-_t0)/1000)%DATA.total,0.35,-1);requestAnimationFrame(tick);})(performance.now());"
        "</script></body></html>"
    )


def _ffmpeg_has_ass() -> bool:
    if not shutil.which("ffmpeg"):
        return False
    try:
        r = subprocess.run(["ffmpeg", "-filters"], capture_output=True, text=True, timeout=5)
        return bool(re.search(r"\bass\b", r.stdout + r.stderr))
    except Exception:
        return False


def _fmt_ass_ts(sec: float) -> str:
    s = max(0.0, float(sec))
    h = int(s // 3600)
    m = int((s % 3600) // 60)
    rem = s % 60.0
    cs = int(round((rem - int(rem)) * 100)) % 100
    return f"{h}:{m:02d}:{int(rem):02d}.{cs:02d}"


def _write_ass_karaoke(
    ass_path: Path,
    words: list[dict[str, Any]],
    w: int,
    h: int,
    scenes_meta: list[dict[str, Any]] | None = None,
    title: str = "JARVIS OS",
) -> None:
    fs = 54 if h > w else 44
    lines = [
        "[Script Info]",
        "ScriptType: v4.00+",
        f"PlayResX: {w}",
        f"PlayResY: {h}",
        "",
        "[V4+ Styles]",
        "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding",
        f"Style: JarvisPop,Sans,{fs},&H00EED322,&H00FFFFFF,&H00170602,&H90180904,-1,0,0,0,100,100,1.5,0,1,4,2,2,28,28,118,1",
        f"Style: JarvisPill,Sans,{max(20, fs // 2)},&H00F8FAFC,&H00EED322,&H0028180A,&HCC180B07,-1,0,0,0,100,100,1.0,0,3,8,0,7,28,28,28,1",
        f"Style: JarvisHero,Sans,{int(fs * 0.96)},&H00FFFFFF,&H00EED322,&H00170602,&H00000000,-1,0,0,0,100,100,0.4,0,1,3,2,5,48,48,24,1",
        f"Style: JarvisWm,Sans,{int(fs * 2.5)},&HEFFFFFFF,&HEFFFFFFF,&HEF000000,&H00000000,-1,0,0,0,100,100,4.0,0,1,0,0,5,24,24,24,1",
        "",
        "[Events]",
        "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text",
    ]
    total_sc = len(scenes_meta or [])
    for si, sm in enumerate(scenes_meta or []):
        s_val = float(sm.get("start", 0.0))
        e_val = float(sm.get("end") or (s_val + max(0.5, float(sm.get("dur") or 2.0))))
        s_t = _fmt_ass_ts(s_val)
        e_t = _fmt_ass_ts(e_val)
        sc_title = re.sub(r"[{}\\\n]+", " ", str(sm.get("title") or title or "JARVIS OS")).strip()
        if len(sc_title) > 36:
            cut = sc_title[:36].rsplit(" ", 1)[0].strip()
            if len(cut) >= 12:
                sc_title = cut
        wm_word = (sc_title.split()[0] if sc_title.split() else "JARVIS").upper()[:9]
        badge = re.sub(r"[{}\\\n]+", " ", str(sm.get("badge") or f"STEP {si + 1:02d}")).strip().upper()[:14]
        lines.append(f"Dialogue: 0,{s_t},{e_t},JarvisWm,,0,0,0,,{{\\an5\\pos({w // 2},{int(h * 0.44)})}}{wm_word}")
        lines.append(
            f"Dialogue: 2,{s_t},{e_t},JarvisPill,,0,0,0,,"
            f"{{\\an7\\pos(28,28)\\3c&H20120B&}}{{\\c&HEED322&}}● {{\\c&HF8FAFC&}}JARVIS OS // {badge}"
        )
        lines.append(
            f"Dialogue: 2,{s_t},{e_t},JarvisPill,,0,0,0,,"
            f"{{\\an9\\pos({w - 28},28)\\3c&H20120B&}}{{\\c&HEED322&}}{si + 1:02d} / {max(1, total_sc):02d}"
        )
        hero_y = int(h * (0.64 if (si % 4) in (0, 2) else 0.58))
        if (si % 4) == 3:
            hero_txt = f"{{\\fnmonospace\\an4\\pos({int(w * 0.14)},{int(h * 0.39)})\\c&HEED322&}}$ jarvis-os --run\\N{{\\c&H99D334&}}✓ {sc_title[:24]}"
            lines.append(f"Dialogue: 3,{s_t},{e_t},JarvisHero,,0,0,0,,{hero_txt}")
        else:
            lines.append(f"Dialogue: 3,{s_t},{e_t},JarvisHero,,0,0,0,,{{\\an5\\pos({w // 2},{hero_y})}}{sc_title}")

    for idx in range(0, len(words), 3):
        chunk = words[idx : idx + 3]
        if not chunk:
            continue
        st = float(chunk[0].get("start", 0.0))
        en = max(st + 0.22, float(chunk[-1].get("end", st + 0.5)))
        k_parts = []
        for wd in chunk:
            cs = max(6, int(round((float(wd.get("end", st + 0.25)) - float(wd.get("start", st))) * 100)))
            clean_w = re.sub(r"[{}\\\n]", "", str(wd.get("word") or "")).strip().upper()
            if clean_w:
                k_parts.append(f"{{\\kf{cs}}}{clean_w}")
        if k_parts:
            lines.append(f"Dialogue: 4,{_fmt_ass_ts(st)},{_fmt_ass_ts(en)},JarvisPop,,0,0,0,,{'   '.join(k_parts)}")
    ass_path.write_text("\n".join(lines), encoding="utf-8")


def _draw_hud_ppm(out_path: Path, pw: int, ph: int, si: int, acc_rgb: tuple[int, int, int]) -> None:
    """Fast pure-stdlib #070B14 JarvisOS cosmic HUD rasterizer (zero PIL dependency)."""
    buf = bytearray(pw * ph * 3)
    cx, cy = pw // 2, int(ph * 0.42)
    step = max(16, pw // 10)
    ar, ag, ab = acc_rgb
    for py in range(ph):
        t_y = py / float(max(1, ph - 1))
        base_r = int(7 + 5 * t_y)
        base_g = int(11 + 7 * t_y)
        base_b = int(20 + 16 * t_y)
        on_hgrid = (py % step == 0)
        off = py * pw * 3
        for px in range(pw):
            d = math.hypot(px - cx, py - cy)
            glow = max(0.0, 1.0 - d / (pw * 0.65))
            r = base_r + int(ar * 0.20 * glow)
            g = base_g + int(ag * 0.20 * glow)
            b = base_b + int(ab * 0.22 * glow)
            if on_hgrid or (px % step == 0):
                r += 7
                g += 10
                b += 16
            buf[off + px * 3] = min(255, r)
            buf[off + px * 3 + 1] = min(255, g)
            buf[off + px * 3 + 2] = min(255, b)

    def _put(x: int, y: int, col: tuple[int, int, int]) -> None:
        if 0 <= x < pw and 0 <= y < ph:
            o = (y * pw + x) * 3
            buf[o], buf[o + 1], buf[o + 2] = col

    def _rect(x0: int, y0: int, x1: int, y1: int, col: tuple[int, int, int], fill: bool = True) -> None:
        xa, xb = max(0, min(x0, x1)), min(pw - 1, max(x0, x1))
        ya, yb = max(0, min(y0, y1)), min(ph - 1, max(y0, y1))
        if fill:
            for yy in range(ya, yb + 1):
                for xx in range(xa, xb + 1):
                    _put(xx, yy, col)
        else:
            for xx in range(xa, xb + 1):
                _put(xx, ya, col)
                _put(xx, yb, col)
            for yy in range(ya, yb + 1):
                _put(xa, yy, col)
                _put(xb, yy, col)

    def _circle(xc: int, yc: int, rad: int, col: tuple[int, int, int], fill: bool = False) -> None:
        r2 = rad * rad
        for dy in range(-rad, rad + 1):
            for dx in range(-rad, rad + 1):
                d2 = dx * dx + dy * dy
                if (fill and d2 <= r2) or (not fill and abs(d2 - r2) <= max(rad * 2, 3)):
                    _put(xc + dx, yc + dy, col)

    mode = si % 4
    if mode == 0:
        _circle(cx, cy - ph // 16, int(pw * 0.24), acc_rgb, fill=False)
        _circle(cx, cy - ph // 16, int(pw * 0.16), (99, 102, 241), fill=False)
        s_half = max(10, pw // 14)
        _rect(cx - s_half, cy - ph // 16 - s_half, cx + s_half, cy - ph // 16 + s_half, (11, 18, 36), fill=True)
        _rect(cx - s_half, cy - ph // 16 - s_half, cx + s_half, cy - ph // 16 + s_half, acc_rgb, fill=False)
        _circle(cx, cy - ph // 16, max(4, s_half // 3), acc_rgb, fill=True)
    elif mode == 1:
        _rect(int(pw * 0.10), int(ph * 0.25), int(pw * 0.90), int(ph * 0.52), (11, 18, 36), fill=True)
        _rect(int(pw * 0.10), int(ph * 0.25), int(pw * 0.90), int(ph * 0.52), acc_rgb, fill=False)
        for rr in range(5):
            for cc in range(12):
                dot_col = acc_rgb if rr * 12 + cc < 24 else ((52, 211, 153) if rr * 12 + cc < 46 else (45, 55, 72))
                _circle(int(pw * 0.16 + cc * pw * 0.06), int(ph * 0.30 + rr * ph * 0.032), max(3, pw // 70), dot_col, fill=True)
        _rect(int(pw * 0.16), int(ph * 0.47), int(pw * 0.84), int(ph * 0.49), (30, 41, 59), fill=True)
        _rect(int(pw * 0.16), int(ph * 0.47), int(pw * 0.72), int(ph * 0.49), (16, 185, 129), fill=True)
    elif mode == 2:
        orb = int(pw * 0.23)
        _circle(cx, cy - ph // 18, orb, (45, 75, 105), fill=False)
        _circle(cx, cy - ph // 18, max(12, pw // 14), (11, 18, 36), fill=True)
        _circle(cx, cy - ph // 18, max(12, pw // 14), acc_rgb, fill=False)
        for k in range(6):
            ang = k * math.pi / 3.0 - math.pi / 2.0
            sx = cx + int(orb * math.cos(ang))
            sy = (cy - ph // 18) + int(orb * math.sin(ang))
            _circle(sx, sy, max(6, pw // 28), (16, 185, 129) if k % 2 else acc_rgb, fill=True)
    else:
        _rect(int(pw * 0.09), int(ph * 0.27), int(pw * 0.91), int(ph * 0.56), (5, 10, 22), fill=True)
        _rect(int(pw * 0.09), int(ph * 0.27), int(pw * 0.91), int(ph * 0.56), acc_rgb, fill=False)
        for d, dc in enumerate(((239, 68, 68), (245, 158, 11), (34, 197, 94))):
            _circle(int(pw * 0.14 + d * pw * 0.045), int(ph * 0.305), max(3, pw // 75), dc, fill=True)

    # Cosmic stars
    for i in range(18):
        _circle(int((math.sin(i * 2.1 + si) * 0.44 + 0.5) * pw), int(((i * 37 + si * 29) % ph)), 1, (226, 232, 240), fill=True)

    header = f"P6\n{pw} {ph}\n255\n".encode("ascii")
    out_path.write_bytes(header + bytes(buf))


def search_free_documentary_video(query: str) -> str:
    """Zero-key Documentary video search across NASA Video Library and Wikimedia Commons Video."""
    q = urllib.parse.quote(re.sub(r"[#*_`\[\]{}()]+", " ", query or "").strip() or "earth space")
    headers = {"User-Agent": "JarvisOS/8.0 (Documentary Engine)"}
    try:
        u_nasa = f"https://images-api.nasa.gov/search?q={q}&media_type=video&page_size=4"
        with urllib.request.urlopen(urllib.request.Request(u_nasa, headers=headers), timeout=8) as r:
            items = ((json.loads(r.read().decode("utf-8")).get("collection") or {}).get("items") or [])
        for it in items[:2]:
            href = str(it.get("href") or "")
            if not href:
                continue
            with urllib.request.urlopen(urllib.request.Request(href, headers=headers), timeout=6) as mr:
                urls = json.loads(mr.read().decode("utf-8"))
            for s in urls:
                if isinstance(s, str) and (s.endswith("~mobile.mp4") or s.endswith("~small.mp4") or s.endswith(".mp4")):
                    return s.replace("http://", "https://")
    except Exception:
        pass
    try:
        u_wm = f"https://commons.wikimedia.org/w/api.php?action=query&generator=search&gsrsearch={q}%20filetype:video&gsrnamespace=6&gsrlimit=6&prop=imageinfo&iiprop=url|mime|size&format=json"
        with urllib.request.urlopen(urllib.request.Request(u_wm, headers=headers), timeout=8) as r:
            pages = ((json.loads(r.read().decode("utf-8")).get("query") or {}).get("pages") or {})
        for pg in pages.values():
            for ii in pg.get("imageinfo") or []:
                sz = int(ii.get("size") or 0)
                u = str(ii.get("url") or "")
                if u and (str(ii.get("mime") or "").startswith("video/") or u.endswith(".mp4")) and 20_000 < sz < 22_000_000:
                    return u
    except Exception:
        pass
    return ""


def search_gifs(query: str, klipy_key: str = "", giphy_key: str = "", limit: int = 4) -> list[dict[str, str]]:
    """Search GIFs/Stickers across Klipy (free key), Giphy (free key), or zero-key Wikimedia GIF."""
    out: list[dict[str, str]] = []
    q = urllib.parse.quote(re.sub(r"[#*_`\[\]{}()]+", " ", query or "").strip() or "reaction")
    headers = {"User-Agent": "JarvisOS/8.0 (GIF Search)"}
    if klipy_key:
        try:
            u = f"https://api.klipy.com/api/v1/{urllib.parse.quote(klipy_key.strip())}/gifs/search?q={q}&per_page={limit}"
            with urllib.request.urlopen(urllib.request.Request(u, headers=headers), timeout=7) as r:
                raw = json.loads(r.read().decode("utf-8")).get("data") or []
            items = raw.get("data") if isinstance(raw, dict) else raw
            for it in (items or [])[:limit]:
                gif = (((it.get("file") or {}).get("sm") or {}).get("gif") or {}).get("url") or it.get("url") or ""
                if gif:
                    out.append({"title": str(it.get("title") or "Klipy GIF"), "url": str(gif), "source": "klipy"})
        except Exception:
            pass
    if len(out) < limit and giphy_key:
        try:
            u = f"https://api.giphy.com/v1/stickers/search?api_key={urllib.parse.quote(giphy_key.strip())}&q={q}&limit={limit}&rating=g"
            with urllib.request.urlopen(urllib.request.Request(u, headers=headers), timeout=7) as r:
                items = json.loads(r.read().decode("utf-8")).get("data") or []
            for it in items[:limit]:
                gif = (((it.get("images") or {}).get("fixed_width_small") or {}).get("url") or "")
                if gif:
                    out.append({"title": str(it.get("title") or "Giphy Sticker"), "url": str(gif), "source": "giphy"})
        except Exception:
            pass
    if not out:
        try:
            u = f"https://commons.wikimedia.org/w/api.php?action=query&generator=search&gsrsearch={q}%20filemime:image/gif&gsrnamespace=6&gsrlimit={limit*2}&prop=imageinfo&iiprop=url|mime|size&format=json"
            with urllib.request.urlopen(urllib.request.Request(u, headers=headers), timeout=7) as r:
                pages = ((json.loads(r.read().decode("utf-8")).get("query") or {}).get("pages") or {})
            for pg in pages.values():
                for ii in pg.get("imageinfo") or []:
                    if ii.get("mime") == "image/gif" and 2000 < int(ii.get("size") or 0) < 450_000:
                        out.append({"title": str(pg.get("title") or "").replace("File:", ""), "url": str(ii.get("url") or ""), "source": "wikimedia"})
                        if len(out) >= limit:
                            break
        except Exception:
            pass
    return out


def _extract_first_video_url(obj: Any) -> str:
    """Recursively find the first MP4/WebM/MOV/video URI in JSON payloads or text."""
    if isinstance(obj, str):
        s_clean = obj.replace("\\/", "/")
        m = re.search(r"https://[^\s\"'\\]+\.(?:mp4|webm|mov)(?:\?[^\s\"'\\]*)?", s_clean, re.I)
        if m:
            return m.group(0)
        m2 = re.search(r'"(?:uri|url|video_url|download_url)"\s*:\s*"(https://[^"]+)"', s_clean)
        return m2.group(1) if m2 else ""
    if isinstance(obj, dict):
        vid_obj = obj.get("video")
        if isinstance(vid_obj, dict) and isinstance(vid_obj.get("url"), str):
            return vid_obj["url"]
        assets_obj = obj.get("assets")
        if isinstance(assets_obj, dict) and isinstance(assets_obj.get("video"), str):
            return assets_obj["video"]
        for k in ("download_url", "video_url", "url", "uri", "output", "outputs", "resultUrls", "video"):
            v = obj.get(k)
            if isinstance(v, str) and v.startswith("https://"):
                return v
            if isinstance(v, (list, dict)):
                u = _extract_first_video_url(v)
                if u:
                    return u
        for v in obj.values():
            u = _extract_first_video_url(v)
            if u:
                return u
    elif isinstance(obj, list):
        for it in obj:
            u = _extract_first_video_url(it)
            if u:
                return u
    return ""


def _vault_plat_token(vault: Any, pid: str, db: Any = None) -> str:
    tok = ""
    if vault is not None:
        try:
            d = vault.get_platform_secret(pid) or {}
            tok = str(d.get("token") or d.get("api_key") or "").strip()
        except Exception:
            tok = ""
    if not tok and db is not None:
        try:
            clean_pid = pid[4:] if pid.startswith("mcp:") else pid
            tok = str(db.get_setting(f"{clean_pid}_api_key", "") or "").strip()
        except Exception:
            tok = ""
    return re.sub(r"\s+", "", tok) if tok else ""


def _download_verified_video(url: str, headers: dict[str, str] | None, out_file: Path, timeout: int = 35) -> bool:
    if not url:
        return False
    hdrs = dict(headers or {})
    hdrs.setdefault("User-Agent", "JarvisOS/8.2")
    try:
        with urllib.request.urlopen(urllib.request.Request(url, headers=hdrs), timeout=timeout) as vr:
            b = vr.read()
        if len(b) > 16384:
            out_file.write_bytes(b)
            return True
    except Exception:
        pass
    return False


def _try_generate_fal_video(prompt: str, vault: Any, db: Any, out_file: Path, portrait: bool) -> bool:
    key = _vault_plat_token(vault, "fal") or _vault_plat_token(vault, "mcp:fal")
    if not key or key.count(".") >= 2:  # OAuth JWT goes via MCP JSON-RPC, not REST queue Key
        return False
    model = str((db.get_setting("fal_video_model", "fal-ai/wan/v2.2-a14b/text-to-video") if db else "") or "fal-ai/wan/v2.2-a14b/text-to-video").strip()
    headers = {"Authorization": f"Key {key}", "Content-Type": "application/json", "User-Agent": "JarvisOS/8.1"}
    payload = json.dumps({"prompt": prompt[:350], "aspect_ratio": "9:16" if portrait else "16:9"}).encode("utf-8")
    try:
        req = urllib.request.Request(f"https://queue.fal.run/{model.lstrip('/')}", data=payload, headers=headers, method="POST")
        with urllib.request.urlopen(req, timeout=25) as r:
            q = json.loads(r.read().decode("utf-8"))
        status_url = str(q.get("status_url") or "")
        resp_url = str(q.get("response_url") or "")
        if not resp_url:
            vid_u = _extract_first_video_url(q)
            if vid_u:
                with urllib.request.urlopen(urllib.request.Request(vid_u, headers={"User-Agent": "JarvisOS/8.1"}), timeout=30) as vr:
                    b = vr.read()
                if len(b) > 16384:
                    out_file.write_bytes(b)
                    return True
            return False
        for _ in range(28):
            time.sleep(3)
            chk_u = status_url or resp_url
            with urllib.request.urlopen(urllib.request.Request(chk_u, headers=headers), timeout=15) as sr:
                sj = json.loads(sr.read().decode("utf-8"))
            st = str(sj.get("status") or "").upper()
            if st == "COMPLETED" or not status_url:
                with urllib.request.urlopen(urllib.request.Request(resp_url, headers=headers), timeout=20) as rr:
                    rj = json.loads(rr.read().decode("utf-8"))
                vid_u = _extract_first_video_url(rj)
                if vid_u:
                    with urllib.request.urlopen(urllib.request.Request(vid_u, headers={"User-Agent": "JarvisOS/8.1"}), timeout=35) as vr:
                        b = vr.read()
                    if len(b) > 16384:
                        out_file.write_bytes(b)
                        return True
                return False
            if st in ("FAILED", "ERROR", "CANCELLED"):
                return False
    except Exception:
        pass
    return False


def _try_generate_replicate_video(prompt: str, vault: Any, db: Any, out_file: Path, portrait: bool) -> bool:
    key = _vault_plat_token(vault, "replicate")
    if not key or not key.startswith("r8_"):
        return False
    model = str((db.get_setting("replicate_video_model", "wan-video/wan-2.2-t2v-fast") if db else "") or "wan-video/wan-2.2-t2v-fast").strip()
    headers = {
        "Authorization": f"Bearer {key}",
        "Content-Type": "application/json",
        "Prefer": "wait=60",
        "Cancel-After": "4m",
        "User-Agent": "JarvisOS/8.1",
    }
    payload = json.dumps({
        "input": {
            "prompt": prompt[:350],
            "aspect_ratio": "9:16" if portrait else "16:9",
        }
    }).encode("utf-8")
    try:
        req = urllib.request.Request(f"https://api.replicate.com/v1/models/{model.strip('/')}/predictions", data=payload, headers=headers, method="POST")
        with urllib.request.urlopen(req, timeout=68) as r:
            pj = json.loads(r.read().decode("utf-8"))
        get_u = str((pj.get("urls") or {}).get("get") or "")
        for _ in range(20):
            st = str(pj.get("status") or "").lower()
            if st == "succeeded":
                vid_u = _extract_first_video_url(pj.get("output"))
                if vid_u:
                    with urllib.request.urlopen(urllib.request.Request(vid_u, headers={"User-Agent": "JarvisOS/8.1"}), timeout=35) as vr:
                        b = vr.read()
                    if len(b) > 16384:
                        out_file.write_bytes(b)
                        return True
                return False
            if st in ("failed", "canceled", "error") or not get_u:
                return False
            time.sleep(3)
            with urllib.request.urlopen(urllib.request.Request(get_u, headers={"Authorization": f"Bearer {key}"}), timeout=15) as pr:
                pj = json.loads(pr.read().decode("utf-8"))
    except Exception:
        pass
    return False


def _try_generate_pollinations_video(prompt: str, vault: Any, db: Any, out_file: Path, portrait: bool) -> bool:
    key = _vault_plat_token(vault, "pollinations") or (str(db.get_setting("pollinations_api_key", "") if db else "").strip())
    if not key:
        return False
    model = str((db.get_setting("pollinations_video_model", "alibaba/wan-2.2-fast") if db else "") or "alibaba/wan-2.2-fast").strip()
    ar = "9:16" if portrait else "16:9"
    u = f"https://gen.pollinations.ai/video/{urllib.parse.quote(prompt[:260])}?model={urllib.parse.quote(model)}&aspectRatio={urllib.parse.quote(ar)}&duration=5"
    try:
        req = urllib.request.Request(u, headers={"Authorization": f"Bearer {key}", "User-Agent": "JarvisOS/8.1"})
        with urllib.request.urlopen(req, timeout=75) as r:
            b = r.read()
        if len(b) > 16384:
            out_file.write_bytes(b)
            return True
    except Exception:
        pass
    return False


def _try_generate_hf_video(prompt: str, vault: Any, db: Any, out_file: Path) -> bool:
    tok = _vault_plat_token(vault, "huggingface") or _vault_plat_token(vault, "mcp:huggingface")
    if not tok and vault is not None:
        try:
            ks = vault.get_provider_keys("huggingface") or []
            if ks:
                tok = str(ks[0]).strip()
        except Exception:
            pass
    if not tok:
        return False
    model = str((db.get_setting("hf_video_model", "Wan-AI/Wan2.1-T2V-1.3B") if db else "") or "Wan-AI/Wan2.1-T2V-1.3B").strip()
    try:
        req = urllib.request.Request(
            f"https://router.huggingface.co/hf-inference/models/{model}",
            data=json.dumps({"inputs": f"{prompt[:260]}, cinematic 4k smooth motion"}).encode("utf-8"),
            headers={"Authorization": f"Bearer {tok}", "Content-Type": "application/json", "User-Agent": "JarvisOS/8.1"},
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=65) as r:
            raw = r.read()
        if raw[:1] == b"{":
            vid_u = _extract_first_video_url(json.loads(raw.decode("utf-8", errors="replace")))
            if vid_u:
                with urllib.request.urlopen(urllib.request.Request(vid_u, headers={"User-Agent": "JarvisOS/8.1"}), timeout=30) as vr:
                    raw = vr.read()
        if len(raw) > 16384 and raw[:1] != b"{":
            out_file.write_bytes(raw)
            return True
    except Exception:
        pass
    return False


def _try_generate_hf_zerogpu_video(prompt: str, vault: Any, db: Any, out_file: Path, portrait: bool) -> bool:
    """Call public HuggingFace ZeroGPU Gradio video Spaces (LTX-Video & CogVideoX) with optional HF token."""
    tok = _vault_plat_token(vault, "huggingface", db) or _vault_plat_token(vault, "mcp:huggingface", db)
    if not tok and vault is not None:
        try:
            ks = vault.get_provider_keys("huggingface") or []
            if ks:
                tok = str(ks[0]).strip()
        except Exception:
            pass
    hdrs: dict[str, str] = {"Content-Type": "application/json", "Accept": "application/json, text/event-stream", "User-Agent": "JarvisOS/8.4.4"}
    if tok:
        hdrs["Authorization"] = f"Bearer {tok}"
    clean_p = f"{str(prompt or '').strip()[:260]}, dynamic fluid motion, high quality animation"
    w_ui, h_ui = (512, 704) if portrait else (704, 512)
    spaces = [
        (
            "https://lightricks-ltx-video-distilled.hf.space",
            "/text_to_video",
            [clean_p, "worst quality, inconsistent motion, blurry, jittery, distorted", None, None, h_ui, w_ui, "text-to-video", 3.0, 25, 42, True, 3.0, True],
        ),
        (
            "https://zai-org-cogvideox-2b-space.hf.space",
            "/generate",
            [clean_p, 30, 6.0],
        ),
    ]
    for base, ep_name, data_arr in spaces:
        try:
            req = urllib.request.Request(
                f"{base}/gradio_api/call{ep_name}",
                data=json.dumps({"data": data_arr}).encode("utf-8"),
                headers=hdrs,
                method="POST",
            )
            with urllib.request.urlopen(req, timeout=18) as r:
                ev_id = str(json.loads(r.read().decode("utf-8")).get("event_id") or "").strip()
            if not ev_id:
                continue
            sse_req = urllib.request.Request(
                f"{base}/gradio_api/call{ep_name}/{urllib.parse.quote(ev_id)}",
                headers={"Accept": "text/event-stream", **({k: v for k, v in hdrs.items() if k == "Authorization"}), "User-Agent": "JarvisOS/8.4.4"},
            )
            with urllib.request.urlopen(sse_req, timeout=120) as sr:
                raw_sse = sr.read().decode("utf-8", errors="replace")
            if "event: error" in raw_sse and "event: complete" not in raw_sse:
                continue
            vid_u = _extract_first_video_url(raw_sse)
            if not vid_u and ("/file=" in raw_sse or '"path"' in raw_sse):
                m_p = re.search(r'"path"\s*:\s*"([^"]+\.mp4[^"]*)"', raw_sse)
                if m_p:
                    vid_u = f"{base}/gradio_api/file={urllib.parse.quote(m_p.group(1), safe='/')}"
            if vid_u and vid_u.startswith("/"):
                vid_u = f"{base}{vid_u}"
            if _download_verified_video(vid_u, tok and {"Authorization": f"Bearer {tok}"} or None, out_file, 45):
                return True
        except Exception:
            continue
    return False


def _try_generate_veo_video(prompt: str, vault: Any, db: Any, out_file: Path, portrait: bool) -> bool:
    if vault is None:
        return False
    ai_key = next((k for k in (vault.get_provider_keys("gemini") or []) if k and not k.startswith("AQ.")), "")
    if not ai_key:
        return False
    model = str((db.get_setting("veo_model", "veo-2.0-generate-001") if db else "") or "veo-2.0-generate-001").strip()
    body = json.dumps({
        "instances": [{"prompt": prompt[:350]}],
        "parameters": {"aspectRatio": "9:16" if portrait else "16:9", "durationSeconds": 5},
    }).encode("utf-8")
    try:
        req = urllib.request.Request(
            f"https://generativelanguage.googleapis.com/v1beta/models/{model}:predictLongRunning?key={urllib.parse.quote(ai_key)}",
            data=body,
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=25) as r:
            op = json.loads(r.read().decode("utf-8")).get("name") or ""
        if not op:
            return False
        for _ in range(18):
            time.sleep(3)
            with urllib.request.urlopen(f"https://generativelanguage.googleapis.com/v1beta/{op}?key={urllib.parse.quote(ai_key)}", timeout=15) as pr:
                pj = json.loads(pr.read().decode("utf-8"))
            if not pj.get("done"):
                continue
            vid_u = _extract_first_video_url(pj.get("response") or {})
            if vid_u:
                with urllib.request.urlopen(urllib.request.Request(vid_u, headers={"x-goog-api-key": ai_key}), timeout=35) as vr:
                    b = vr.read()
                if len(b) > 16384:
                    out_file.write_bytes(b)
                    return True
            return False
    except Exception:
        pass
    return False


def _try_generate_mcp_video(prompt: str, vault: Any, db: Any, out_file: Path) -> bool:
    """Call connected Video MCP servers (fal, heygen v1, invideo, varg, ghostviral, pictory, replicate, runway, higgsfield, apipod)."""
    if vault is None or db is None:
        return False
    ep_map = {
        "fal": "https://mcp.fal.ai/mcp-relay",
        "heygen": "https://mcp.heygen.com/mcp/v1",
        "invideo": "https://mcp.invideo.io/mcp",
        "varg": "https://mcp.varg.ai/mcp",
        "ghostviral": "https://ghostviralai.com/mcp",
        "pictory": "https://mcp.pictory.ai/mcp",
        "replicate": "https://mcp.replicate.com/mcp",
        "runway": "https://mcp.runwayml.com/mcp",
        "higgsfield": "https://mcp.higgsfield.ai/mcp",
        "apipod": "https://api.apipod.ai/mcp",
    }
    for sid, ep in ep_map.items():
        tok = _vault_plat_token(vault, f"mcp:{sid}") or _vault_plat_token(vault, sid)
        if not tok:
            continue
        is_strict = sid in ("heygen", "invideo", "varg", "ghostviral", "pictory")
        hdrs = {
            "Authorization": f"Bearer {tok}",
            "Content-Type": "application/json",
            "Accept": "application/json, text/event-stream",
            "User-Agent": "GeminiCLI/1.0" if is_strict else "JarvisOS/8.3.8",
        }
        try:
            def _mcp_rpc(m: str, p: dict[str, Any], tout: int = 15) -> dict[str, Any]:
                r_req = urllib.request.Request(ep, data=json.dumps({"jsonrpc": "2.0", "id": 1, "method": m, "params": p}).encode("utf-8"), headers=hdrs, method="POST")
                with urllib.request.urlopen(r_req, timeout=tout) as resp:
                    hdr_obj = getattr(resp, "headers", None)
                    s_id = (hdr_obj.get("Mcp-Session-Id") or hdr_obj.get("mcp-session-id") or "") if hdr_obj else ""
                    if s_id:
                        hdrs["Mcp-Session-Id"] = s_id
                    body_s = resp.read().decode("utf-8", errors="replace")
                if "data:" in body_s:
                    for ln in body_s.splitlines():
                        if ln.startswith("data:") and "{" in ln:
                            body_s = ln[5:].strip()
                            break
                return json.loads(body_s) if body_s.strip().startswith("{") else {}

            if is_strict:
                try:
                    _mcp_rpc("initialize", {"protocolVersion": "2024-11-05", "capabilities": {}, "clientInfo": {"name": "gemini-cli", "version": "1.0.0"}}, 10)
                    urllib.request.urlopen(urllib.request.Request(ep, data=json.dumps({"jsonrpc": "2.0", "method": "notifications/initialized"}).encode("utf-8"), headers=hdrs, method="POST"), timeout=6).read()
                except Exception:
                    pass
            try:
                tools_resp = _mcp_rpc("tools/list", {}, 12)
            except urllib.error.HTTPError:
                _mcp_rpc("initialize", {"protocolVersion": "2024-11-05", "capabilities": {}, "clientInfo": {"name": "gemini-cli" if is_strict else "jarvis-os", "version": "1.0.0"}}, 10)
                tools_resp = _mcp_rpc("tools/list", {}, 12)
            tools = ((tools_resp.get("result") or {}).get("tools") or [])
            pick = next((t for t in tools if any(k in str(t.get("name") or "").lower() for k in ("generate_video", "text_to_video", "avatar_video", "video", "create_prediction", "submit"))), None)
            if not pick:
                continue
            props = ((pick.get("inputSchema") or {}).get("properties") or {})
            call_args: dict[str, Any] = {}
            if "script" in props:
                call_args["script"] = prompt[:300]
            elif "input_text" in props:
                call_args["input_text"] = prompt[:300]
            else:
                call_args["prompt"] = prompt[:300]
            if "model" in props and sid == "fal":
                call_args["model"] = "fal-ai/wan/v2.2-a14b/text-to-video"
            call_req = urllib.request.Request(
                ep,
                data=json.dumps({"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {"name": pick["name"], "arguments": call_args}}).encode("utf-8"),
                headers=hdrs,
                method="POST",
            )
            with urllib.request.urlopen(call_req, timeout=75) as cr:
                raw_c = cr.read().decode("utf-8", errors="replace")
            vid_u = _extract_first_video_url(raw_c)
            if _download_verified_video(vid_u, None, out_file, 35):
                if db is not None and str(db.get_setting("auto_remove_watermark", "1")) != "0":
                    try:
                        from .watermark import remove_video_watermark
                        wm = remove_video_watermark(str(out_file), out_dir=out_file.parent, company=sid)
                        if wm.get("ok") and wm.get("video_path") and Path(wm["video_path"]).is_file():
                            if Path(wm["video_path"]).resolve() != out_file.resolve():
                                shutil.move(str(wm["video_path"]), str(out_file))
                    except Exception:
                        pass
                return True
        except Exception:
            continue
    return False


def _try_generate_wireflow_video(prompt: str, vault: Any, db: Any, out_file: Path) -> bool:
    """Run Wireflow.ai workflow (auto-picking active Motion Graphic / video workflow) and download rendered MP4."""
    key = _vault_plat_token(vault, "wireflow", db)
    if not key:
        return False
    hdrs = {"Authorization": f"Bearer {key}", "Content-Type": "application/json", "User-Agent": "JarvisOS/8.2"}
    base = "https://www.wireflow.ai/api/v1"
    try:
        wid = str((db.get_setting("wireflow_workflow_id", "") if db else "") or "").strip()
        if not wid:
            with urllib.request.urlopen(urllib.request.Request(f"{base}/workflows", headers=hdrs), timeout=10) as lr:
                wfs = (json.loads(lr.read().decode("utf-8")).get("data") or [])
            pick = next(
                (w for w in wfs if w.get("isActive") and any(k in str(w.get("name") or "").lower() for k in ("motion", "video", "reel"))),
                next((w for w in wfs if w.get("isActive")), None),
            )
            wid = str((pick or {}).get("id") or "").strip()
        if not wid:
            return False

        inputs: dict[str, Any] = {}
        try:
            with urllib.request.urlopen(urllib.request.Request(f"{base}/workflows/{wid}", headers=hdrs), timeout=10) as wr:
                nodes = json.loads(wr.read().decode("utf-8")).get("nodes") or []
            txt_nodes = [n for n in nodes if "input" in str((n.get("data") or {}).get("nodeType") or "")]
            clean_p = re.sub(r"\s+", " ", prompt).strip()
            parts = [s.strip() for s in re.split(r"[.!?\n—-]+", clean_p) if s.strip()]
            head_txt = (parts[0] if parts else clean_p)[:60]
            sub_txt = (parts[1] if len(parts) > 1 else clean_p)[:140]
            for idx, node in enumerate(txt_nodes):
                nid = str(node.get("id") or "").strip()
                if nid:
                    inputs[nid] = head_txt if idx == 0 else sub_txt
        except Exception:
            pass
        if not inputs:
            inputs = {"headline": prompt[:60], "tagline": prompt[:140], "prompt": prompt[:240], "topic": prompt[:140]}

        req = urllib.request.Request(f"{base}/workflows/{wid}/run", data=json.dumps({"inputs": inputs}).encode("utf-8"), headers=hdrs, method="POST")
        with urllib.request.urlopen(req, timeout=25) as r:
            res_j = json.loads(r.read().decode("utf-8"))
        exec_id = str(res_j.get("executionId") or res_j.get("id") or (res_j.get("data") or {}).get("executionId") or "").strip()
        if not exec_id:
            return _download_verified_video(_extract_first_video_url(res_j), None, out_file, 35)
        for _ in range(30):
            time.sleep(3)
            with urllib.request.urlopen(urllib.request.Request(f"{base}/workflows/executions/{exec_id}/poll", headers=hdrs), timeout=12) as pr:
                pj = json.loads(pr.read().decode("utf-8"))
            st = str(pj.get("status") or (pj.get("data") or {}).get("status") or "").upper()
            vid_u = _extract_first_video_url(pj)
            if vid_u and _download_verified_video(vid_u, None, out_file, 35):
                return True
            if st in ("FAILED", "ERROR", "CANCELLED", "COMPLETED"):
                return False
    except Exception:
        pass
    return False


def _try_generate_async_rest_video(pid: str, prompt: str, vault: Any, db: Any, out_file: Path, portrait: bool) -> bool:
    """Unified async submit + poll runner for Kie.ai, WaveSpeed, PiAPI, EachLabs, MiniMax, 302.AI, and Luma."""
    plat_id = "302ai" if pid == "302ai_video" else pid.replace("_video", "")
    key = _vault_plat_token(vault, plat_id, db)
    if not key:
        return False
    ar = "9:16" if portrait else "16:9"
    clean_p = prompt[:350]
    hdrs: dict[str, str] = {"Content-Type": "application/json", "User-Agent": "JarvisOS/8.2"}
    submit_url = ""
    poll_tpl = ""
    payload: dict[str, Any] = {}

    if pid == "kie_video":
        hdrs["Authorization"] = f"Bearer {key}"
        model = str((db.get_setting("kie_video_model", "veo-3-1") if db else "") or "veo-3-1").strip()
        submit_url = "https://api.kie.ai/api/v1/jobs/createTask"
        poll_tpl = "https://api.kie.ai/api/v1/jobs/recordInfo?taskId={tid}"
        payload = {"model": model, "taskType": "TEXT_2_VIDEO", "input": {"prompt": clean_p, "aspectRatio": ar, "aspect_ratio": ar}}
    elif pid == "wavespeed_video":
        hdrs["Authorization"] = f"Bearer {key}"
        model = str((db.get_setting("wavespeed_video_model", "wavespeed-ai/wan-2.1/t2v-480p") if db else "") or "wavespeed-ai/wan-2.1/t2v-480p").strip().lstrip("/")
        submit_url = f"https://api.wavespeed.ai/api/v3/{model}"
        poll_tpl = "https://api.wavespeed.ai/api/v3/predictions/{tid}/result"
        payload = {"prompt": clean_p, "duration": 5}
    elif pid == "piapi_video":
        hdrs["X-API-Key"] = key
        model = str((db.get_setting("piapi_video_model", "kling") if db else "") or "kling").strip()
        submit_url = "https://api.piapi.ai/api/v1/task"
        poll_tpl = "https://api.piapi.ai/api/v1/task/{tid}"
        payload = {"model": model, "task_type": "video_generation", "input": {"version": "2.6", "mode": "std", "duration": 5, "aspect_ratio": ar, "prompt": clean_p}}
    elif pid == "eachlabs_video":
        hdrs["X-API-Key"] = key
        model = str((db.get_setting("eachlabs_video_model", "bytedance-seedance-2-6-flash-text-to-video") if db else "") or "bytedance-seedance-2-6-flash-text-to-video").strip()
        submit_url = "https://api.eachlabs.ai/v1/prediction"
        poll_tpl = "https://api.eachlabs.ai/v1/prediction/{tid}"
        payload = {"model": model, "safety_identifier": "jarvis-studio-user", "input": {"prompt": clean_p, "aspect_ratio": ar}}
    elif pid == "minimax_video":
        hdrs["Authorization"] = f"Bearer {key}"
        model = str((db.get_setting("minimax_video_model", "MiniMax-Hailuo-2.3") if db else "") or "MiniMax-Hailuo-2.3").strip()
        submit_url = "https://api.minimax.io/v1/video_generation"
        poll_tpl = "https://api.minimax.io/v1/query/video_generation?task_id={tid}"
        payload = {"model": model, "prompt": clean_p, "duration": 6, "resolution": "768P"}
    elif pid == "302ai_video":
        hdrs["Authorization"] = f"Bearer {key}"
        submit_url = "https://api.302.ai/302/submit/wan-t2v"
        poll_tpl = "https://api.302.ai/302/submit/wan-t2v/status?request_id={tid}"
        payload = {"prompt": clean_p}
    elif pid == "luma_video":
        hdrs["Authorization"] = f"Bearer {key}"
        hdrs["Accept"] = "application/json"
        model = str((db.get_setting("luma_video_model", "ray-2") if db else "") or "ray-2").strip()
        submit_url = "https://api.lumalabs.ai/dream-machine/v1/generations"
        poll_tpl = "https://api.lumalabs.ai/dream-machine/v1/generations/{tid}"
        payload = {"prompt": clean_p, "model": model, "resolution": "720p", "duration": "5s", "aspect_ratio": ar}
    else:
        return False

    try:
        req = urllib.request.Request(submit_url, data=json.dumps(payload).encode("utf-8"), headers=hdrs, method="POST")
        with urllib.request.urlopen(req, timeout=25) as r:
            rj = json.loads(r.read().decode("utf-8"))
        direct_u = _extract_first_video_url(rj)
        if _download_verified_video(direct_u, None, out_file, 35):
            return True
        d_obj = rj.get("data") if isinstance(rj.get("data"), dict) else {}
        tid = str(rj.get("task_id") or rj.get("taskId") or rj.get("predictionID") or rj.get("request_id") or rj.get("id") or d_obj.get("task_id") or d_obj.get("taskId") or d_obj.get("id") or "").strip()
        if not tid:
            return False
        poll_u = poll_tpl.format(tid=urllib.parse.quote(tid))
        for _ in range(28):
            time.sleep(3)
            with urllib.request.urlopen(urllib.request.Request(poll_u, headers=hdrs), timeout=15) as pr:
                pj = json.loads(pr.read().decode("utf-8"))
            pd = pj.get("data") if isinstance(pj.get("data"), dict) else {}
            st = str(pj.get("status") or pj.get("state") or pd.get("status") or pd.get("state") or "").lower()
            vid_u = _extract_first_video_url(pj)
            if not vid_u and pid == "minimax_video":
                fid = str(pj.get("file_id") or pd.get("file_id") or "").strip()
                if fid:
                    with urllib.request.urlopen(urllib.request.Request(f"https://api.minimax.io/v1/files/retrieve?file_id={urllib.parse.quote(fid)}", headers=hdrs), timeout=15) as fr:
                        vid_u = _extract_first_video_url(json.loads(fr.read().decode("utf-8")))
            if vid_u and _download_verified_video(vid_u, None, out_file, 35):
                return True
            if st in ("failed", "error", "canceled", "cancelled", "fail", "completed", "succeeded", "success"):
                return False
    except Exception:
        pass
    return False


def _try_download_broll_clip(
    kw: str,
    vault: Any,
    out_file: Path,
    portrait: bool,
    allow_docu_free: bool = False,
    v_mode: str = "html_motion",
    db: Any = None,
    full_prompt: str = "",
) -> bool:
    if vault is None and db is None:
        return False
    mode = str(v_mode or "html_motion").strip().lower()
    ai_prompt = full_prompt.strip() or kw
    async_rest_modes = {"kie_video", "wavespeed_video", "piapi_video", "eachlabs_video", "minimax_video", "302ai_video", "luma_video"}
    if mode == "wireflow_video" and _try_generate_wireflow_video(ai_prompt, vault, db, out_file):
        return True
    if mode in async_rest_modes and _try_generate_async_rest_video(mode, ai_prompt, vault, db, out_file, portrait):
        return True
    if mode == "fal_video" and _try_generate_fal_video(ai_prompt, vault, db, out_file, portrait):
        return True
    if mode == "replicate_video" and _try_generate_replicate_video(ai_prompt, vault, db, out_file, portrait):
        return True
    if mode == "pollinations_video" and _try_generate_pollinations_video(ai_prompt, vault, db, out_file, portrait):
        return True
    if mode == "hf_video" and _try_generate_hf_video(ai_prompt, vault, db, out_file):
        return True
    if mode in ("hf_zerogpu", "hf_zerogpu_video", "hfspace_video") and _try_generate_hf_zerogpu_video(ai_prompt, vault, db, out_file, portrait):
        return True
    if mode == "gemini_veo" and _try_generate_veo_video(ai_prompt, vault, db, out_file, portrait):
        return True
    if mode == "mcp_video" and _try_generate_mcp_video(ai_prompt, vault, db, out_file):
        return True
    if mode == "auto_cascade":
        low_ai_p = ai_prompt.lower()
        wants_free_zerogpu = any(w in low_ai_p for w in ("zerogpu", "hfspace", "anime", "real video", "ai video", "cinematic", "fight", "ltx", "cogvideo", "wan2"))
        cascade_fns = [
            lambda: _try_generate_wireflow_video(ai_prompt, vault, db, out_file),
            lambda: _try_generate_async_rest_video("kie_video", ai_prompt, vault, db, out_file, portrait),
            lambda: _try_generate_async_rest_video("wavespeed_video", ai_prompt, vault, db, out_file, portrait),
            lambda: _try_generate_async_rest_video("piapi_video", ai_prompt, vault, db, out_file, portrait),
            lambda: _try_generate_async_rest_video("eachlabs_video", ai_prompt, vault, db, out_file, portrait),
            lambda: _try_generate_fal_video(ai_prompt, vault, db, out_file, portrait),
            lambda: _try_generate_mcp_video(ai_prompt, vault, db, out_file),
            lambda: _try_generate_hf_video(ai_prompt, vault, db, out_file),
            lambda: _try_generate_pollinations_video(ai_prompt, vault, db, out_file, portrait),
            lambda: _try_generate_async_rest_video("minimax_video", ai_prompt, vault, db, out_file, portrait),
            lambda: _try_generate_async_rest_video("luma_video", ai_prompt, vault, db, out_file, portrait),
            lambda: _try_generate_replicate_video(ai_prompt, vault, db, out_file, portrait),
            lambda: _try_generate_async_rest_video("302ai_video", ai_prompt, vault, db, out_file, portrait),
        ]
        if wants_free_zerogpu or bool(_vault_plat_token(vault, "huggingface", db) or _vault_plat_token(vault, "mcp:huggingface", db)):
            cascade_fns.append(lambda: _try_generate_hf_zerogpu_video(ai_prompt, vault, db, out_file, portrait))
        for fn in cascade_fns:
            if fn():
                return True

    px_key = _vault_plat_token(vault, "pexels", db)
    pb_key = _vault_plat_token(vault, "pixabay", db)
    orient = "portrait" if portrait else "landscape"
    vid_url = ""
    headers = {"User-Agent": "JarvisOS/8.1"}
    if px_key:
        try:
            u = f"https://api.pexels.com/videos/search?query={urllib.parse.quote(kw)}&orientation={orient}&per_page=2"
            req = urllib.request.Request(u, headers={**headers, "Authorization": px_key})
            with urllib.request.urlopen(req, timeout=8) as r:
                vids = (json.loads(r.read().decode("utf-8")).get("videos") or [])
                if vids:
                    for vf in vids[0].get("video_files") or []:
                        if vf.get("file_type") == "video/mp4" and int(vf.get("height") or 0) <= 1280:
                            vid_url = str(vf.get("link") or "")
                            break
        except Exception:
            pass
    if not vid_url and pb_key:
        try:
            u = f"https://pixabay.com/api/videos/?key={urllib.parse.quote(pb_key)}&q={urllib.parse.quote(kw)}&per_page=2"
            with urllib.request.urlopen(urllib.request.Request(u, headers=headers), timeout=8) as r:
                hits = (json.loads(r.read().decode("utf-8")).get("hits") or [])
                if hits:
                    vids = hits[0].get("videos") or {}
                    vid_url = str((vids.get("medium") or vids.get("small") or {}).get("url") or "")
        except Exception:
            pass
    if not vid_url and allow_docu_free:
        vid_url = search_free_documentary_video(kw)
    if not vid_url:
        return False
    try:
        with urllib.request.urlopen(urllib.request.Request(vid_url, headers=headers), timeout=20) as r:
            data = r.read()
        if len(data) > 16384:
            out_file.write_bytes(data)
            return True
    except Exception:
        pass
    return False


def apply_voice_and_video_overrides(db: Any, voice_persona: str = "", video_engine: str = "", prompt: str = "") -> None:
    """Apply requested voice persona (Viraj/Bunty/Laksh/Piper/Kokoro) & video engine before synthesis."""
    if db is None:
        return
    vp = str(voice_persona or "").strip().lower()
    ve = str(video_engine or "").strip().lower()
    combined = f"{vp} {prompt}".lower()
    if "bunty" in vp or vp == "7b9myhmnp0y2qsh1fnbl" or "bunty" in combined:
        db.set_setting("elevenlabs_voice_id", "7b9mYhmnp0y2qSH1FnBL")
        db.set_setting("jarvis_voice_name", "hi-IN-MadhurNeural")
        db.set_setting("tts_provider", "auto_neural")
    elif "viraj" in vp or vp == "k24ec7jpugk8zmtqyrpv" or "viraj" in combined:
        db.set_setting("elevenlabs_voice_id", "K24eC7JpUgk8zMtQYrpV")
        db.set_setting("jarvis_voice_name", "hi-IN-MadhurNeural")
        db.set_setting("tts_provider", "auto_neural")
    elif "laksh" in vp or vp == "nwuvedgfwpyogo4zlbhp" or "laksh" in combined:
        db.set_setting("elevenlabs_voice_id", "nwuvEDGFwpyogO4zlBHp")
        db.set_setting("jarvis_voice_name", "hi-IN-MadhurNeural")
        db.set_setting("tts_provider", "auto_neural")
    elif "kokoro_alpha" in vp or "kokoro female" in combined:
        db.set_setting("tts_provider", "sherpa_kokoro_alpha")
    elif "kokoro" in vp or "kokoro" in combined:
        db.set_setting("tts_provider", "sherpa_kokoro_omega")
    elif "priyamvada" in combined:
        db.set_setting("tts_provider", "sherpa_piper_priyamvada")
    elif "pratham" in combined:
        db.set_setting("tts_provider", "sherpa_piper_pratham")
    elif "rohan" in combined or "piper" in vp or "sherpa" in vp:
        db.set_setting("tts_provider", "sherpa_piper_rohan")
    elif "swara" in vp or "female voice" in combined:
        db.set_setting("jarvis_voice_name", "hi-IN-SwaraNeural")
        db.set_setting("tts_provider", "auto_neural")

    if "remotion_three" in ve or "remotion-three" in ve or "@remotion/three" in ve:
        db.set_setting("video_provider", "remotion_three")
    elif "three" in ve or "zach" in ve or "low-poly" in ve:
        db.set_setting("video_provider", "threejs_3d")
    elif "html" in ve:
        db.set_setting("video_provider", "html_motion")
    elif any(k in ve for k in ("shotcraft", "auto2d", "auto3d")):
        db.set_setting("video_provider", "auto2d_pro")
    elif ve:
        db.set_setting("video_provider", ve)
    else:
        db.set_setting("video_provider", "html_motion")


def render_studio_video(
    prompt: str,
    out_dir: Path,
    vault: Any = None,
    db: Any = None,
    aspect: int = 0,
    dur: int = 16,
    scenes_override: list[dict[str, Any]] | None = None,
    custom_html: str = "",
) -> dict[str, Any]:
    """Render MoneyPrinterTurbo B-roll + 12-Template Motion HTML + ASS subtitles + low-RAM FFmpeg MP4."""
    out_dir.mkdir(parents=True, exist_ok=True)
    stamp = int(time.time())
    mp4_file = out_dir / f"jarvis_vid_{stamp}.mp4"
    html_file = out_dir / f"jarvis_vid_{stamp}.motion.html"
    w, h = (720, 1280) if aspect == 0 else (1280, 720)
    seed = abs(sum(ord(c) for c in str(prompt or "jarvis")) + int(time.time() // 3))

    spoken_text = prompt
    if scenes_override:
        narrs = [str(s.get("narration") or s.get("subtitle") or "").strip() for s in scenes_override if isinstance(s, dict)]
        joined = " ".join([n for n in narrs if n])
        if joined:
            spoken_text = joined

    voice_bytes, words, v_prov = synthesize_best_voice(spoken_text, vault=vault, db=db)
    if not words:
        words = estimate_word_timings(spoken_text, float(dur))

    scenes_meta: list[dict[str, Any]] = []
    used_r: set[str] = set()
    prev_r = ""
    if scenes_override:
        sc_n = min(10, len(scenes_override))
        seg_dur = max(1.0, dur / float(max(1, sc_n)))
        for si in range(sc_n):
            so = scenes_override[si] if isinstance(scenes_override[si], dict) else {}
            txt = str(so.get("narration") or so.get("subtitle") or prompt)[:120]
            sub = str(so.get("subtitle") or txt)[:54]
            rec = _resolve_shot_recipe(f"{sub} {txt}", si, sc_n, seed, prev_r, used_r, str(so.get("recipe") or ""))
            prev_r = rec
            used_r.add(rec)
            scenes_meta.append({
                "badge": str(so.get("badge") or f"STEP {si + 1}")[:24],
                "title": sub,
                "text": txt,
                "recipe": rec,
                "stat": _extract_stat(f"{sub} {txt}"),
                "start": round(si * seg_dur, 2),
                "dur": round(seg_dur, 2),
            })
        scene_count = sc_n
    else:
        scene_count = 6
        seg_dur = max(1.0, dur / float(scene_count))
        sentences = [s.strip() for s in re.split(r"[.!?\n।]+", str(prompt or "")) if s.strip()]
        for si in range(scene_count):
            txt = sentences[si % len(sentences)] if sentences else prompt
            rec = _resolve_shot_recipe(txt, si, scene_count, seed, prev_r, used_r)
            prev_r = rec
            used_r.add(rec)
            scenes_meta.append({
                "badge": f"BEAT {si + 1}",
                "title": str(txt if len(sentences) > 1 else prompt)[:48],
                "text": txt[:120],
                "recipe": rec,
                "stat": _extract_stat(txt),
                "start": round(si * seg_dur, 2),
                "dur": round(seg_dur, 2),
            })

    html_file.write_text(
        build_motion_html(prompt, scenes_meta, words, w=w, h=h, total_dur=float(dur), custom_html=custom_html),
        encoding="utf-8",
    )

    v_mode_pre = str(db.get_setting("video_provider", "html_motion") if db else "html_motion").strip().lower()
    is_remotion_three = v_mode_pre in ("remotion_three", "remotion-three", "@remotion/three")
    is_three_3d = is_remotion_three or v_mode_pre in ("threejs_3d", "threejs", "threejs_hybrid", "3d_hybrid", "three", "zach_3d")
    three_html_file = out_dir / f"jarvis_vid_{stamp}.3d.html"
    remotion_proj_dir = ""
    if is_three_3d:
        prev_3r = ""
        for si_3, sm_3 in enumerate(scenes_meta):
            tr3 = _resolve_three_recipe(f"{sm_3.get('title', '')} {sm_3.get('text', '')}", si_3, len(scenes_meta), seed, prev_3r)
            prev_3r = tr3
            sm_3["three_recipe"] = tr3
        three_html_file.write_text(
            build_threejs_hybrid_html(prompt, scenes_meta, words, w=w, h=h, total_dur=float(dur), custom_html=custom_html),
            encoding="utf-8",
        )
        if is_remotion_three:
            rp = scaffold_remotion_three_project(prompt, out_dir, scenes=scenes_meta, aspect=aspect, dur=dur, words=words)
            remotion_proj_dir = str(rp.get("project_dir") or "")

    if not shutil.which("ffmpeg"):
        res_no_ff = {
            "ok": False,
            "video_path": "",
            "motion_html_path": str(html_file),
            "voice_provider": v_prov,
        }
        if three_html_file.is_file():
            res_no_ff["three_html_path"] = str(three_html_file)
        if remotion_proj_dir:
            res_no_ff["remotion_project_dir"] = remotion_proj_dir
        return res_no_ff

    with tempfile.TemporaryDirectory() as td:
        tdp = Path(td)
        has_voice = len(voice_bytes) > 512
        voice_ext = ".wav" if voice_bytes[:4] == b"RIFF" else ".mp3"
        voice_path = tdp / f"voice{voice_ext}"
        if has_voice:
            voice_path.write_bytes(voice_bytes)

        ass_path = tdp / "captions.ass"
        use_ass = _ffmpeg_has_ass() and (bool(words) or bool(scenes_meta))
        if use_ass:
            _write_ass_karaoke(ass_path, words, w, h, scenes_meta=scenes_meta, title=prompt[:42])

        v_mode = v_mode_pre
        is_docu_mode = v_mode == "documentary_free"
        is_motion_default = (v_mode in ("html_motion", "html5_motion", "auto2d_pro", "auto3d_pro", "")) and not is_docu_mode

        # Normalize every scene to a uniform seg_dur YUV420p segment clip
        norm_clips: list[Path] = []
        pw, ph = max(240, w // 2), max(240, h // 2)  # Crisp yet fast low-RAM HUD canvas
        palettes = [
            ((11, 16, 32), (30, 27, 75), (34, 211, 238)),
            ((16, 20, 44), (49, 46, 129), (99, 102, 241)),
            ((8, 28, 44), (15, 52, 96), (56, 189, 248)),
            ((24, 14, 38), (88, 28, 135), (244, 114, 182)),
            ((12, 28, 36), (17, 68, 72), (52, 211, 153)),
            ((15, 23, 42), (30, 41, 59), (251, 146, 60)),
        ]
        for si in range(scene_count):
            sc_meta = scenes_meta[si % len(scenes_meta)]
            kw = extract_scene_keywords(sc_meta.get("text") or prompt, si)
            norm_mp4 = tdp / f"seg_{si}.mp4"
            raw_vid = tdp / f"broll_{si}.mp4"
            got_seg = False
            sc_prompt = f"{prompt[:120]}. {sc_meta.get('title') or ''} {sc_meta.get('text') or ''}".strip()
            allow_scene_gen = si < 4 or v_mode in ("pexels_stock", "pixabay_stock", "documentary_free")
            if is_three_3d:
                _, c_bot, c_acc = palettes[(si + seed) % len(palettes)]
                c_sec = (168, 85, 247) if si % 2 == 0 else (56, 189, 248)
                got_seg = _render_threejs_3d_segment(
                    norm_mp4, w, h, seg_dur, si, str(sc_meta.get("three_recipe") or "three_orb_reactor"), c_acc, c_sec, fps=24
                )
            if not got_seg and not is_motion_default and not is_three_3d and allow_scene_gen and _try_download_broll_clip(
                kw, vault, raw_vid, portrait=(aspect == 0), allow_docu_free=is_docu_mode,
                v_mode=v_mode, db=db, full_prompt=sc_prompt,
            ):
                r_clip = subprocess.run(
                    [
                        "ffmpeg", "-y", "-threads", "2", "-t", f"{seg_dur:.2f}", "-i", str(raw_vid),
                        "-vf", f"scale={w}:{h}:force_original_aspect_ratio=increase,crop={w}:{h},fps=24,format=yuv420p",
                        "-an", "-c:v", "libx264", "-preset", "ultrafast", str(norm_mp4),
                    ],
                    capture_output=True, timeout=25,
                )
                got_seg = r_clip.returncode == 0 and norm_mp4.is_file()

            if not got_seg:
                raw_img = tdp / f"ai_{si}.jpg"
                src_still: Path | None = None
                if not is_motion_default and not is_three_3d:
                    try:
                        q_enc = urllib.parse.quote(f"{kw}, {prompt[:60]}, cinematic studio lighting, zero text, zero watermark")
                        req_h = min(1440, int(h * 1.14))
                        iu = f"https://image.pollinations.ai/prompt/{q_enc}?width={w}&height={req_h}&model=flux&nologo=true&seed={1000 + si * 77}"
                        with urllib.request.urlopen(urllib.request.Request(iu, headers={"User-Agent": "Mozilla/5.0 JarvisOS/8.0"}), timeout=4) as resp:
                            b = resp.read()
                            if len(b) > 2048:
                                raw_img.write_bytes(b)
                                src_still = raw_img
                    except Exception:
                        pass
                if src_still is None:
                    c_top, c_bot, c_acc = palettes[(si + seed) % len(palettes)]
                    ppm_p = tdp / f"s_{si}.ppm"
                    _draw_hud_ppm(ppm_p, pw, ph, si, c_acc)
                    src_still = ppm_p

                crop_prefix = "crop=iw:ih*0.87:0:0," if src_still == raw_img else ""
                z_expr = "min(zoom+0.0005,1.03)" if src_still == ppm_p else "min(zoom+0.0014,1.14)"
                vf = f"{crop_prefix}scale={w}:{h}:force_original_aspect_ratio=increase,crop={w}:{h},zoompan=z='{z_expr}':d=1:s={w}x{h}:fps=24,format=yuv420p"
                r_still = subprocess.run(
                    [
                        "ffmpeg", "-y", "-threads", "2", "-loop", "1", "-t", f"{seg_dur:.2f}", "-i", str(src_still),
                        "-vf", vf, "-an", "-c:v", "libx264", "-preset", "ultrafast", str(norm_mp4),
                    ],
                    capture_output=True, timeout=25,
                )
                got_seg = r_still.returncode == 0 and norm_mp4.is_file()
            if got_seg:
                norm_clips.append(norm_mp4)

        if not norm_clips:
            return {"ok": False, "video_path": "", "motion_html_path": str(html_file), "voice_provider": v_prov}

        # Synthesize warm pad + sub-bass BGM WAV
        wav_p = tdp / "bgm.wav"
        sr_rate = 22050
        chords = [(220.0, 277.18, 329.63), (196.0, 246.94, 293.66), (174.61, 220.0, 261.63), (164.81, 207.65, 246.94)]
        total_smp = int(dur * sr_rate)
        pcm = bytearray()
        cut_times = [round(m["start"], 3) for m in scenes_meta[1:]]
        for k in range(total_smp):
            t = k / float(sr_rate)
            ch = chords[int(t / max(0.8, seg_dur)) % len(chords)]
            pad = sum(math.sin(2.0 * math.pi * f * t) + 0.25 * math.sin(4.0 * math.pi * f * t) for f in ch) / (len(ch) * 1.25)
            sub = 0.4 * math.sin(2.0 * math.pi * (ch[0] * 0.5) * t)
            env = (0.14 if has_voice else 0.28) * min(1.0, t * 2.5, max(0.0, (dur - t) * 1.6))
            sfx = 0.0
            if t < 0.26:
                sfx += math.sin(2.0 * math.pi * (86.0 - 48.0 * min(1.0, t / 0.14)) * t) * math.exp(-t * 11.0) * 0.25
            for ct in cut_times:
                dt = t - ct
                if -0.10 <= dt <= 0.22:
                    sfx += math.sin(2.0 * math.pi * (160.0 + 340.0 * max(0.0, 0.12 - abs(dt))) * (dt + 0.10)) * math.exp(-dt * dt * 120.0) * 0.20
                if 0.08 <= dt <= 0.13:
                    lt = dt - 0.08
                    sfx += math.sin(2.0 * math.pi * (340.0 + 560.0 * (lt / 0.05)) * lt) * math.sin(math.pi * lt / 0.05) * 0.15
            sample = (pad * 0.7 + sub * 0.3) * env * 22000 + sfx * 22000
            pcm.extend(struct.pack("<h", max(-32000, min(32000, int(sample)))))
        with wave.open(str(wav_p), "wb") as wf:
            wf.setnchannels(1)
            wf.setsampwidth(2)
            wf.setframerate(sr_rate)
            wf.writeframes(bytes(pcm))

        list_txt = tdp / "clips.txt"
        list_txt.write_text("".join(f"file '{c}'\n" for c in norm_clips), encoding="utf-8")
        joined_mp4 = tdp / "joined.mp4"
        subprocess.run(
            ["ffmpeg", "-y", "-threads", "2", "-f", "concat", "-safe", "0", "-i", str(list_txt), "-c", "copy", str(joined_mp4)],
            capture_output=True, timeout=25,
        )
        video_in = joined_mp4 if joined_mp4.is_file() else norm_clips[0]
        clean_lbl = re.sub(r"[^a-zA-Z0-9 .,!?-]", " ", prompt)[:48].strip() or "JarvisOS Video"

        if has_voice:
            f_complex = "[1:a]volume=1.0[va];[2:a]volume=0.28[ba];[va][ba]amix=inputs=2:duration=first:dropout_transition=2[aout]"
            base_cmd = [
                "ffmpeg", "-y", "-threads", "2", "-i", str(video_in), "-i", str(voice_path), "-i", str(wav_p),
                "-filter_complex", f_complex, "-map", "0:v", "-map", "[aout]",
            ]
        else:
            base_cmd = ["ffmpeg", "-y", "-threads", "2", "-i", str(video_in), "-i", str(wav_p)]

        tail_args = [
            "-t", str(dur), "-c:v", "libx264", "-preset", "ultrafast", "-crf", "24",
            "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest", "-metadata", f"title={clean_lbl}", str(mp4_file),
        ]
        if use_ass:
            ass_escaped = str(ass_path).replace("\\", "/").replace(":", "\\:")
            res = subprocess.run([*base_cmd, "-vf", f"ass='{ass_escaped}'", *tail_args], capture_output=True, timeout=65)
            if res.returncode != 0 or not mp4_file.is_file():
                subprocess.run([*base_cmd, *tail_args], capture_output=True, timeout=65)
        else:
            subprocess.run([*base_cmd, *tail_args], capture_output=True, timeout=65)

    out_obj: dict[str, Any] = {
        "ok": mp4_file.is_file(),
        "video_path": str(mp4_file) if mp4_file.is_file() else "",
        "motion_html_path": str(html_file),
        "voice_provider": v_prov,
    }
    if three_html_file.is_file():
        out_obj["three_html_path"] = str(three_html_file)
    if remotion_proj_dir:
        out_obj["remotion_project_dir"] = remotion_proj_dir
    return out_obj


XFADE_TRANSITIONS = (
    "fade", "wipeleft", "wiperight", "wipeup", "wipedown", "slideleft", "slideright",
    "slideup", "slidedown", "circlecrop", "rectcrop", "distance", "fadeblack",
    "fadewhite", "radial", "smoothleft", "smoothright", "smoothup", "smoothdown",
    "circleopen", "circleclose", "vertopen", "vertclose", "horzopen", "horzclose",
    "dissolve", "pixelize", "diagtl", "diagtr", "diagbl", "diagbr", "hlslice",
    "hrslice", "vuslice", "vdslice", "hblur", "fadegrays", "wipetl", "wipetr",
    "wipebl", "wipebr", "zoomin",
)


def _ffmpeg_probe_media(input_path: str) -> dict[str, Any]:
    fp = Path(str(input_path or "")).expanduser()
    if not fp.is_file():
        return {"ok": False, "error": f"File not found: {fp}"}
    if not shutil.which("ffprobe"):
        return {"ok": True, "path": str(fp), "bytes": fp.stat().st_size}
    r = subprocess.run(
        ["ffprobe", "-v", "error", "-show_entries", "format=duration,size,bit_rate:stream=codec_name,codec_type,width,height,r_frame_rate", "-of", "json", str(fp)],
        capture_output=True, text=True, timeout=12,
    )
    if r.returncode != 0:
        return {"ok": False, "error": (r.stderr or "ffprobe failed")[-300:]}
    try:
        info = json.loads(r.stdout)
    except Exception:
        info = {"raw": r.stdout[:1000]}
    return {"ok": True, "path": str(fp), "probe": info}


def ffmpeg_video_tool(
    op: str = "probe",
    args: dict[str, Any] | None = None,
    out_dir: Path | None = None,
    vault: Any = None,
    db: Any = None,
    **kwargs: Any,
) -> dict[str, Any]:
    """Unified local FFmpeg + Pillow + edge-tts Studio tool (kajisho5/n0an/bryanwhl skills parity).

    Zero cloud API or GPU required: supports probe, crop_vertical, trim, concat, xfade_merge (40+
    transitions), burn_captions, normalize_audio, extract_frames, reel_from_slides, speed.
    """
    merged_args: dict[str, Any] = dict(args or {})
    merged_args.update(kwargs)
    args = merged_args
    out_dir = out_dir or (Path(os.environ.get("JARVIS_OS_HOME", str(Path.home() / ".jarvis-os"))) / "media_vault")
    clean_op = str(op or args.get("op") or "probe").strip().lower()
    if clean_op == "probe":
        return _ffmpeg_probe_media(str(args.get("input_path") or args.get("path") or ""))
    if clean_op == "remotion_three_init":
        p_txt = str(args.get("prompt") or args.get("text") or "JarvisOS 3D Remotion Short").strip()
        asp = int(args.get("aspect") or 0)
        d_sec = max(6, min(60, int(args.get("duration_sec") or 16)))
        sc_arr = args.get("scenes") if isinstance(args.get("scenes"), list) else None
        return scaffold_remotion_three_project(p_txt, out_dir, scenes=sc_arr, aspect=asp, dur=d_sec)
    if clean_op == "remotion_three_render":
        p_txt = str(args.get("prompt") or args.get("text") or "JarvisOS 3D Remotion Short").strip()
        asp = int(args.get("aspect") or 0)
        d_sec = max(6, min(60, int(args.get("duration_sec") or 16)))
        sc_arr = args.get("scenes") if isinstance(args.get("scenes"), list) else None
        rp = scaffold_remotion_three_project(p_txt, out_dir, scenes=sc_arr, aspect=asp, dur=d_sec)
        proj_d = Path(rp["project_dir"])
        rem_out = proj_d / "out.mp4"
        if (proj_d / "node_modules" / "@remotion" / "cli").exists():
            subprocess.run(["npx", "--no-install", "remotion", "render", "src/index.ts", "JarvisThree3D", str(rem_out), "--gl=angle"], cwd=str(proj_d), capture_output=True, timeout=180)
        if rem_out.is_file():
            return {"ok": True, "op": clean_op, "video_path": str(rem_out), **rp}
        prev_vp = str(db.get_setting("video_provider", "html_motion") if db else "html_motion")
        if db is not None:
            db.set_setting("video_provider", "threejs_3d")
        vres = render_studio_video(prompt=p_txt, out_dir=out_dir, vault=vault, db=db, aspect=asp, dur=d_sec, scenes_override=sc_arr)
        if db is not None:
            db.set_setting("video_provider", prev_vp)
        return {**rp, **vres, "op": clean_op, "fallback_engine": "threejs_3d"}
    if not shutil.which("ffmpeg"):
        return {"ok": False, "error": "ffmpeg binary not installed in PATH (pkg install ffmpeg)."}

    out_dir.mkdir(parents=True, exist_ok=True)
    stamp = int(time.time())
    out_path_raw = str(args.get("output_path") or "").strip()
    out_file = Path(out_path_raw).expanduser() if out_path_raw else (out_dir / f"ffmpeg_{clean_op}_{stamp}.mp4")
    out_file.parent.mkdir(parents=True, exist_ok=True)
    in_raw = str(args.get("input_path") or args.get("path") or "").strip()

    if clean_op == "crop_vertical":
        inp = Path(in_raw).expanduser()
        if not inp.is_file():
            return {"ok": False, "error": f"Input not found: {inp}"}
        w = int(args.get("width") or 1080)
        h = int(args.get("height") or 1920)
        fps = max(15, min(60, int(args.get("fps") or 30)))
        vf = f"scale={w}:{h}:force_original_aspect_ratio=increase,crop={w}:{h},fps={fps},format=yuv420p"
        r = subprocess.run(
            ["ffmpeg", "-y", "-threads", "2", "-i", str(inp), "-vf", vf, "-c:v", "libx264", "-preset", "ultrafast", "-crf", "22", "-c:a", "aac", str(out_file)],
            capture_output=True, text=True, timeout=90,
        )
        return {"ok": r.returncode == 0 and out_file.is_file(), "op": clean_op, "video_path": str(out_file), "stderr": (r.stderr or "")[-400:]}

    if clean_op == "trim":
        inp = Path(in_raw).expanduser()
        if not inp.is_file():
            return {"ok": False, "error": f"Input not found: {inp}"}
        ss = str(args.get("start_sec") or args.get("start") or "0")
        dur_s = str(args.get("duration_sec") or args.get("duration") or "15")
        r = subprocess.run(
            ["ffmpeg", "-y", "-threads", "2", "-ss", ss, "-i", str(inp), "-t", dur_s, "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-c:a", "aac", str(out_file)],
            capture_output=True, text=True, timeout=90,
        )
        return {"ok": r.returncode == 0 and out_file.is_file(), "op": clean_op, "video_path": str(out_file), "stderr": (r.stderr or "")[-400:]}

    if clean_op == "normalize_audio":
        inp = Path(in_raw).expanduser()
        if not inp.is_file():
            return {"ok": False, "error": f"Input not found: {inp}"}
        r = subprocess.run(
            ["ffmpeg", "-y", "-threads", "2", "-i", str(inp), "-c:v", "copy", "-af", "loudnorm=I=-14:LRA=11:TP=-1.5", "-c:a", "aac", str(out_file)],
            capture_output=True, text=True, timeout=90,
        )
        return {"ok": r.returncode == 0 and out_file.is_file(), "op": clean_op, "video_path": str(out_file), "stderr": (r.stderr or "")[-400:]}

    if clean_op == "extract_frames":
        inp = Path(in_raw).expanduser()
        if not inp.is_file():
            return {"ok": False, "error": f"Input not found: {inp}"}
        frames_dir = Path(str(args.get("output_dir") or (out_dir / f"frames_{stamp}"))).expanduser()
        frames_dir.mkdir(parents=True, exist_ok=True)
        fps_v = str(args.get("fps") or "1")
        r = subprocess.run(
            ["ffmpeg", "-y", "-threads", "2", "-i", str(inp), "-vf", f"fps={fps_v},scale=540:-1", str(frames_dir / "frame_%03d.jpg")],
            capture_output=True, text=True, timeout=60,
        )
        files = sorted(str(p) for p in frames_dir.glob("frame_*.jpg"))[:30]
        return {"ok": r.returncode == 0 and bool(files), "op": clean_op, "frames": files, "count": len(files)}

    if clean_op == "concat":
        inputs = [Path(str(x)).expanduser() for x in (args.get("inputs") or []) if Path(str(x)).expanduser().is_file()]
        if len(inputs) < 2:
            return {"ok": False, "error": "concat requires at least 2 valid file paths in `inputs`."}
        w = int(args.get("width") or 1080)
        h = int(args.get("height") or 1920)
        fps = max(15, min(60, int(args.get("fps") or 30)))
        with tempfile.TemporaryDirectory() as td:
            tdp = Path(td)
            norm_list: list[Path] = []
            for idx_c, inp in enumerate(inputs[:16]):
                np_clip = tdp / f"c_{idx_c}.mp4"
                subprocess.run(
                    ["ffmpeg", "-y", "-threads", "2", "-i", str(inp), "-vf", f"scale={w}:{h}:force_original_aspect_ratio=increase,crop={w}:{h},fps={fps},format=yuv420p", "-an", "-c:v", "libx264", "-preset", "ultrafast", str(np_clip)],
                    capture_output=True, timeout=45,
                )
                if np_clip.is_file():
                    norm_list.append(np_clip)
            if not norm_list:
                return {"ok": False, "error": "Failed to normalize clips for concat."}
            ltxt = tdp / "list.txt"
            ltxt.write_text("".join(f"file '{p}'\n" for p in norm_list), encoding="utf-8")
            r = subprocess.run(["ffmpeg", "-y", "-threads", "2", "-f", "concat", "-safe", "0", "-i", str(ltxt), "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", str(out_file)], capture_output=True, text=True, timeout=90)
            return {"ok": r.returncode == 0 and out_file.is_file(), "op": clean_op, "video_path": str(out_file), "stderr": (r.stderr or "")[-400:]}

    if clean_op in ("xfade_merge", "reel_from_slides"):
        inputs = [Path(str(x)).expanduser() for x in (args.get("inputs") or []) if Path(str(x)).expanduser().is_file()]
        prompt_txt = str(args.get("prompt") or args.get("narration") or "JarvisOS Studio Reel").strip()
        if not inputs:
            # Synthesize crisp 1080x1920 30fps studio reel via Pillow slides (if installed) or render_studio_video HD
            hd_res = render_studio_video(
                prompt=prompt_txt,
                out_dir=out_dir,
                vault=vault,
                db=db,
                aspect=int(args.get("aspect") or 0),
                dur=max(8, min(60, int(args.get("duration_sec") or 20))),
                scenes_override=args.get("scenes") if isinstance(args.get("scenes"), list) else None,
            )
            return {**hd_res, "op": clean_op, "transitions_available": list(XFADE_TRANSITIONS)}
        w = int(args.get("width") or 1080)
        h = int(args.get("height") or 1920)
        fps = max(15, min(60, int(args.get("fps") or 30)))
        slide_dur = max(1.5, float(args.get("slide_sec") or 3.5))
        xfade_dur = max(0.2, min(1.2, float(args.get("transition_sec") or 0.45)))
        trans_name = str(args.get("transition") or "fade").strip().lower()
        if trans_name not in XFADE_TRANSITIONS:
            trans_name = "fade"
        with tempfile.TemporaryDirectory() as td:
            tdp = Path(td)
            segs: list[Path] = []
            for idx_s, src in enumerate(inputs[:12]):
                seg_p = tdp / f"s_{idx_s}.mp4"
                is_img = src.suffix.lower() in (".png", ".jpg", ".jpeg", ".webp", ".bmp", ".ppm")
                if is_img:
                    vf = f"scale={w}:{h}:force_original_aspect_ratio=increase,crop={w}:{h},zoompan=z='min(zoom+0.0012,1.12)':d=1:s={w}x{h}:fps={fps},format=yuv420p"
                    cmd = ["ffmpeg", "-y", "-threads", "2", "-loop", "1", "-t", f"{slide_dur:.2f}", "-i", str(src), "-vf", vf, "-an", "-c:v", "libx264", "-preset", "ultrafast", str(seg_p)]
                else:
                    vf = f"scale={w}:{h}:force_original_aspect_ratio=increase,crop={w}:{h},fps={fps},format=yuv420p"
                    cmd = ["ffmpeg", "-y", "-threads", "2", "-t", f"{slide_dur:.2f}", "-i", str(src), "-vf", vf, "-an", "-c:v", "libx264", "-preset", "ultrafast", str(seg_p)]
                subprocess.run(cmd, capture_output=True, timeout=45)
                if seg_p.is_file():
                    segs.append(seg_p)
            if not segs:
                return {"ok": False, "error": "No valid media segments encoded."}
            if len(segs) == 1:
                shutil.copyfile(segs[0], out_file)
            else:
                fc_parts: list[str] = []
                in_args: list[str] = []
                for sp in segs:
                    in_args.extend(["-i", str(sp)])
                prev_lbl = "[0:v]"
                for idx_x in range(1, len(segs)):
                    offset = max(0.2, idx_x * (slide_dur - xfade_dur))
                    tr = trans_name if trans_name != "auto" else XFADE_TRANSITIONS[(idx_x * 3) % len(XFADE_TRANSITIONS)]
                    out_lbl = f"[v{idx_x}]" if idx_x < len(segs) - 1 else "[vout]"
                    fc_parts.append(f"{prev_lbl}[{idx_x}:v]xfade=transition={tr}:duration={xfade_dur:.2f}:offset={offset:.2f}{out_lbl}")
                    prev_lbl = out_lbl
                subprocess.run(
                    ["ffmpeg", "-y", "-threads", "2", *in_args, "-filter_complex", ";".join(fc_parts), "-map", "[vout]", "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", str(out_file)],
                    capture_output=True, text=True, timeout=120,
                )
            # Optional voiceover + ASS karaoke captions overlay when prompt or audio provided
            aud_raw = str(args.get("audio_path") or "").strip()
            aud_p = Path(aud_raw).expanduser() if aud_raw else None
            total_t = max(2.0, len(segs) * slide_dur - max(0, len(segs) - 1) * xfade_dur)
            if (aud_p is None or not aud_p.is_file()) and str(args.get("narration") or args.get("prompt") or "").strip():
                vb, words, _ = synthesize_best_voice(prompt_txt, vault=vault, db=db)
                if len(vb) > 512:
                    vext = ".wav" if vb[:4] == b"RIFF" else ".mp3"
                    aud_p = tdp / f"voice{vext}"
                    aud_p.write_bytes(vb)
                    if _ffmpeg_has_ass() and words and out_file.is_file():
                        ass_f = tdp / "cap.ass"
                        _write_ass_karaoke(ass_f, words, w, h)
                        captioned = tdp / "captioned.mp4"
                        ass_esc = str(ass_f).replace("\\", "/").replace(":", "\\:")
                        r_mix = subprocess.run(
                            ["ffmpeg", "-y", "-threads", "2", "-i", str(out_file), "-i", str(aud_p), "-vf", f"ass='{ass_esc}'", "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest", str(captioned)],
                            capture_output=True, timeout=90,
                        )
                        if r_mix.returncode == 0 and captioned.is_file():
                            shutil.copyfile(captioned, out_file)
                            aud_p = None
            if aud_p is not None and aud_p.is_file() and out_file.is_file():
                muxed = tdp / "muxed.mp4"
                r_m = subprocess.run(["ffmpeg", "-y", "-threads", "2", "-i", str(out_file), "-i", str(aud_p), "-c:v", "copy", "-c:a", "aac", "-shortest", str(muxed)], capture_output=True, timeout=60)
                if r_m.returncode == 0 and muxed.is_file():
                    shutil.copyfile(muxed, out_file)
        return {"ok": out_file.is_file(), "op": clean_op, "video_path": str(out_file), "resolution": f"{w}x{h}", "fps": fps, "transition": trans_name}

    if clean_op == "burn_captions":
        inp = Path(in_raw).expanduser()
        if not inp.is_file():
            return {"ok": False, "error": f"Input not found: {inp}"}
        txt = str(args.get("text") or args.get("narration") or args.get("subtitles") or "").strip()
        if not txt:
            return {"ok": False, "error": "Provide `text` or `narration` for burn_captions."}
        with tempfile.TemporaryDirectory() as td:
            tdp = Path(td)
            pr = _ffmpeg_probe_media(str(inp)).get("probe") or {}
            streams = pr.get("streams") or []
            vs = next((s for s in streams if s.get("codec_type") == "video"), {})
            w = int(vs.get("width") or 1080)
            h = int(vs.get("height") or 1920)
            dur_v = float((pr.get("format") or {}).get("duration") or 16.0)
            words = estimate_word_timings(txt, dur_v)
            ass_f = tdp / "burn.ass"
            _write_ass_karaoke(ass_f, words, w, h)
            ass_esc = str(ass_f).replace("\\", "/").replace(":", "\\:")
            r = subprocess.run(["ffmpeg", "-y", "-threads", "2", "-i", str(inp), "-vf", f"ass='{ass_esc}'", "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-c:a", "copy", str(out_file)], capture_output=True, text=True, timeout=90)
            return {"ok": r.returncode == 0 and out_file.is_file(), "op": clean_op, "video_path": str(out_file), "stderr": (r.stderr or "")[-400:]}

    return {"ok": False, "error": f"Unsupported ffmpeg_video op: {clean_op}", "supported_ops": ["probe", "crop_vertical", "trim", "concat", "xfade_merge", "reel_from_slides", "burn_captions", "normalize_audio", "extract_frames", "remotion_three_init", "remotion_three_render"]}


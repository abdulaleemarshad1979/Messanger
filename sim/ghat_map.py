"""Overpass JSON -> ghat_map.html: zoomable map of the buildings and ghats. Usage: ghat_map.py overpass.json riverfront.json"""
import json, sys
import numpy as np
LAT0, LON0, R = 17.0083958, 81.7669466, 111320.0
K = R * np.cos(np.radians(LAT0))
xy = lambda lat, lon: [round((lon - LON0) * K, 1), round((lat - LAT0) * R, 1)]
els = json.load(open(sys.argv[1]))["elements"]
b = [[v for p in e["geometry"][:-1] for v in xy(p["lat"], p["lon"])] for e in els if "building" in e.get("tags", {}) and "geometry" in e]
ghats = [[e["tags"]["name"], *xy(e["lat"], e["lon"]), e["lat"], e["lon"]] for e in els
         if e["type"] == "node" and e.get("tags", {}).get("name") in ("Pushkar Ghat", "Saraswathi Ghat")]
bank = json.load(open(sys.argv[2]))["bank"]
html = """<!DOCTYPE html><meta charset=utf-8><meta name=viewport content="width=device-width"><title>Ghat map</title>
<style>body{margin:0;font:15px system-ui;background:#cfe3ee;color:#16222b}canvas{display:block;touch-action:none;cursor:grab}
#p{position:fixed;left:12px;top:12px;background:#fff;padding:12px 14px;border-radius:8px;max-width:290px}
button{font:inherit;display:block;width:100%;margin-top:6px;padding:8px;border:1px solid #9bb;border-radius:6px;background:#f3f7f9;text-align:left;cursor:pointer}
#c{position:fixed;right:8px;bottom:6px;font-size:12px;background:#fffc;padding:2px 6px}</style>
<canvas id=m></canvas><div id=p><b>Rajahmundry riverfront</b><br>Drag to move, scroll to zoom.<div id=g></div></div>
<div id=c>Map data © OpenStreetMap contributors (ODbL)</div><script>
const B=__B__,G=__G__,L=__L__,m=document.getElementById('m'),x=m.getContext('2d');let s,cx,cy;
const X=v=>(v-cx)*s+innerWidth/2,Y=v=>(cy-v)*s+innerHeight/2;
function draw(){const d=devicePixelRatio;m.width=innerWidth*d;m.height=innerHeight*d;m.style.width=innerWidth+'px';m.style.height=innerHeight+'px';x.setTransform(d,0,0,d,0,0);
x.fillStyle='#efece4';x.beginPath();L.forEach((p,i)=>x[i?'lineTo':'moveTo'](X(p[0]),Y(p[1])));x.lineTo(X(9e3),Y(L.at(-1)[1]));x.lineTo(X(9e3),Y(-9e3));x.lineTo(X(L[0][0]),Y(-9e3));x.fill();
x.fillStyle='#8d9aa3';x.beginPath();for(const b of B){for(let i=0;i<b.length;i+=2)x[i?'lineTo':'moveTo'](X(b[i]),Y(b[i+1]));x.closePath()}x.fill();
x.strokeStyle='#d9480f';x.lineWidth=3;x.setLineDash([9,6]);x.beginPath();L.forEach((p,i)=>x[i?'lineTo':'moveTo'](X(p[0]),Y(p[1])));x.stroke();x.setLineDash([]);
for(const g of G){x.fillStyle='#c2101c';x.beginPath();x.arc(X(g[1]),Y(g[2]),9,0,7);x.fill();x.font='600 17px system-ui';x.lineWidth=5;x.strokeStyle='#fff';x.strokeText(g[0],X(g[1])+14,Y(g[2])+6);x.fillText(g[0],X(g[1])+14,Y(g[2])+6)}
x.fillStyle='#16222b';x.font='13px system-ui';x.fillRect(16,innerHeight-22,500*s,4);x.fillText('500 m',16,innerHeight-28)}
function go(a,b,z){cx=a;cy=b;s=z;draw()}
const all=()=>go((G[0][1]+G[1][1])/2,(G[0][2]+G[1][2])/2,innerHeight/2300);
const add=(t,f)=>{const b=document.createElement('button');b.textContent=t;b.onclick=f;document.getElementById('g').append(b)};
add('Show both ghats',all);G.forEach(g=>add(`${g[0]} (${g[3].toFixed(4)}, ${g[4].toFixed(4)})`,()=>go(g[1],g[2],innerHeight/500)));
document.getElementById('g').insertAdjacentHTML('beforeend','<p style="margin:8px 0 0">Orange dashes: the pole line, estimated from the outermost buildings. Blue: river side.</p>');
let q;m.onpointerdown=e=>{q=[e.clientX,e.clientY];m.setPointerCapture(e.pointerId)};m.onpointerup=()=>q=null;
m.onpointermove=e=>{if(q){cx-=(e.clientX-q[0])/s;cy+=(e.clientY-q[1])/s;q=[e.clientX,e.clientY];draw()}};
m.onwheel=e=>{e.preventDefault();const f=Math.exp(-e.deltaY/500),a=(e.clientX-innerWidth/2)/s,b=(e.clientY-innerHeight/2)/s;cx+=a-a/f;cy-=b-b/f;s*=f;draw()};
onresize=draw;all()</script>"""
for k, v in (("__B__", b), ("__G__", ghats), ("__L__", bank)): html = html.replace(k, json.dumps(v, separators=(",", ":")))
open("ghat_map.html", "w").write(html); print(len(b), ghats, len(html) // 1024, "KB")

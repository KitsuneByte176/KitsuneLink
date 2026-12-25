#!/usr/bin/env python3
"""Generate dependency-free KitsuneLink desktop icons (PNG, ICO, ICNS)."""
from pathlib import Path
import struct
import zlib

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "desktop" / "target" / "branding"
OUT.mkdir(parents=True, exist_ok=True)
MOBILE_ASSETS = ROOT / "mobile" / "assets"
MOBILE_ASSETS.mkdir(parents=True, exist_ok=True)
DESKTOP_RESOURCES = ROOT / "desktop" / "src" / "main" / "resources" / "lt" / "fx"
DESKTOP_RESOURCES.mkdir(parents=True, exist_ok=True)

def inside_round_rect(x, y, size, radius):
    cx = min(max(x, radius), size - radius - 1)
    cy = min(max(y, radius), size - radius - 1)
    return (x-cx)**2 + (y-cy)**2 <= radius**2

def polygon(canvas, size, points, color):
    min_y = max(0, min(p[1] for p in points))
    max_y = min(size - 1, max(p[1] for p in points))
    for y in range(min_y, max_y + 1):
        xs = []
        for i, (x1, y1) in enumerate(points):
            x2, y2 = points[(i + 1) % len(points)]
            if y1 == y2:
                continue
            if min(y1, y2) <= y < max(y1, y2):
                xs.append(round(x1 + (y-y1) * (x2-x1) / (y2-y1)))
        xs.sort()
        for a, b in zip(xs[0::2], xs[1::2]):
            for x in range(max(0, a), min(size, b + 1)):
                put(canvas, size, x, y, color)

def put(canvas, size, x, y, color):
    if 0 <= x < size and 0 <= y < size:
        i = (y * size + x) * 4
        canvas[i:i+4] = bytes(color)

def ellipse(canvas, size, cx, cy, rx, ry, color):
    # Tiny 16px/32px variants round narrow artwork radii to zero; keep
    # one-pixel radii so the same vector artwork remains valid at every size.
    rx = max(1, rx)
    ry = max(1, ry)
    for y in range(max(0, cy-ry), min(size, cy+ry+1)):
        yy = ((y-cy)/ry)**2
        for x in range(max(0, cx-rx), min(size, cx+rx+1)):
            if ((x-cx)/rx)**2 + yy <= 1:
                put(canvas, size, x, y, color)

def make_png(size):
    px = bytearray(size * size * 4)
    scale = size / 1024
    def p(v): return round(v * scale)
    for y in range(size):
        for x in range(size):
            if inside_round_rect(x, y, size, p(190)):
                put(px, size, x, y, (17, 24, 39, 255))
    orange=(255,145,64,255); pale=(255,224,190,255); dark=(30,41,59,255)
    coral=(255,105,92,255); white=(255,250,242,255)
    polygon(px,size,[(p(300),p(420)),(p(235),p(150)),(p(480),p(300)),(p(512),p(275)),(p(544),p(300)),(p(789),p(150)),(p(724),p(420))],orange)
    polygon(px,size,[(p(330),p(370)),(p(285),p(220)),(p(435),p(330))],coral)
    polygon(px,size,[(p(694),p(370)),(p(739),p(220)),(p(589),p(330))],coral)
    polygon(px,size,[(p(255),p(390)),(p(512),p(300)),(p(769),p(390)),(p(730),p(690)),(p(512),p(850)),(p(294),p(690))],orange)
    ellipse(px,size,p(512),p(625),p(205),p(145),white)
    ellipse(px,size,p(405),p(520),p(31),p(42),dark)
    ellipse(px,size,p(619),p(520),p(31),p(42),dark)
    ellipse(px,size,p(416),p(510),p(9),p(12),white)
    ellipse(px,size,p(630),p(510),p(9),p(12),white)
    polygon(px,size,[(p(475),p(625)),(p(549),p(625)),(p(512),p(665))],dark)
    polygon(px,size,[(p(512),p(662)),(p(512),p(710)),(p(480),p(690))],dark)
    polygon(px,size,[(p(512),p(710)),(p(544),p(690)),(p(512),p(662))],dark)
    # Small cyan link mark at the lower edge signals connected devices.
    ellipse(px,size,p(512),p(790),p(50),p(24),(75,205,220,255))
    ellipse(px,size,p(512),p(790),p(27),p(10),dark)
    return encode_png(size, size, px)

def encode_png(w, h, rgba):
    raw = b"".join(b"\x00" + bytes(rgba[y*w*4:(y+1)*w*4]) for y in range(h))
    def chunk(kind, data):
        return struct.pack(">I",len(data))+kind+data+struct.pack(">I",zlib.crc32(kind+data)&0xffffffff)
    return (b"\x89PNG\r\n\x1a\n"+chunk(b"IHDR",struct.pack(">2I5B",w,h,8,6,0,0,0))
            +chunk(b"IDAT",zlib.compress(raw,9))+chunk(b"IEND",b""))

sizes=[16,32,48,64,128,256,512,1024]
pngs={s:make_png(s) for s in sizes}
(OUT/"KitsuneLink.png").write_bytes(pngs[1024])
(ROOT/"docs"/"KitsuneLink.png").write_bytes(pngs[1024])
(MOBILE_ASSETS/"kitsunelink.png").write_bytes(pngs[1024])
(DESKTOP_RESOURCES/"kitsunelink.png").write_bytes(pngs[1024])
entries=[]
for s in [16,32,48,64,128,256]:
    data=pngs[s]
    entries.append((s,data))
header=struct.pack("<HHH",0,1,len(entries))
offset=6+16*len(entries)
directory=b""
body=b""
for s,data in entries:
    directory+=struct.pack("<BBBBHHII",0 if s==256 else s,0 if s==256 else s,0,0,1,32,len(data),offset)
    body+=data
    offset+=len(data)
(OUT/"KitsuneLink.ico").write_bytes(header+directory+body)
chunks=[]
for s,kind in [(16,b"icp4"),(32,b"icp5"),(64,b"icp6"),(128,b"ic07"),(256,b"ic08"),(512,b"ic09"),(1024,b"ic10")]:
    data=pngs[s]
    chunks.append(kind+struct.pack(">I",len(data)+8)+data)
payload=b"".join(chunks)
(OUT/"KitsuneLink.icns").write_bytes(b"icns"+struct.pack(">I",len(payload)+8)+payload)
print(f"Generated KitsuneLink PNG/ICO/ICNS icons in {OUT}")

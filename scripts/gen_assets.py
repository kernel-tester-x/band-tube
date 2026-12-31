import os, math
from PIL import Image, ImageDraw

OUT = "band-quickapp/src/common"
IMG = os.path.join(OUT, "img")
os.makedirs(IMG, exist_ok=True)

# 1. Crisp BandTube Logo (96x96)
logo = Image.new("RGBA", (96, 96), (0, 0, 0, 0))
d = ImageDraw.Draw(logo)
d.rounded_rectangle([6, 16, 90, 80], radius=20, fill=(255, 0, 0, 255))
d.polygon([(39, 32), (39, 64), (66, 48)], fill=(255, 255, 255, 255))
logo.save(os.path.join(OUT, "logo.png"))

# 2. 24 smooth native <image-animator> frames (160x90) for Offline Demo Player (24 FPS!)
for i in range(24):
    t = (i / 24.0) * 2.0 * math.pi
    im = Image.new("RGB", (160, 90), (10, 10, 16))
    dr = ImageDraw.Draw(im)
    r = int(180 + 75 * math.sin(t))
    g = int(80 + 75 * math.sin(t + 2.0))
    b = int(180 + 75 * math.sin(t + 4.0))
    col = (r, g, b)
    for idx in range(12):
        x = 8 + idx * 12
        h = int(16 + 40 * (0.5 + 0.5 * math.sin(t + idx * 0.55)))
        dr.rounded_rectangle([x, 80 - h, x + 8, 80], radius=3, fill=col)
    ox = int(80 + 58 * math.cos(t))
    oy = int(20 + 6 * math.sin(t * 2))
    dr.ellipse([ox - 7, oy - 7, ox + 7, oy + 7], fill=(255, 255, 255), outline=col, width=2)
    dr.text((10, 8), "BANDTUBE 60HZ DEMO", fill=(235, 235, 245))
    im.save(os.path.join(IMG, f"demo_{i}.jpg"), "JPEG", quality=72)

# 3. 24 smooth native <image-animator> vertical Shorts frames (176x240)
for i in range(24):
    t = (i / 24.0) * 2.0 * math.pi
    im = Image.new("RGB", (176, 240), (10, 10, 16))
    dr = ImageDraw.Draw(im)
    r = int(200 + 55 * math.sin(t))
    g = int(60 + 60 * math.sin(t + 2.1))
    b = int(140 + 100 * math.sin(t + 4.2))
    col = (r, g, b)
    shift = int(12 * math.sin(t))
    dr.rounded_rectangle([42, 34 + shift, 134, 198 + shift], radius=44, fill=(24, 24, 34), outline=col, width=4)
    dr.rounded_rectangle([52, 46 + shift, 124, 186 + shift], radius=34, fill=(6, 6, 10))
    rad = int(20 + 4 * math.sin(t * 2))
    dr.ellipse([88 - rad, 116 + shift - rad, 88 + rad, 116 + shift + rad], fill=col)
    dr.polygon([(83, 106 + shift), (83, 126 + shift), (100, 116 + shift)], fill=(255, 255, 255))
    dr.text((34, 214), "MI BAND 10 SHORTS", fill=(240, 240, 245))
    im.save(os.path.join(IMG, f"short_{i}.jpg"), "JPEG", quality=72)

print("Generated logo + 48 smooth 24fps demo/shorts frames OK")

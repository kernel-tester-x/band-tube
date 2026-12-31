import os, math
from PIL import Image, ImageDraw

OUT = "band-quickapp/src/common"
IMG = os.path.join(OUT, "img")
ICONS = os.path.join(OUT, "icons")
os.makedirs(IMG, exist_ok=True)
os.makedirs(ICONS, exist_ok=True)

# 1. Crisp YouTube-style Logo (96x96)
logo = Image.new("RGBA", (96, 96), (0, 0, 0, 0))
d = ImageDraw.Draw(logo)
d.rounded_rectangle([6, 16, 90, 80], radius=20, fill=(255, 0, 0, 255))
d.polygon([(39, 32), (39, 64), (66, 48)], fill=(255, 255, 255, 255))
logo.save(os.path.join(OUT, "logo.png"))

# 2. Crisp Vector-Drawn White PNG Icons (48x48) - ZERO missing-glyph boxes on Mi Band 10!
def make_icon(name, draw_fn):
    im = Image.new("RGBA", (48, 48), (0, 0, 0, 0))
    draw_fn(ImageDraw.Draw(im))
    im.save(os.path.join(ICONS, f"{name}.png"))

make_icon("play", lambda dr: dr.polygon([(15, 10), (15, 38), (38, 24)], fill=(255, 255, 255, 255)))
make_icon("pause", lambda dr: (
    dr.rounded_rectangle([12, 10, 21, 38], radius=3, fill=(255, 255, 255, 255)),
    dr.rounded_rectangle([27, 10, 36, 38], radius=3, fill=(255, 255, 255, 255))
))
make_icon("back", lambda dr: dr.line([(30, 11), (16, 24), (30, 37)], fill=(255, 255, 255, 255), width=5, joint="curve"))
make_icon("prev", lambda dr: (
    dr.rounded_rectangle([11, 13, 16, 35], radius=2, fill=(255, 255, 255, 255)),
    dr.polygon([(36, 13), (36, 35), (18, 24)], fill=(255, 255, 255, 255))
))
make_icon("next", lambda dr: (
    dr.polygon([(12, 13), (12, 35), (30, 24)], fill=(255, 255, 255, 255)),
    dr.rounded_rectangle([32, 13, 37, 35], radius=2, fill=(255, 255, 255, 255))
))
make_icon("fs", lambda dr: (
    dr.line([(10, 18), (10, 10), (18, 10)], fill=(255, 255, 255, 255), width=4),
    dr.line([(30, 10), (38, 10), (38, 18)], fill=(255, 255, 255, 255), width=4),
    dr.line([(10, 30), (10, 38), (18, 38)], fill=(255, 255, 255, 255), width=4),
    dr.line([(30, 38), (38, 38), (38, 30)], fill=(255, 255, 255, 255), width=4)
))
make_icon("close", lambda dr: (
    dr.line([(13, 13), (35, 35)], fill=(255, 255, 255, 255), width=5),
    dr.line([(35, 13), (13, 35)], fill=(255, 255, 255, 255), width=5)
))
make_icon("home", lambda dr: (
    dr.polygon([(24, 9), (9, 23), (39, 23)], fill=(255, 255, 255, 255)),
    dr.rectangle([14, 23, 34, 38], fill=(255, 255, 255, 255)),
    dr.rectangle([21, 29, 27, 38], fill=(0, 0, 0, 255))
))
make_icon("shorts", lambda dr: (
    dr.rounded_rectangle([14, 8, 34, 40], radius=9, fill=(255, 0, 0, 255)),
    dr.polygon([(21, 18), (21, 30), (31, 24)], fill=(255, 255, 255, 255))
))
make_icon("yt_pill", lambda dr: (
    dr.rounded_rectangle([4, 11, 44, 37], radius=9, fill=(255, 0, 0, 255)),
    dr.polygon([(20, 17), (20, 31), (32, 24)], fill=(255, 255, 255, 255))
))
make_icon("heart", lambda dr: (
    dr.ellipse([10, 12, 25, 27], fill=(255, 255, 255, 255)),
    dr.ellipse([23, 12, 38, 27], fill=(255, 255, 255, 255)),
    dr.polygon([(11, 22), (37, 22), (24, 38)], fill=(255, 255, 255, 255))
))

# 3. Clean Dark Placeholder Thumbnail (184x104) while real thumbnail loads
ph = Image.new("RGB", (184, 104), (24, 24, 28))
pdr = ImageDraw.Draw(ph)
pdr.rounded_rectangle([70, 36, 114, 68], radius=10, fill=(255, 0, 0))
pdr.polygon([(87, 44), (87, 60), (102, 52)], fill=(255, 255, 255))
ph.save(os.path.join(IMG, "thumb_placeholder.jpg"), "JPEG", quality=80)

# 4. 24 Smooth Gradient Ambient Demo Frames (160x90) + Shorts Frames (176x240)
for i in range(24):
    t = (i / 24.0) * 2.0 * math.pi
    im = Image.new("RGB", (160, 90), (14, 14, 18))
    dr = ImageDraw.Draw(im)
    # Soft cinematic YouTube red/amber light sweep
    cx = int(80 + 48 * math.cos(t))
    cy = int(45 + 18 * math.sin(t))
    for r_step, alpha in [(52, (48, 12, 16)), (34, (110, 18, 24)), (18, (215, 28, 36))]:
        dr.ellipse([cx - r_step, cy - r_step, cx + r_step, cy + r_step], fill=alpha)
    # Crisp center play badge
    dr.rounded_rectangle([62, 31, 98, 59], radius=8, fill=(255, 0, 0))
    dr.polygon([(76, 38), (76, 52), (89, 45)], fill=(255, 255, 255))
    im.save(os.path.join(IMG, f"demo_{i}.jpg"), "JPEG", quality=75)

for i in range(24):
    t = (i / 24.0) * 2.0 * math.pi
    im = Image.new("RGB", (176, 240), (12, 12, 16))
    dr = ImageDraw.Draw(im)
    cx = int(88 + 38 * math.sin(t))
    cy = int(115 + 34 * math.cos(t))
    for r_step, col in [(68, (45, 10, 22)), (44, (105, 16, 34)), (24, (220, 24, 48))]:
        dr.ellipse([cx - r_step, cy - r_step, cx + r_step, cy + r_step], fill=col)
    dr.rounded_rectangle([66, 98, 110, 134], radius=11, fill=(255, 0, 0))
    dr.polygon([(83, 107), (83, 125), (99, 116)], fill=(255, 255, 255))
    im.save(os.path.join(IMG, f"short_{i}.jpg"), "JPEG", quality=75)

print("Generated crisp PNG icons + YouTube-style placeholders & 24FPS frames OK")

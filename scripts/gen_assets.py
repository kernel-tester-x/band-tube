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


# 5. Lock Permanent Matched Signing Keystore (APK + RPK) so future APK updates never break Interconnect
import base64, shutil, subprocess

PERMANENT_JKS_B64 = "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"

def install_permanent_signing_keys():
    ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    jks_path = os.path.join(ROOT, "android-app", "app", "band-tube.jks")
    p12_path = "/tmp/band-tube-perm.p12"
    if os.path.isdir(os.path.dirname(jks_path)):
        with open(jks_path, "wb") as f:
            f.write(base64.b64decode(PERMANENT_JKS_B64))
        if os.path.exists(p12_path):
            os.remove(p12_path)
        subprocess.run([
            "keytool", "-importkeystore", "-noprompt",
            "-srckeystore", jks_path,
            "-destkeystore", p12_path,
            "-srcstoretype", "JKS", "-deststoretype", "PKCS12",
            "-srcstorepass", "bandtube123", "-deststorepass", "bandtube123",
        ], check=True)
        rel_dir = os.path.join(ROOT, "band-quickapp", "sign", "release")
        dbg_dir = os.path.join(ROOT, "band-quickapp", "sign", "debug")
        os.makedirs(rel_dir, exist_ok=True)
        os.makedirs(dbg_dir, exist_ok=True)
        rel_priv = os.path.join(rel_dir, "private.pem")
        rel_cert = os.path.join(rel_dir, "certificate.pem")
        p1 = subprocess.run(
            ["openssl", "pkcs12", "-in", p12_path, "-nocerts", "-nodes", "-passin", "pass:bandtube123"],
            capture_output=True, check=True
        )
        subprocess.run(["openssl", "pkey", "-out", rel_priv], input=p1.stdout, check=True)
        p2 = subprocess.run(
            ["openssl", "pkcs12", "-in", p12_path, "-clcerts", "-nokeys", "-passin", "pass:bandtube123"],
            capture_output=True, check=True
        )
        subprocess.run(["openssl", "x509", "-out", rel_cert], input=p2.stdout, check=True)
        shutil.copyfile(rel_priv, os.path.join(dbg_dir, "private.pem"))
        shutil.copyfile(rel_cert, os.path.join(dbg_dir, "certificate.pem"))
        os.remove(p12_path)
        print("Installed permanent BandTube signing keys (APK + RPK) OK")

install_permanent_signing_keys()

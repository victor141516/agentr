"""Crops and scales a phone screenshot for the README with headless Chromium (no image library needed).

    python3 tools/web-mock/crop_shot.py IN.png OUT.png TOP BOTTOM WIDTH
TOP/BOTTOM are pixel rows of the original to keep; WIDTH is the output width.
"""
import base64
import json
import os
import sys

sys.path.insert(0, os.path.dirname(__file__))
from e2e import Browser  # noqa: E402

src, out, top, bottom, width = sys.argv[1], sys.argv[2], int(sys.argv[3]), int(sys.argv[4]), int(sys.argv[5])
data = "data:image/png;base64," + base64.b64encode(open(src, "rb").read()).decode()
b = Browser(400, 400)
try:
    b.go("about:blank")
    png = b.js(f"""new Promise(res => {{
        const img = new Image();
        img.onload = () => {{
            const h = {bottom} - {top}, scale = {width} / img.width;
            const c = document.createElement('canvas');
            c.width = {width}; c.height = Math.round(h * scale);
            const g = c.getContext('2d'); g.imageSmoothingQuality = 'high';
            g.drawImage(img, 0, {top}, img.width, h, 0, 0, c.width, c.height);
            res(c.toDataURL('image/png'));
        }};
        img.src = {json.dumps(data)};
    }})""")
    open(out, "wb").write(base64.b64decode(png.split(",", 1)[1]))
    print("saved", out, os.path.getsize(out), "bytes")
finally:
    b.close()

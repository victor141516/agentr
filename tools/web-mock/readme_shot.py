"""Screenshot of the web remote for the README (against the mock): sh tools/web-mock/run.sh && python3 tools/web-mock/readme_shot.py"""
import os
import sys

sys.path.insert(0, os.path.dirname(__file__))
from e2e import Browser, MOCK, mock, open_app, open_conv  # noqa: E402

OUT = os.path.join(os.path.dirname(__file__), "..", "..", "assets", "web-remote.png")

mock("/mock/reset", {})
b = Browser(1280, 760)
try:
    open_app(b)
    open_conv(b, "Batería y pantalla")
    b.wait("[...document.querySelectorAll('img.att')].every(i => i.complete)", what="images")
    b.screenshot(OUT)
    print("saved", os.path.abspath(OUT))
finally:
    b.close()

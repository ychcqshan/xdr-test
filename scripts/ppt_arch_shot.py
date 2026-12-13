"""从 archify 生成的 xdr-platform.html 中截取产品架构图（SVG 区域），用于 PPT。

用法：
    D:/programs/anaconda3/python.exe scripts/ppt_arch_shot.py
输出：
    docs/ppt/xdr-platform-report/assets/tech-arch.png（2x 像素）
"""
import base64
import os
import sys
import time

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__))))
from cdp import CDP  # noqa: E402

HTML = os.path.abspath(os.path.join(
    os.path.dirname(os.path.abspath(__file__)), "..",
    ".archify", "architecture-xdr-platform-20261212-1450", "xdr-platform.html"))
OUT = os.path.abspath(os.path.join(
    os.path.dirname(os.path.abspath(__file__)), "..",
    "docs", "ppt", "xdr-platform-report", "assets", "tech-arch.png"))

PORT = int(os.environ.get("CDP_PORT", "9555"))
SCALE = float(os.environ.get("SHOT_SCALE", "2"))
PAD = int(os.environ.get("SHOT_PAD", "0"))


def main():
    cdp = CDP(port=PORT)
    # 给页面足够宽度，避免 SVG 被容器压小；2x 设备像素比让文字原生清晰
    cdp.send("Emulation.setDeviceMetricsOverride", width=1520, height=1100,
             deviceScaleFactor=int(SCALE), mobile=False)
    url = "file:///" + HTML.replace("\\", "/")
    cdp.navigate(url, wait=2.0)
    cdp.ev("(() => { document.querySelectorAll('.viewer-toolbar,.toolbar,.export-menu,[class*=toast]').forEach(e => e.style.display='none'); return 1; })()")
    time.sleep(0.6)

    rect = cdp.ev("""(() => {
        const svg = document.querySelector('.diagram-container svg') || document.querySelector('svg[data-preset]');
        if (!svg) return null;
        const r = svg.getBoundingClientRect();
        return {x: r.x + window.scrollX, y: r.y + window.scrollY, w: r.width, h: r.height};
    })()""")
    if not rect:
        print("[err] 未找到 SVG")
        return 1
    print(f"[rect] x={rect['x']:.1f} y={rect['y']:.1f} w={rect['w']:.1f} h={rect['h']:.1f}")

    clip = {
        "x": max(0.0, rect["x"] - PAD),
        "y": max(0.0, rect["y"] - PAD),
        "width": rect["w"] + PAD * 2,
        "height": rect["h"] + PAD * 2,
        "scale": 1,
    }
    r = cdp.send("Page.captureScreenshot", format="png", clip=clip,
                 captureBeyondViewport=True, fromSurface=True)
    data = base64.b64decode(r["data"])
    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    with open(OUT, "wb") as f:
        f.write(data)
    print(f"[ok] {OUT}  {len(data)} bytes  {int(clip['width']*SCALE)}x{int(clip['height']*SCALE)}")

    cdp.send("Emulation.clearDeviceMetricsOverride")
    cdp.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())

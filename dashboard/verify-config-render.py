"""在真实 Chrome 里渲染配置编辑器并截图（无头模式，不联网）。

    python dashboard/verify-config-render.py [配置文件...]

做法：把真实配置内联注入页面，模拟「打开文件」后调用页面自身的 render()，
再用 headless Chrome 截图到 dashboard/preview-config-editor.png，并导出渲染摘要。
"""

from __future__ import annotations

import glob
import io
import json
import os
import pathlib
import re
import subprocess
import sys
import tempfile

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")

BASE = pathlib.Path(__file__).resolve().parent
PAGE = BASE / "sesame-config-editor.html"
CHROME = pathlib.Path(r"C:\Program Files\Google\Chrome\Application\chrome.exe")
SHOT = BASE / "preview-config-editor.png"

# 注入脚本：不等用户选文件，直接把真实配置交给页面自己的 openFiles。
INJECT = """
(async () => {
  const cfg = window.__TEST_CONFIG__;
  const file = new File([cfg.text], cfg.name, { type: "application/json" });
  await openFiles([file]);
  if (cfg.model) {
    // 切到指定模块，便于截取复杂字段的渲染效果
    const item = [...document.querySelectorAll(".nav-item")].find(el => el.dataset.model === cfg.model);
    if (item) item.click();
  }
  await new Promise(r => setTimeout(r, 120));
  document.title = "rendered";
})();
"""


def build_page(config_path: pathlib.Path, model: str | None = None) -> str:
    """生成用于截图的临时页面副本；原始 HTML 不做任何修改。

    测试引导必须和页面脚本在**同一个 <script> 作用域**里执行：页面脚本是严格模式，
    顶层 function 声明不保证挂到 window 上，所以直接调用 openFiles 而不是 window.openFiles。
    """
    html = PAGE.read_text(encoding="utf-8")
    text = config_path.read_text(encoding="utf-8")
    payload = json.dumps({"name": config_path.name, "text": text, "model": model}, ensure_ascii=False)

    scripts = list(re.finditer(r"<script>([\s\S]*?)</script>", html))
    if not scripts:
        raise RuntimeError("页面里找不到 <script>")
    last = scripts[-1]
    bootstrap = f"""
/* ---------- 截图测试引导（仅临时副本） ---------- */
window.__TEST_CONFIG__ = {payload};
{INJECT}
"""
    new_body = last.group(1) + bootstrap
    return html[:last.start(1)] + new_body + html[last.end(1):]


def main() -> int:
    if not CHROME.exists():
        print(f"找不到 Chrome：{CHROME}", file=sys.stderr)
        return 1

    argv = sys.argv[1:]
    model = None
    if "--model" in argv:
        idx = argv.index("--model")
        model = argv[idx + 1] if idx + 1 < len(argv) else None
        argv = argv[:idx] + argv[idx + 2:]

    sync_root = os.environ.get("SESAME_SYNC_ROOT", r"D:\Sync")
    configs = [pathlib.Path(p) for p in argv] if argv else [
        pathlib.Path(p) for p in sorted(glob.glob(os.path.join(sync_root, "**", "lxself-config-*.json"), recursive=True))
    ][:1]
    if not configs:
        print("找不到配置文件", file=sys.stderr)
        return 1

    config_path = configs[0]
    if not PAGE.exists():
        print("缺少编辑器页面", file=sys.stderr)
        return 1

    html = build_page(config_path, model)

    out_name = f"preview-config-editor{('-' + model) if model else ''}.png"
    shot = BASE / out_name

    with tempfile.TemporaryDirectory() as tmp:
        page_path = pathlib.Path(tmp) / "editor-test.html"
        page_path.write_text(html, encoding="utf-8")
        cmd = [
            str(CHROME), "--headless=new", "--disable-gpu", "--no-sandbox",
            "--hide-scrollbars", "--window-size=1500,2400",
            "--virtual-time-budget=6000",
            f"--screenshot={shot}",
            page_path.as_uri(),
        ]
        proc = subprocess.run(cmd, capture_output=True, text=True,
                              encoding="utf-8", errors="replace", timeout=120)

    if not shot.exists():
        print("截图失败", file=sys.stderr)
        print(proc.stdout)
        print(proc.stderr, file=sys.stderr)
        return 1

    print(f"已生成截图：{shot}  ({shot.stat().st_size} 字节)")
    return 0


if __name__ == "__main__":
    sys.exit(main())

"""把真实状态文件注入面板，输出渲染后的关键信息，便于核对。

用法：
    python verify-render.py <状态文件> [...]

需要本机 node（仅用于在沙箱里跑面板脚本，不会联网）。
"""
import json
import pathlib
import re
import subprocess
import sys
import tempfile

# Windows 控制台默认 GBK，面板输出里有 ✓/✗ 这类符号，统一按 UTF-8 写。
if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")

base = pathlib.Path(__file__).resolve().parent
html = (base / "sesame-status-dashboard.html").read_text(encoding="utf-8")
script = re.findall(r"<script>(.*?)</script>", html, re.S)[0]

records = []
for raw in sys.argv[1:]:
    p = pathlib.Path(raw)
    records.append({
        "path": p.name,
        "data": json.loads(p.read_text(encoding="utf-8")),
        "error": None,
        "fileTime": 0,
        "deviceDir": None,
    })

harness = r"""
const fs = require("fs");
const vm = require("vm");
const RECORDS = JSON.parse(fs.readFileSync(process.argv[2], "utf8"));
const script = fs.readFileSync(process.argv[3], "utf8");

function el() {
  return {
    innerHTML: "", textContent: "", hidden: false, checked: true, value: "",
    classList: { add() {}, remove() {}, contains() { return false; } },
    addEventListener() {}, setAttribute() {}, getAttribute() { return null; },
    querySelectorAll() { return []; }, closest() { return null; },
    parentElement: { classList: { add() {}, remove() {} } },
  };
}
const nodes = new Map();
const store = new Map();
const sandbox = {
  console,
  document: {
    getElementById(id) { if (!nodes.has(id)) nodes.set(id, el()); return nodes.get(id); },
    querySelectorAll() { return []; },
    querySelector() { return null; },
    addEventListener() {},
    get body() { return el(); },
  },
  setTimeout, clearTimeout, setInterval, clearInterval,
  Date, Math, JSON, Number, String, Array, Object, Set, Map, RegExp, Promise,
  Error, encodeURIComponent,
  localStorage: {
    getItem: k => (store.has(k) ? store.get(k) : null),
    setItem: (k, v) => store.set(k, v),
    removeItem: k => store.delete(k),
  },
  location: { protocol: "http:" },
  navigator: {},
  fetch: () => Promise.resolve(),
};
sandbox.window = sandbox;
vm.createContext(sandbox);
vm.runInContext(script, sandbox);

sandbox.RECORDS = RECORDS;
const report = vm.runInContext(`
  (function () {
    // 走真实加载路径：applyRecords 自己过滤未登录文件。
    applyRecords(RECORDS, "");

    const lines = [];
    const shown = state.records.length;
    lines.push("输入文件: " + RECORDS.length + "，展示: " + shown +
      "，跳过未登录: " + (RECORDS.length - shown));
    lines.push("fileInfo: " + document.getElementById("fileInfo").textContent);

    const nav = document.getElementById("deviceNav").innerHTML;
    const names = [];
    const re = /dt-name[^>]*>([^<]+)</g;
    let m;
    while ((m = re.exec(nav))) names.push(m[1]);
    lines.push("设备卡片: " + (names.length ? names.join(" | ") : "(无)"));

    const root = document.getElementById("root").innerHTML;
    const blocks = [];
    const bre = /<div class="rounds">([\\s\\S]*?)<\\/div>\\s*<\\/div>/g;
    while ((m = bre.exec(root))) blocks.push(m[1]);
    lines.push("任务轮摘要块: " + blocks.length);
    blocks.forEach((body, i) => {
      const head = (body.match(/rd-head">([^<]*)/) || [])[1] || "";
      const ats = [];
      const are = /rd-at">([^<]*)</g;
      let a;
      while ((a = are.exec(body))) ats.push(a[1]);
      const note = (body.match(/rd-empty">([^<]*)/) || [])[1] || "";
      lines.push("  块" + (i + 1) + " [" + head.trim() + "] 条数=" + ats.length +
        (ats.length ? " 首=" + ats[0] + " 末=" + ats[ats.length - 1] : "") +
        (note ? " 提示=" + note.trim() : ""));
      if (ats.length) {
        const sorted = ats.slice().sort((x, y) => x.localeCompare(y));
        lines.push("    时间顺序: " + (JSON.stringify(ats) === JSON.stringify(sorted) ? "旧→新 ✓" : "乱序 ✗"));
      }
    });
    return lines.join("\\n");
  })()
`, sandbox);
console.log(report);
// 面板自带 15 秒自动刷新定时器，沙箱里没有页面生命周期，手动结束即可。
process.exit(0);
"""

with tempfile.TemporaryDirectory() as tmp:
    rec_path = pathlib.Path(tmp) / "records.json"
    js_path = pathlib.Path(tmp) / "main.js"
    harness_path = pathlib.Path(tmp) / "harness.js"
    rec_path.write_text(json.dumps(records, ensure_ascii=False), encoding="utf-8")
    js_path.write_text(script, encoding="utf-8")
    harness_path.write_text(harness, encoding="utf-8")
    r = subprocess.run(["node", str(harness_path), str(rec_path), str(js_path)],
                       capture_output=True, text=True, encoding="utf-8")
    print(r.stdout)
    if r.stderr:
        print("STDERR:", r.stderr)
    raise SystemExit(r.returncode)

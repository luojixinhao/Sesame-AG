"""校验「保存到文件」的写入路径：有句柄时直接写回，无句柄/只读时不下载。

模拟浏览器 FileSystemFileHandle：
- createWritable().write/close 记录写入内容；
- queryPermission/requestPermission 返回授权状态；
- 只读句柄 createWritable 抛 NotAllowedError。

需要本机 node（仅沙箱内执行页面脚本，不联网）。
"""

from __future__ import annotations

import io
import json
import os
import pathlib
import subprocess
import sys
import tempfile

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")

BASE = pathlib.Path(__file__).resolve().parent
PAGE = BASE / "sesame-config-editor.html"
DEFAULT_CFG = os.environ.get("SESAME_CONFIG_PATH", "")

NODE = r"""
const fs = require("fs"), vm = require("vm");
const page = fs.readFileSync(process.argv[2], "utf8");
const cfgText = fs.readFileSync(process.argv[3], "utf8");
const scripts = [...page.matchAll(/<script>([\s\S]*?)<\/script>/g)].map(m => m[1]);
const code = scripts[scripts.length - 1];

const noop = () => {};
const makeEl = () => ({ style:{}, classList:{add:noop,remove:noop,toggle:noop,contains:()=>false},
  addEventListener:noop, querySelector:()=>null, querySelectorAll:()=>[], appendChild:noop,
  innerHTML:"", textContent:"", value:"", checked:false, disabled:false, dataset:{}, title:"", click:noop });
const els = new Map();
const downloads = [];
const toasts = [];
const sandbox = {
  console,
  document: {
    getElementById: id => { if (!els.has(id)) els.set(id, makeEl()); return els.get(id); },
    querySelectorAll: () => [], createElement: makeEl, body: makeEl(),
  },
  window: { addEventListener: noop },
  location: { protocol: "http:" },
  setTimeout, clearTimeout,
  URL: { createObjectURL: () => "blob:x", revokeObjectURL: noop },
  Blob: function () {},
  Map, Set, JSON, Number, String, Math, Date, Object, Array, RegExp, Error,
  parseInt, parseFloat, confirm: () => true,
  downloads, toasts,
};
sandbox.globalThis = sandbox;
vm.createContext(sandbox);
vm.runInContext(code, sandbox, { filename: "e.js" });

// 替换副作用函数，便于断言
vm.runInContext(`
  toast = (m, k) => __toasts.push([m, k]);
  downloadCopy = t => __downloads.push(t);
`, sandbox);
sandbox.__toasts = toasts;
sandbox.__downloads = downloads;

const get = e => vm.runInContext(e, sandbox);
const call = (e, ...a) => { sandbox.__args = a; return vm.runInContext(e, sandbox); };

function makeHandle(mode) {
  const written = [];
  return {
    name: "lxself-config-test.json",
    queryPermission: async () => (mode === "denied" ? "denied" : "granted"),
    requestPermission: async () => (mode === "denied" ? "denied" : "granted"),
    createWritable: async () => {
      if (mode === "readonly") {
        const err = new Error("not allowed"); err.name = "NotAllowedError"; throw err;
      }
      return { write: async t => written.push(t), close: async () => {} };
    },
    getFile: async () => ({ text: async () => cfgText }),
    __written: written,
  };
}

function load(handle) {
  get("state").doc = get("parseConfig")(cfgText);
  get("state").originalValues = get("collectOriginalValues")();
  get("state").fileName = "lxself-config-test.json";
  get("state").fileHandle = handle;
  call("setValue(__args[0], __args[1], __args[2])", "BaseModel", "taskExecutionRounds", 4);
  get("updateDirtyUi")();
}

(async () => {
  const results = {};

  // 1) 可写句柄：写回文件，不下载
  downloads.length = 0;
  const good = makeHandle("rw");
  load(good);
  const ok = await get("saveConfig")();
  results.writable = {
    returned: ok,
    wrote: good.__written.length,
    value: good.__written.length
      ? JSON.parse(good.__written[0]).modelFieldsMap.BaseModel.taskExecutionRounds.value : null,
    downloads: downloads.length,
    dirty: get("state").dirty.size,
  };

  // 2) 只读句柄：报错、不下载、保持未保存
  downloads.length = 0;
  toasts.length = 0;
  load(makeHandle("readonly"));
  const ro = await get("saveConfig")();
  results.readonly = {
    returned: ro,
    downloads: downloads.length,
    dirty: get("state").dirty.size,
    toast: (toasts[toasts.length - 1] || [])[0] || "",
  };

  // 3) 无句柄：不下载，保存按钮禁用
  downloads.length = 0;
  toasts.length = 0;
  load(null);
  const none = await get("saveConfig")();
  results.nohandle = {
    returned: none,
    downloads: downloads.length,
    dirty: get("state").dirty.size,
    saveDisabled: els.get("btnSave").disabled,
    status: els.get("status").textContent,
  };

  // 4) 另存副本仍然下载
  downloads.length = 0;
  get("state").doc = get("parseConfig")(cfgText);
  call("downloadCopy(__args[0])", get("formatLikeApp")(get("state").doc, 0));
  results.download = { downloads: downloads.length };

  console.log(JSON.stringify(results, null, 1));
})();
"""


def main() -> int:
    if len(sys.argv) > 1:
        cfg = pathlib.Path(sys.argv[1])
    elif DEFAULT_CFG:
        cfg = pathlib.Path(DEFAULT_CFG)
    else:
        print("请传入配置路径，或设置 SESAME_CONFIG_PATH", file=sys.stderr)
        return 1
    if not cfg.exists():
        print(f"找不到配置：{cfg}", file=sys.stderr)
        return 1

    with tempfile.TemporaryDirectory() as tmp:
        script = pathlib.Path(tmp) / "t.js"
        script.write_text(NODE, encoding="utf-8")
        proc = subprocess.run(
            ["node", str(script), str(PAGE), str(cfg)],
            capture_output=True, text=True, encoding="utf-8", errors="replace",
        )
    if proc.returncode != 0:
        print(proc.stdout)
        print(proc.stderr, file=sys.stderr)
        return 1

    r = json.loads(proc.stdout)
    failed = False

    w = r["writable"]
    print(f"可写句柄 : 写回={w['wrote']} 值={w['value']} 下载={w['downloads']} 未保存={w['dirty']}")
    if not (w["returned"] and w["wrote"] == 1 and w["value"] == 4 and w["downloads"] == 0 and w["dirty"] == 0):
        print("  ✗ 可写句柄下应直接写回且不下载")
        failed = True

    ro = r["readonly"]
    print(f"只读句柄 : 下载={ro['downloads']} 未保存={ro['dirty']} 提示={ro['toast']}")
    if not (ro["returned"] is False and ro["downloads"] == 0 and ro["dirty"] == 1):
        print("  ✗ 只读句柄不应下载，且修改应保持未保存")
        failed = True

    n = r["nohandle"]
    print(f"无句柄   : 下载={n['downloads']} 未保存={n['dirty']} 保存按钮禁用={n['saveDisabled']}")
    print(f"           状态栏：{n['status']}")
    if not (n["returned"] is False and n["downloads"] == 0 and n["saveDisabled"] is True):
        print("  ✗ 无句柄时不应下载，且保存按钮应禁用")
        failed = True

    d = r["download"]
    print(f"另存副本 : 下载={d['downloads']}")
    if d["downloads"] != 1:
        print("  ✗ 另存副本应产生一次下载")
        failed = True

    print("\n结果：" + ("失败" if failed else "通过"))
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())

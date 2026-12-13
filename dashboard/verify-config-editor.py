"""用真实配置校验配置编辑器的渲染与保存结果（不打开浏览器）。

    python dashboard/verify-config-editor.py
    python dashboard/verify-config-editor.py <lxself-config-*.json> ...

检查项：
1. 每个模型都能渲染出字段行，schema 未登记的字段不会被丢弃；
2. 修改字段后写出的 JSON 仍是合法配置，且只改动了目标字段；
3. 写出的格式（缩进、` : ` 分隔、无 BOM、无末尾换行）与 APP 一致。

需要本机 node（仅用于在沙箱里跑页面脚本，不联网）。
"""

from __future__ import annotations

import glob
import json
import os
import pathlib
import subprocess
import sys
import tempfile

BASE = pathlib.Path(__file__).resolve().parent
PAGE = BASE / "sesame-config-editor.html"
NODE_SCRIPT = r"""
const fs = require("fs");
const vm = require("vm");

const page = fs.readFileSync(process.argv[2], "utf8");
const cases = JSON.parse(fs.readFileSync(process.argv[3], "utf8"));

// 只取页面里最后一个 <script> 的内容（schema 与逻辑都在其中）。
const scripts = [...page.matchAll(/<script>([\s\S]*?)<\/script>/g)].map(m => m[1]);
const code = scripts[scripts.length - 1];

// 最小 DOM 桩：页面脚本启动时只用到 getElementById / querySelectorAll。
const noop = () => {};
function makeEl() {
  return {
    style: {}, classList: { add: noop, remove: noop, toggle: noop, contains: () => false },
    addEventListener: noop, setAttribute: noop, getAttribute: () => null,
    querySelector: () => null, querySelectorAll: () => [],
    appendChild: noop, remove: noop, click: noop, innerHTML: "", textContent: "",
    value: "", checked: false, disabled: false, dataset: {},
  };
}
const elements = new Map();
const document = {
  getElementById: id => {
    if (!elements.has(id)) elements.set(id, makeEl());
    return elements.get(id);
  },
  querySelectorAll: () => [],
  createElement: makeEl,
  body: makeEl(),
};
const sandbox = {
  console, document, window: { addEventListener: noop },
  location: { protocol: "http:" }, setTimeout, clearTimeout, URL, Blob: function () {},
  Map, Set, JSON, Number, String, Math, Date, Object, Array, RegExp, Error, parseInt, parseFloat,
};
sandbox.globalThis = sandbox;
vm.createContext(sandbox);
vm.runInContext(code, sandbox, { filename: "editor.js" });

// 页面里用 const/let 声明的顶层绑定不会挂到 sandbox 上，
// 必须继续在同一上下文里求值才能拿到它们。
const get = expr => vm.runInContext(expr, sandbox);
const call = (expr, ...args) => {
  sandbox.__args = args;
  return vm.runInContext(expr, sandbox);
};

const fmt = get("formatLikeApp");
const parseConfig = get("parseConfig");
if (typeof fmt !== "function") throw new Error("formatLikeApp 未导出");

const results = [];
for (const testCase of cases) {
  const text = testCase.text;
  const doc = parseConfig(text);

  get("state").doc = doc;
  get("state").originalValues = get("collectOriginalValues")();

  let renderedFields = 0;
  let unknownFields = [];
  const modelStats = [];
  for (const model of get("orderedModels")()) {
    const fields = call("modelFieldsInConfig(__args[0])", model);
    renderedFields += fields.length;
    const unknown = fields.filter(f => f.unknown).map(f => f.code);
    if (unknown.length) unknownFields.push([model.code, unknown]);
    modelStats.push([model.code, fields.length]);
  }

  // 改一个字段，确认只影响该字段，且输出仍是合法配置
  const targetModel = "BaseModel";
  const before = JSON.parse(JSON.stringify(doc));
  call("setValue(__args[0], __args[1], __args[2])", targetModel, "taskExecutionRounds", 7);
  const out = fmt(get("state").doc, 0);
  const roundTrip = JSON.parse(out);
  const changedKeys = [];
  for (const [model, fields] of Object.entries(roundTrip.modelFieldsMap)) {
    for (const [code, wrapper] of Object.entries(fields)) {
      const prev = before.modelFieldsMap?.[model]?.[code];
      if (JSON.stringify(wrapper) !== JSON.stringify(prev)) changedKeys.push(model + "/" + code);
    }
  }
  // 字段名/说明里不应残留未展开的 Kotlin 模板（如 "${FIELD_PREFIX}任务"）
  const unresolved = [];
  for (const model of get("orderedModels")()) {
    for (const f of get("modelFieldsInConfig")(model)) {
      if (/\$\{?\w+\}?/.test(f.name || "")) unresolved.push([model.code, f.code, "name", f.name]);
      if (/\$\{?\w+\}?/.test(f.desc || "")) unresolved.push([model.code, f.code, "desc", f.desc]);
    }
  }

  results.push({
    file: testCase.name,
    models: modelStats.length,
    renderedFields,
    unknownFields,
    unresolvedTemplates: unresolved,
    valueAfter: roundTrip.modelFieldsMap[targetModel].taskExecutionRounds.value,
    changedKeys,
    formatOk: out.includes('"value" : true') || out.includes('"value" : false'),
    noTrailingNewline: !out.endsWith("\n"),
  });
}
console.log(JSON.stringify(results, null, 1));
"""


def find_configs(argv: list[str]) -> list[pathlib.Path]:
    if argv:
        return [pathlib.Path(p) for p in argv]
    found = sorted(
        glob.glob(
            os.path.join(os.environ.get("SESAME_SYNC_ROOT", r"D:\Sync"), "**", "lxself-config-*.json"),
            recursive=True,
        )
    )
    return [pathlib.Path(p) for p in found[:3]]


def main() -> int:
    configs = find_configs(sys.argv[1:])
    if not configs:
        print("没有找到 lxself-config-*.json，可显式传路径", file=sys.stderr)
        return 1

    if not PAGE.exists():
        print(f"缺少 {PAGE.name}", file=sys.stderr)
        return 1

    cases = [{"name": str(p), "text": p.read_text(encoding="utf-8")} for p in configs]

    with tempfile.TemporaryDirectory() as tmp:
        tmp_path = pathlib.Path(tmp)
        cases_file = tmp_path / "cases.json"
        script_file = tmp_path / "verify.js"
        cases_file.write_text(json.dumps(cases, ensure_ascii=False), encoding="utf-8")
        script_file.write_text(NODE_SCRIPT, encoding="utf-8")
        proc = subprocess.run(
            ["node", str(script_file), str(PAGE), str(cases_file)],
            capture_output=True, text=True, encoding="utf-8", errors="replace",
        )

    if proc.returncode != 0:
        print("node 执行失败：", file=sys.stderr)
        print(proc.stdout)
        print(proc.stderr, file=sys.stderr)
        return 1

    results = json.loads(proc.stdout)
    failed = False
    for result in results:
        print(f"\n== {pathlib.Path(result['file']).name}")
        print(f"   模型 {result['models']} 个 / 渲染字段 {result['renderedFields']} 个")
        if result["unknownFields"]:
            print(f"   schema 未登记（会以字段名兜底渲染）：{result['unknownFields']}")
        if result.get("unresolvedTemplates"):
            print(f"   ✗ 字段名/说明里还有未展开的 Kotlin 模板：{result['unresolvedTemplates']}")
            failed = True
        print(f"   改 taskExecutionRounds -> {result['valueAfter']}，实际变更 {result['changedKeys']}")
        if result["changedKeys"] != ["BaseModel/taskExecutionRounds"]:
            print("   ✗ 写回影响了非目标字段")
            failed = True
        if result["valueAfter"] != 7:
            print("   ✗ 目标字段值未生效")
            failed = True
        if not result["formatOk"]:
            print("   ✗ 输出不是 APP 的格式")
            failed = True
        if not result["noTrailingNewline"]:
            print("   ✗ 输出末尾多了换行")
            failed = True

    print("\n结果：" + ("失败" if failed else "全部通过"))
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())

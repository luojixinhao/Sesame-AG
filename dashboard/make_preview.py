"""生成自包含的验收预览页。

用法：
    python make_preview.py                      # 用 sample-devices/ 下的固定设备目录
    python make_preview.py f1.json f2.json      # 指定若干状态文件

固定设备目录结构（与面板一致）：
    sample-devices/<设备目录>/sesame-AG/status/lxself-status-*.json
"""
import base64
import json
import pathlib
import sys

base = pathlib.Path(__file__).resolve().parent
html = (base / "sesame-status-dashboard.html").read_text(encoding="utf-8")

records = []


def add_record(rel_path: str, data: dict):
    records.append({
        "path": rel_path,
        "data": data,
        "error": None,
        "fileTime": 0,
        # 预览页直接用路径首段作为设备目录
        "deviceDir": rel_path.split("/")[0] if "/" in rel_path else None,
    })


if len(sys.argv) > 1:
    for raw in sys.argv[1:]:
        path = pathlib.Path(raw)
        add_record(path.name, json.loads(path.read_text(encoding="utf-8")))
else:
    root = base / "sample-devices"
    if not root.is_dir():
        print(f"缺少目录: {root}")
        print("请提供状态文件参数，或创建 sample-devices/<设备>/sesame-AG/status/")
        sys.exit(1)
    for path in sorted(root.rglob("lxself-status-*.json")):
        rel = path.relative_to(root).as_posix()
        add_record(rel, json.loads(path.read_text(encoding="utf-8")))

payload = json.dumps(records, ensure_ascii=False)
injection = f"""
<script>
(function() {{
  const RECORDS = {payload};
  try {{
    renderMissingDevices(Array.from(new Set(RECORDS.map(r => r.deviceDir).filter(Boolean))));
    applyRecords(RECORDS, "（离线预览）");
    const firstHead = document.querySelector(".major-head");
    if (firstHead) {{
      const scope = firstHead.getAttribute("data-scope");
      openMajors.add(scope);
      firstHead.parentElement.classList.add("open");
    }}
  }} catch (e) {{
    document.getElementById("root").innerHTML =
      '<div class="empty">注入数据渲染失败：' + e.message + '</div>';
  }}
}})();
</script>
"""

out = html.replace("</body>", injection + "</body>")
target = base / "verify-preview.html"
target.write_text(out, encoding="utf-8")

print(f"written: {target}")
print(f"records: {len(records)}")
for rec in records:
    core = (rec["data"] or {}).get("lxself") or {}
    print(f"  {rec['path']}: majors={len(core.get('majors') or [])} device={rec['deviceDir']}")

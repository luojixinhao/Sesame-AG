"""把 dashboard 与真实状态数据合成一个自包含的验收页面。

用法：
    python make_preview.py [状态文件...]

不给参数时使用 sample-status.json。可传多份文件验证多设备聚合。
输出 dashboard/verify-preview.html：打开即用真实数据渲染。
"""
import json
import pathlib
import sys

base = pathlib.Path(__file__).resolve().parent
html = (base / "sesame-status-dashboard.html").read_text(encoding="utf-8")

paths = [pathlib.Path(p) for p in sys.argv[1:]] or [base / "sample-status.json"]

records = []
for path in paths:
    data = json.loads(path.read_text(encoding="utf-8"))
    records.append({
        "path": path.name,
        "data": data,
        "error": None,
        "fileTime": 0,
        "deviceName": "",
    })

payload = json.dumps(records, ensure_ascii=False)
injection = f"""
<script>
(function() {{
  const RECORDS = {payload};
  try {{
    state.records = RECORDS;
    state.activeDevice = null;
    openMajors.clear();
    const ok = RECORDS.filter(r => r.data).length;
    document.getElementById("fileInfo").textContent = "验收预览 ｜ 已加载 " + ok + " 个状态文件";
    render();
    // 默认展开第一台设备的第一个大项，便于肉眼确认小项行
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
print(f"records: {len(records)} -> {[r['path'] for r in records]}")
for rec in records:
    core = (rec["data"] or {}).get("lxself") or {}
    print(f"  {rec['path']}: majors={len(core.get('majors') or [])}")

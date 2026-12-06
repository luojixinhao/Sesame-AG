"""把 dashboard 与真实状态数据合成一个自包含的验收页面。

输出 dashboard/verify-preview.html：打开即用真实数据渲染，不需要手动选文件。
"""
import json
import pathlib
import sys

base = pathlib.Path(__file__).resolve().parent
html = (base / "sesame-status-dashboard.html").read_text(encoding="utf-8")
data_path = pathlib.Path(sys.argv[1]) if len(sys.argv) > 1 else base / "sample-status.json"
data = json.loads(data_path.read_text(encoding="utf-8"))

payload = json.dumps(data, ensure_ascii=False)
# 在 </script> 前注入：加载后立即用真实数据渲染一次
injection = f"""
<script>
(function() {{
  const DATA = {payload};
  try {{
    currentData = DATA;
    document.getElementById("fileInfo").textContent =
      "验收预览数据 ｜ 更新 " + (DATA.updatedAtText || fmtTime(DATA.updatedAt));
    render(DATA);
    // 默认展开前两个大项，便于肉眼确认小项行
    document.querySelectorAll(".major[data-code]").forEach(function (el, i) {{
      if (i < 2) {{ openMajors.add(el.getAttribute("data-code")); el.classList.add("open"); }}
    }});
  }} catch (e) {{
    document.getElementById("root").innerHTML =
      '<div class="empty">注入数据渲染失败：' + e.message + '</div>';
  }}
}})();
</script>
"""

out = html.replace("</body>", injection + "</body>")
(base / "verify-preview.html").write_text(out, encoding="utf-8")
print(f"written: {base / 'verify-preview.html'}")
print(f"data: {data_path.name}  majors={len(data.get('lxself', {}).get('majors') or [])}")

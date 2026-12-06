# 面板示例数据

`sesame-status-dashboard.html` 支持两种读取方式：

1. **选择同步根目录**（推荐）：一次选中 Syncthing 根目录（如 `E:\__SyncTmp`），
   面板按固定的 6 台设备目录扫描：

   ```
   <同步根目录>/
     DownloadAndroid_mpRedmiK80Pro_dOIrTr40/sesame-AG/status/lxself-status-*.json
     DownloadAndroid_mpXiaomi6_dOIrTr40/sesame-AG/status/lxself-status-*.json
     DownloadAndroid_mpXiaomi8_dOIrTr40/sesame-AG/status/lxself-status-*.json
     DownloadAndroid_mpRedmiNote11_dOIrTr40/sesame-AG/status/lxself-status-*.json
     DownloadAndroid_mpRedmiK60_dOIrTr40/sesame-AG/status/lxself-status-*.json
     DownloadAndroid_mpRedmiNote5A_dOIrTr40/sesame-AG/status/lxself-status-*.json
   ```

   没扫到的设备会在页面上以「未找到」列出。

2. **选择文件**：直接选若干 `lxself-status-*.json`，用于快速查看单台设备。

## 离线预览

`make_preview.py` 会把数据内嵌进 `verify-preview.html`，双击即可打开：

```powershell
# 用本目录下的 sample-devices/<设备>/sesame-AG/status/ 结构
python make_preview.py

# 或指定若干状态文件
python make_preview.py a.json b.json
```

本目录的 `sample-devices/` 只是结构示例，内容为脱敏后的真实状态快照，
可按需替换或删除。

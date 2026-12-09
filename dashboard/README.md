# 面板示例数据

本目录有两个页面：

| 页面 | 用途 |
| --- | --- |
| `sesame-status-dashboard.html` | 只读状态面板：看运行状态、业务指标、风控与轮次摘要 |
| `sesame-config-editor.html` | 配置编辑器：载入 `lxself-config-*.json`，按 APP 设置页的方式改配置并写回 |

`sesame-status-dashboard.html` 支持三种读取方式：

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

   Chrome/Edge 下使用 `showDirectoryPicker` **只进入这 6 个 `status` 子目录**，
   不会枚举整个根目录，因此不会再弹出「将 N 个文件上传到此网站?」。
   Firefox/Safari（或浏览器限制了该 API）才回退为文件夹上传模式。

2. **选择文件**：直接选若干 `lxself-status-*.json`，用于快速查看单台设备。

3. **拖拽**：把设备目录拖进页面，等价于第 1 种。

面板只解析 `lxself-status-*.json`。同一目录下的 `status-*.json`（老版本）、
`config-*.json`、`lxself-config-*.json` 都会被忽略，不会再出现“解析失败”。

## 自动刷新

工具栏的「自动刷新」默认开启，每 15 秒重新读取一次同步目录：

- 目录句柄会存进 `IndexedDB`，**刷新浏览器后自动复用**：授权仍有效时直接读最新数据，
  与老版本一致，不需要再点「选择同步根目录」。
- 浏览器把授权降级为 `prompt` 时，工具栏会出现「恢复目录授权」按钮，
  点一下即可继续自动刷新（`requestPermission` 必须由用户手势触发）。
- 自动刷新会保留当前选中的设备与展开状态，不会跳回全部设备视图。
- 开关状态跨刷新保留（`localStorage`）。

### 一键启动（推荐）

双击本目录的 **`启动面板.vbs`**：

- 后台启动本地服务并自动打开浏览器，**不会留一个黑窗口**；
- 服务只在后台常驻，关掉浏览器标签页后空闲 10 分钟自动退出，不用手动关；
- 重复双击不会起第二个服务，只会重新打开页面；
- 端口固定 `8730`（IndexedDB 按 origin 隔离，换端口等于丢失已记住的目录授权）。

启动失败时看日志：`%TEMP%\sesame-dashboard-serve.log`。

如果你机器上已经有常驻的 XAMPP Apache，也可以让它托管面板、省掉这个后台进程，
配置步骤见 [`XAMPP-本地托管.md`](./XAMPP-本地托管.md)。

### 为什么必须用 http 打开

浏览器只在**安全上下文且非 `file://`** 的页面里允许 `showDirectoryPicker` 与
`IndexedDB` 持久化目录句柄。双击 HTML 用 `file://` 打开时：

- `showDirectoryPicker` 直接抛 `SecurityError`，只能退化为文件夹上传模式；
- `IndexedDB` 打开会静默挂起，句柄无法保存。

这两种情况都会导致“刷新后又要重新选目录、自动刷新失效”。所以请用上面的
`启动面板.vbs`，或者手动起服务：

```powershell
python dashboard/serve.py --open     # http://127.0.0.1:8730
python dashboard/serve.py --idle-timeout 0   # 不自动退出
```

## 刷新后保持

即使目录句柄不可用（首次使用、换浏览器、`file://`），面板仍会把解析结果写入
`localStorage`，刷新后先恢复上一次的数据，并在标题栏标注缓存时间。

## 面板上容易误读的三处

| 展示 | 含义 |
| --- | --- |
| `未执行`（灰虚线） | 后端 PENDING 且没有任何执行计数：本轮还没轮到它，**不是失败** |
| `本轮排队中 / 本轮执行中 / 本轮成功 / 本轮失败` | 本轮 `lastRun` 的真实结果；本轮尚未结束的大项会显示为排队中 |
| `进度卡片` | 本轮开始时间、耗时、成功/失败/中断数量与正在执行的任务 |

## 风控告警的几种形态

| 告警 | 含义 | 会屏蔽任务吗 |
| --- | --- | --- |
| `风控命中但无法定位到具体小项` | 共用查询接口被拒，归因不到单个功能 | 否，仅提示 |
| `xx · 被服务端限制 N 天` | 服务端明确了天数（如「请 5 天后再试」） | 是，只停该项，按天计 |
| `xx · 被服务端限制 N 分钟/小时` | 未声明天数的退避（5→10→20→40→60 分钟） | 是，只停该项，分钟级 |
| `循环继续已启用` | 上轮命中风控的大项排到队尾，本轮从它之后起跑 | — |

第一类**只展示当天的命中**：状态文件跨天时会清空前一天的未归因风控记录，
面板再按本地日期兜底过滤一次，所以昨天的命中不会挂到今天的面板上。

> **退避为什么是分钟级而不是小时**
>
> 12-08 真机对照（小米 8 同一台、同一天）：老版本 0.2.8 各模块 `today.success` 合计 **396**，
> 新版本小项「完成」只有 **171**，森林 78 个小项完成数为 **0**。
> 原因是共用查询接口（`queryCombineBiz`、`queryPropList`、`queryClubHome`…）被拒一次，
> 就被按 1h→2h→4h→8h→24h 冻结，例如 `AntForest/collectEnergy` 一次被屏蔽 **8 小时 48 分**。
> 这类信号等几分钟就恢复，按小时屏蔽等于把当天任务直接停掉。
> 现在阶梯是 5→10→20→40→60 分钟，仍对反复命中的小项逐级拉长，但不会停摆整日。
> 服务端**明确写了天数**的惩罚（「请 N 天后再试」）依旧按天屏蔽，不受此影响。

## 循环继续

某个大项被风控屏蔽后，下一个执行轮次不会再从第一个大项开始跑，
而是直接从**它之后**的大项起跑，把确定被拒的模块排到最后：

- 命中一次就推进一次，下一个被拒的大项再往后推，如此往复；
- 合种 / 古树 / 保护地（wave 4）和手动任务（wave 5）固定留在最后，
  不参与旋转——它们共用森林能量或依赖人工交互，提前会改变业务结果；
- 屏蔽窗口到期后游标自动清空，回到默认波次顺序；
- 面板顶部会出现「循环继续已启用」，标注当前游标指向哪个大项。

## 设备卡片

页面顶部的切换卡片直接摊开状态文件里的身份与调度信息，不点开设备也能横向对比所有设备：

```
Xiaomi 6 (MI 6)                                    2 分钟前  限1
v0.3.0-debug (lx202612071546)
status/lxself-status-2088032095500569.json
工作流 允许          会话 436
上次执行 2026/12/07 15:56:35
下次执行 2026/12/07 16:59:35
```

点卡片切换到该设备的明细视图，再点一次已选中的卡片取消选中、回到全部设备视图；
一台设备都没有时卡片区域自动隐藏。

同设备有多个状态文件时，卡片取其中最新的一份展示，并在标题右侧标注文件数；
同设备挂了多个账号时，标题会追加账号以区分。

| 位置 | 字段 |
| --- | --- |
| 标题 | 设备目录中文名 + `model`（机型代码，如 `MI 6`），两者相同则不重复 |
| 标题右侧 | `updatedAt` 相对当前时间（悬停见完整时间，每 30 秒自增）与状态徽章 |
| 版本行 | `appVersion` + `buildTag` |
| 文件行 | 状态文件相对路径（从 `status/` 段开始） |
| 工作流 | `account.workflowAllowed`（缺失表示尚未判定，显示 `—`） |
| 会话 | `account.sessionEpoch` |
| 上次执行 | `mainTask.lastExecAtMs` |
| 下次执行 | `mainTask.nextExecutionAtMs` |

这些字段都会在导出数据中提供，面板只负责展示；设备离线时时间会停在最后一次导出的值上。
设备面板内部不再重复这块信息，只保留执行明细。

## 业务指标

设备面板最上方按**功能**分行展示业务数据，一行一个功能，同一功能的余额与当日数据挨在一起：

```
森林      当前能量 334079g   今日获得 0g   今日被收 0g   今日收取 0g   今日帮助 0次   今日浇水 0g
农场      肥料余额 1011336   今日获得 0    今日施肥 0次
庄园家庭  总亲密度 3709      今日亲密度 0
会员      会员积分 4799      商家积分 0
芝麻信用  芝麻粒 294299
金豆      金豆 1
网商银行  福利金 70193
运动      今日步数 0步       已捐步数 0步
```

数据源是 `lxself.metrics`（`MetricStore.exportGroups`）里的 `分组.名称` 扁平键。
状态文件里的分组只代表写入位置，与业务大项并不一一对应——肥料余额和家庭亲密度都写在
`farm` 下——所以面板用 `METRIC_GROUPS` 按功能重新归组；没有登记的键会自动落到
「其他指标」这一行，后端新增指标时面板不会漏掉。

`MetricStore.Keys` 里有几个键（今日收取/帮助/浇水、今日施肥/摇钱树施肥）还没有写入方，
数值只出现在旧版 `metrics` 块里。面板读取时按 `LEGACY_METRIC_FALLBACKS` 兜底补齐：
`lxself.metrics` 有新值时用新值，缺失时才取 `metrics.forest` / `metrics.orchard`。

指标块与「任务轮摘要」**左右并排**（`.top-row` 两栏栅格），两块都是纵向堆叠的长卡，
横排可省掉约一半纵向高度。窗口窄于 1080px 时自动退回上下排列；
其中一块没有内容时不套两栏容器，避免留下半宽空位。

改指标文案或分组只动 `METRIC_LABELS` / `METRIC_GROUPS` 两张表即可。

## 任务轮摘要

与业务指标左右并排，展示最近 10 次执行的统计，把日志原文的多行合成一行：

```
07日 16:09:35.82 [CoroutineTaskRunner]: 总耗时: 779893ms
07日 16:09:35.82 [CoroutineTaskRunner]: 成功: 15 | 失败: 1 | 跳过: 0 | 中断: 1 | 待续接: 0
07日 16:09:35.82 [CoroutineTaskRunner]: 平均耗时: 48539ms
07日 16:09:35.82 [CoroutineTaskRunner]: 下次: 07日16:59:35
```

展示为：

```
07日 16:09:35.82 [任务轮]: 成功: 15 | 失败: 1 | 跳过: 0 | 中断: 1 | 待续接: 0 | 耗时: 779893ms(48539ms) | 下次: 07日16:59:35
```

数据源是状态文件里的 `runSummaryLines`：后端从 **`summary.log`** 读取最近 120 行，
只保留最后 10 轮的 `总耗时` 起点之后的内容。

> **与「本轮执行进度」是同一份数字**：`summary.log` 的统计行直接读
> `StatusExport.currentRunCounters()`，也就是面板进度卡用的 `lastRun.counters`。
> 之前 `TaskRunner` 另有一套 `AtomicInteger`，取消 / 批量跳过等路径只加在其中一边，
> 同一轮会出现「进度卡 成功 6 / 失败 5」而「摘要里 中断 1」对不上的情况
> （小米 8 实测：`蚂蚁庄园-R1 (Job was cancelled)` 只累加到了 `summary.log` 一侧）。
> 现在两处口径统一：按**执行次数**累加（多轮模式下同一任务跑多次计多次），
> 还没启动就被跳过、以及取消/异常打断的任务也会落进 `lastRun.tasks` 与计数里。
> 因此摘要里最新一行的「成功/失败」应当与进度卡完全一致；如仍不一致，说明设备
> 上的 APK 还是旧版（`summary.log` 由旧代码写入）。

> 不要改用 `recordLogTail`（record.log 最后 100 行）来算轮次：那里每轮统计只占 4 行，
> 其余全是森林/庄园等业务日志，100 行通常只装得下 1 轮。
> 老版本状态文件没有 `runSummaryLines`，此时面板仍回退到 `recordLogTail`，能解析几轮显示几轮。

- 以 `总耗时:` 行作为一次执行的起点，只合并同一时间戳、同一日志标签的后续行。
- 失败 / 中断 / 待续接不为 0 时数字标红，方便一眼看出问题轮次。
- **按时间顺序排列，最新的在最下面**（与 record.log 的滚动方向一致）。
- 分身/旧版 APK 不导出 `runSummaryLines`，`record.log` 里也没有统计行时，
  面板会明确提示「该状态文件未上报任务轮统计」，而不是整块消失。

`record.log 最近 100 行` 直接展开在设备面板底部（后端每 60 秒读取一次尾部），
排查“为什么某个小项没跑”时先看这里。

## 未登录状态文件

`account.id` 与 `account.maskName` 都为空的 `lxself-status-*.json`（账号会话丢失时的空壳，
文件名通常退回 instanceId，如 `lxself-status-b63e1689e7cc.json`）不会展示，
工具栏会显示「跳过 N 个未登录」。目录扫描、文件夹上传、手动选文件与缓存恢复走的是同一套过滤。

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

### 渲染校验

想核对某几个真实状态文件会渲染成什么样（不打开浏览器）：

```powershell
python verify-render.py <同步根>\DownloadAndroid_mpXiaomi6_dOIrTr40\sesame-AG\status\lxself-status-*.json
```

输出会列出设备卡片、任务轮摘要条数与时间顺序，以及被跳过的未登录文件数。
需要本机 `node`（仅用于在沙箱里跑面板脚本，不联网）。

---

# 配置编辑器

`sesame-config-editor.html` 把 APP 设置页搬到电脑上：

- **APP 内改的是内部配置**：`config/<账号>/lxself-config.json`；
- **这里改的是外部配置**：`Download/sesame-AG/status/lxself-config-<账号>.json`。

两者由 `ExternalConfigWatcher` 双向镜像：外部文件一改，APP 每 15 秒比对内容哈希，
发现变化就覆盖内部配置并重载工作流。所以在这里点「保存到文件」等价于在 APP 里点保存。

## 打开方式

和面板共用同一个本地服务（`启动面板.vbs` / `serve.py`），访问：

```
http://127.0.0.1:8730/sesame-config-editor.html
```

走 XAMPP 时是 <http://localhost/sesame/sesame-config-editor.html>。

> **要用 http 打开，不要双击 HTML。** 写回文件依赖 `showOpenFilePicker` /
> `showDirectoryPicker` 拿到的可写句柄，`file://` 下这两个 API 不可用，
> 「保存到文件」会被禁用，只能改用「另存副本」再手工覆盖。

两种载入方式：

| 按钮 | 行为 |
| --- | --- |
| 打开配置文件 | 用 `showOpenFilePicker` 选一个或多个 `lxself-config-*.json`，拿到**可写句柄** |
| 打开同步目录 | 选 Syncthing 根目录，自动列出所有 `<设备>/sesame-AG/status/lxself-config-*.json` |

两种方式都拿可写句柄，改完点「保存到文件」**直接覆盖原文件**。

### 「保存到文件」和「另存副本」

| 情况 | 保存到文件 | 另存副本 |
| --- | --- | --- |
| 用上面两个按钮打开 | 可用，写回原文件 | 可用 |
| `file://` 双击打开，或浏览器不支持句柄 API | **禁用**，并提示改用另存副本 | 可用 |

早期版本在拿不到写权限时会静默退化成下载，表现为「两个按钮都是下载」。
现在不会了：没有句柄时「保存到文件」直接禁用，状态栏注明「无写入权限，请重新『打开配置文件』或另存副本」，
需要落盘就用「另存副本」。

> 若浏览器把句柄授权降级（长时间闲置后常见），点保存会当场重新请求写入权限；
> 被拒绝时会明确报错，不会偷偷改成下载。

`verify-save-path.py` 覆盖这四条路径（可写 / 只读 / 无句柄 / 另存副本）。

## 和 APP 设置页的对应关系

字段的中文名、类型、选项、上下限、说明都来自 Kotlin 声明，不是猜的：

- 开关 → 同样的绿色 Switch；
- `CHOICE` → 下拉框并显示 `(序号)`，与 APP 存的整数值一一对应；
- `asSwitch` 的 `CHOICE`（如「6秒拼手速 | 开启」）→ 同样渲染成开关；
- `MULTIPLY_INTEGER` → 显示用户填的值，旁边标注 `×60000`，保存时自动乘回去；
- 时间点 → 时:分(秒) 三个输入框 + 关闭开关，`2400` 按「当日截止」处理；
- 时间列表 → 文本框，格式 `0700,1200` / `0700-0730` / `!2300-2359`，`-1` 表示关闭；
- 好友选择 / 兑换列表 → 「编辑」弹窗直接改 JSON 结构。

左侧导航按 `ModelGroup` 分组，顺序与 APP 设置页一致。改动过的行左边有橙色竖条，
顶部显示「已修改 N 项」。

## 保存安全性

写回时只改 `modelFieldsMap[<模型>][<字段>].value`，其余内容原样保留：

- APP 新增的字段、本页没见过的字段都**不会丢**；
- `minLimit` / `maxLimit` / `multiple` / `empty` 这些序列化附带信息保持原样；
- 输出格式与 APP 完全一致（2 空格缩进、` : ` 分隔、数组内联、无末尾换行）。

这一点有脚本守住，不做任何修改地读入再写出，5 个真实配置**逐字节一致**：

```powershell
python verify-config-editor.py        # 渲染 + 只改目标字段
```

## 改了字段之后

字段的元数据是静态生成的（网页读不了 Kotlin），所以在 APP 里增删字段后要重新生成：

```powershell
python make_config_schema.py
```

它会把 `config-schema.json` 写好，并**内嵌进** `sesame-config-editor.html`
（页面因此保持单文件、可离线打开）。解析不到的字段不会消失——页面会用字段代码兜底渲染，
仍然可以编辑，只是没有中文名和专用控件。

> schema 没登记不等于不能用。`riskSuspendedItems` 这类已从 APP 移除的历史字段仍会显示，
> 只是标一个「未登记」徽章，方便你发现并清理。

## 改错了怎么办

- **撤销修改**：恢复到本次打开时的内容（不读盘、不写盘）；
- **恢复本模块默认**：把当前模块所有字段写回源码默认值，仍需点保存才落盘；
- 关页面时如果有未保存的修改，浏览器会拦一次。

真正写坏文件也有后路：状态文件与配置都按天留了备份，见
[`docs/ITEMS.md`](../docs/ITEMS.md)。最稳的做法是先「另存副本」留一份再改。


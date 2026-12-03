# Sesame-AG 掉线看护（自动任务 App）

支付宝/Sesame-AG 被系统清理后，模块自己排的 AlarmManager 闹钟会被一起取消，之后无法自救。
这套配置用「自动任务」(top.xjunz.tasker) 每分钟做一次外部看护。

## 当前部署

| 设备 | 用户 | TAG | 账号 | 任务名 | 任务文件 |
|---|---|---|---|---|---|
| 10.31.30.80 | 0 | `6098` | 2088502346366106 | 支-掉线看护-6098 | `19fdbb61.xtsk` |
| 10.31.30.11 | 0 | `7201` | 2088032696380290 | 支-掉线看护-7201 | `9af3d9e1.xtsk` |
| 10.31.30.8  | 0 | `7914` | 2088742525059793 | 支-掉线看护-7914 | `f5a267d1.xtsk` |
| 10.31.30.6  | 0 | `3070` | 2088032095500569 | 支-掉线看护-3070 | `31d2d491.xtsk` |
| 10.31.30.6  | 999（分身） | `3787` | 2088152010370843 | 支-掉线看护-3787 | `b230c511.xtsk` |

脚本统一在 `/storage/emulated/0/Download/sesame-AG/checkAlive-Task.sh`。

> 注意：`.6` 上主用户与分身各跑一份实例，两个实例都把状态文件写到主用户的
> `Download/sesame-AG/status/` 下，靠文件名里的账号区分。所以脚本必须按 `USER_ID`
> 判断进程、按 `ACCOUNT_ID` 找心跳文件，不能只按包名判断（`pidof` 会同时返回两个用户的 PID）。

## 文件

| 文件 | 用途 |
|---|---|
| `checkAlive-Task.sh` | 看护脚本 |
| `tasks/<TAG>.xtsk` | 每台设备/AutoTask 用户一份的常驻任务 |

## 安装

```sh
adb push checkAlive-Task.sh /storage/emulated/0/Download/sesame-AG/
adb shell chmod 755 /storage/emulated/0/Download/sesame-AG/checkAlive-Task.sh
```

任务文件放进 `files/xtsk/`，文件名 = `md5(<taskId> + "xjunz")` 前 7 位 + `1`（`1`=启用、`0`=停用）：

```sh
adb push tasks/7201.xtsk /data/local/tmp/wd.xtsk
adb shell su -c 'cp /data/local/tmp/wd.xtsk /data/data/top.xjunz.tasker/files/xtsk/9af3d9e1.xtsk'
adb shell su -c 'chown $(stat -c "%u:%g" /data/data/top.xjunz.tasker) /data/data/top.xjunz.tasker/files/xtsk/9af3d9e1.xtsk'
adb shell am force-stop top.xjunz.tasker
adb shell am start -n top.xjunz.tasker/.ui.main.MainActivity
```

改过 `tid` 就必须同时改文件名，否则应用认不出来。

**校验和限制**：原厂 AutoTask 会校验 `m.s`，外部生成的任务会被改名成 `.brk` 丢弃。
本仓库 `dist/` 里的 r59 构建已关闭该校验（`docs/09-checksum-gate.md`），
五台实例都必须使用这个构建。

**任务同步**：原厂还有一个“新任务必须重启服务才生效”的 bug，本仓库 r59 构建已修
（`docs/10-task-sync.md`）。装完后若服务尚未启动，打开一次 App 主界面即可。

## 判定逻辑

| 输出 | 含义 | 动作 |
|---|---|---|
| `needStart:ok` | 该用户支付宝进程不存在 | 已由脚本拉起 |
| `restart:ok` | 进程在，但状态心跳 > 40 分钟没更新 | 已由脚本重启 |
| `alive` | 健康 | 无 |
| `throttled` / `skip:foreground` | 退避中 / 用户正在用支付宝 | 无 |

心跳来源是 `Download/sesame-AG/status/status-<账号>.json` 的写入时间：任务运行中 15 秒一次，
空闲时 5 分钟一次。40 分钟没更新基本可以断定 hook 卡死或进程僵死。

拉起后 10 分钟内不重复拉起，连续失败翻倍退避到 60 分钟，避免真·风控/断网时刷电量。
时间变化事件按秒触发，脚本内部再按 45 秒去重，实际每分钟只执行一次。

## 观察

```sh
adb shell tail -f /sdcard/Download/sesame-AG/checkAlive_log-<TAG>.txt
adb shell cat /sdcard/Download/sesame-AG/.alive-<TAG>/state   # "<上次动作时间戳> <连续次数>"
adb shell cat /sdcard/Download/sesame-AG/.alive-<TAG>/last_run
```

## 换设备

复制一份任务，改三处：脚本参数（TAG / USER_ID / ACCOUNT_ID）、任务标题、以及 `tid` + 文件名。
账号 ID 可从模块存储读取：

```sh
adb shell su -c 'cat /data/user/<USER_ID>/io.github.aoguai.sesameag/no_backup/store/config/account-slots.json'
```

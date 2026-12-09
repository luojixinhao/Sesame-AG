# 用 XAMPP 托管面板（可选）

面板本身不依赖 XAMPP：双击 `启动面板.vbs` 就能用。这一节适用于
**复用已在开机自启的 Apache**、不想再单独开后台进程的情况。

> **状态：配置已写好，等你重启 Apache 生效。**
> 重启后访问 <http://localhost/sesame/sesame-status-dashboard.html>

## 你这台机器的实际情况（已实测）

| 项目 | 值 |
| --- | --- |
| XAMPP 路径 | `D:\__DevEnv\xampp_8.5.12` |
| 服务名 | `Apache2.4`，启动类型 **自动** |
| 监听 | `0.0.0.0:80`、`0.0.0.0:443` |
| 版本 | Apache/2.4.65 (Win64) + PHP 8.5.12 |
| `DocumentRoot` | `D:/__DevEnv/xampp_8.5.12/htdocs` |
| 已启用模块 | `alias`、`authz_core`、`authz_host`、`headers`、`mime`、`dir` 等 |
| 现有 vhost | `seabirdhuizhou.com`、`lvtouch.com`（在 `httpd-vhosts.conf`） |
| 配置目录 | 可写（普通权限即可改配置） |
| 当前 shell | **非管理员**，改配置可以，重启服务不行 |

## 结论：可行，用 Alias

`http://localhost` 属于浏览器认定的**安全上下文**，`showDirectoryPicker` 与
IndexedDB 持久化目录句柄都能正常工作，放在 Apache 下与用 `serve.py` 等价。

不需要动 vhost，也不需要给 `localhost` 加兜底站点——`Alias` 是服务器级指令，
在两个 `VirtualHost *:80` 里同样生效。

### 实测验证

先用临时实例验证过两件事：

1. Alias 单独可用（端口 8099）：

   ```
   /sesame/sesame-status-dashboard.html  -> 200  70665B  text/html
   /sesame/verify-preview.html           -> 200  146412B text/html
   ```

2. **在复刻你现有两个 `VirtualHost *:80` 的前提下，Alias 仍然生效**
   （端口 8097，两个 vhost 都没有 localhost 兜底）：

   ```
   localhost 访问面板          -> 200 70665B  Sesame=True
   localhost 访问 /sesame/     -> 200 70665B  Sesame=True
   127.0.0.1 访问面板          -> 200 146412B Sesame=True
   ```

所以不需要改 vhost，也不必给 `localhost` 加兜底站点。

## 已完成的改动

### 1. 新增 `conf/extra/httpd-sesame.conf`

```apache
Alias /sesame "E:/__Work/Website/WorkSpace/ME/Github/luojixinhao.Sesame-AG.lxSelf/dashboard"
<Directory "E:/__Work/Website/WorkSpace/ME/Github/luojixinhao.Sesame-AG.lxSelf/dashboard">
    Options Indexes FollowSymLinks
    AllowOverride None
    Require local
    DirectoryIndex sesame-status-dashboard.html
</Directory>
```

- `Require local`：只允许本机访问，不会暴露到局域网。
- `DirectoryIndex`：让 `http://localhost/sesame/` 直接进面板（实测 200）。

### 2. `httpd.conf` 末尾追加一行

```apache
Include conf/extra/httpd-sesame.conf
```

`httpd.conf` 从 566 行变为 569 行，原有内容未改动。

### 3. 已备份

```
D:\__DevEnv\xampp_8.5.12\apache\conf\httpd.conf.bak-sesame-20261207-153703
D:\__DevEnv\xampp_8.5.12\apache\conf\extra\httpd-vhosts.conf.bak-sesame-20261207-153703
```

`httpd-vhosts.conf` 本次**没有修改**，备份只是保险。

### 4. 语法校验通过

```
D:\__DevEnv\xampp_8.5.12\apache\bin\httpd.exe -t
Syntax OK
```

并用真实 `httpd.conf`（改端口到 8096）起过实例，三条地址均为 200，
确认重启后即可生效。

## 你要做的：重启 Apache（需要管理员）

用 **XAMPP Control Panel → Apache → Stop / Start** 最简单，或者以管理员身份执行：

```bat
net stop Apache2.4 && net start Apache2.4
```

（当前 shell 不是管理员，所以这一步留给你。）

重启后打开 <http://localhost/sesame/sesame-status-dashboard.html>。

## 会发现的一件事：第一次仍要选一次目录

IndexedDB 按 **origin** 隔离，而 origin 是「协议 + 主机 + 端口」：

| 打开方式 | origin |
| --- | --- |
| 双击启动器 | `http://127.0.0.1:8730` |
| 走 Apache | `http://localhost` |

两者不共享存储，所以第一次从 Apache 打开时需要重新选一次同步根目录。
**之后就一直记住了**，刷新浏览器也不用再选。这是浏览器安全模型决定的，
无法通过配置绕过。

## 与 `启动面板.vbs` 的关系

改用 Apache 之后就不需要 `启动面板.vbs` / `serve.py` 了——Apache 已在后台常驻。

页面里的保活 ping 请求的是 `/__sesame/ping`，Apache 下没有这个端点，
`keepServerAlive()` 里 fetch 失败是静默忽略的，不影响任何功能。

## 撤销方式

想回到只用启动器的状态：

1. 删除 `D:\__DevEnv\xampp_8.5.12\apache\conf\extra\httpd-sesame.conf`
2. 删除 `httpd.conf` 末尾这两行：

   ```apache
   # Sesame-AG 面板（本机专用；如需撤销，删除本行与 conf/extra/httpd-sesame.conf）
   Include conf/extra/httpd-sesame.conf
   ```

3. 重启 Apache。

或者直接用备份覆盖回原样：

```bat
copy /y "D:\__DevEnv\xampp_8.5.12\apache\conf\httpd.conf.bak-sesame-20261207-153703" ^
        "D:\__DevEnv\xampp_8.5.12\apache\conf\httpd.conf"
```

## 安全提醒

- `Require local` 必须保留——面板会读取同步目录中的账号与运行状态，属个人数据。
- 如果以后配置了端口转发、内网穿透或对外映射，先确认 `/sesame` 被排除在外。
- 别把面板放进 `htdocs`：那两个 vhost 会把 `localhost` 的请求交给
  `seabirdhuizhou.com`，放进去本来就访问不到，也容易误以为配置失败。

## 如果决定不折腾

保持现状即可：双击 `启动面板.vbs`，用完关掉浏览器标签页，后台服务空闲 10 分钟后
自动退出，与 XAMPP 完全互不影响。

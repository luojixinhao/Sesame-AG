"""启动面板的本地 HTTP 服务（后台常驻、空闲自动退出）。

为什么需要本地服务：
浏览器只允许在「安全上下文且不是 file://」的页面里调用 `showDirectoryPicker`，
并用 IndexedDB 记住目录句柄。直接双击 HTML 用 file:// 打开时这两项都不可用，
面板就会退回“每次都要重新选目录、刷新后自动刷新失效”。

日常使用：双击同目录的 `启动面板.vbs`（无窗口、自动开浏览器）。
手动使用：
    python serve.py                      # http://127.0.0.1:8730
    python serve.py --port 9000          # 换端口（已记住的目录授权会丢失）
    python serve.py --idle-timeout 0     # 不自动退出
"""

import argparse
import json
import pathlib
import sys
import tempfile
import threading
import time
import urllib.request
import webbrowser
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer

BASE = pathlib.Path(__file__).resolve().parent
PAGE = "sesame-status-dashboard.html"

# 端口必须固定：IndexedDB 按 origin（含端口）隔离，换端口就等于换了一份存储，
# 之前记住的目录句柄会找不到。
DEFAULT_PORT = 8730
PING_PATH = "/__sesame/ping"
APP_MARKER = "sesame-ag-dashboard"
# 页面开着时每 20 秒 ping 一次保活；关掉标签页后这么久没请求就退出。
DEFAULT_IDLE_TIMEOUT = 600.0
LOG_PATH = pathlib.Path(tempfile.gettempdir()) / "sesame-dashboard-serve.log"


def log(message: str) -> None:
    """pythonw 没有控制台，写一份日志便于排查启动失败。"""
    line = f"{time.strftime('%Y-%m-%d %H:%M:%S')} {message}"
    try:
        with LOG_PATH.open("a", encoding="utf-8") as handle:
            handle.write(line + "\n")
    except OSError:
        pass
    if sys.stdout is not None:
        print(line)


def touch(server) -> None:
    server.last_activity = time.monotonic()


class Handler(SimpleHTTPRequestHandler):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, directory=str(BASE), **kwargs)

    def log_message(self, fmt, *args):
        # 面板每 15 秒读一次目录，默认日志会刷屏。
        pass

    def end_headers(self):
        # 本地工具：禁止缓存，改完 HTML 刷新就能看到。
        self.send_header("Cache-Control", "no-store")
        super().end_headers()

    def do_GET(self):
        if self.path.split("?", 1)[0] == PING_PATH:
            body = json.dumps({"app": APP_MARKER}).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            # 保活请求也算活动，页面开着服务就一直活着。
            touch(self.server)
            return
        touch(self.server)
        super().do_GET()

    def do_HEAD(self):
        touch(self.server)
        super().do_HEAD()


def running_instance(port: int) -> bool:
    """端口上是否已经有本面板的服务在跑（用于重复双击时直接复用）。"""
    try:
        with urllib.request.urlopen(f"http://127.0.0.1:{port}{PING_PATH}", timeout=1.5) as response:
            return json.loads(response.read().decode("utf-8")).get("app") == APP_MARKER
    except Exception:
        return False


def start_idle_watchdog(server: ThreadingHTTPServer, timeout: float) -> None:
    if timeout <= 0:
        return

    def loop() -> None:
        while True:
            time.sleep(min(30.0, max(1.0, timeout)))
            idle = time.monotonic() - getattr(server, "last_activity", time.monotonic())
            if idle >= timeout:
                log(f"空闲 {int(idle)} 秒，自动退出")
                server.shutdown()
                return

    threading.Thread(target=loop, name="idle-watchdog", daemon=True).start()


def main() -> int:
    parser = argparse.ArgumentParser(description="Sesame-AG 面板本地服务")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT)
    parser.add_argument(
        "--idle-timeout",
        type=float,
        default=DEFAULT_IDLE_TIMEOUT,
        help="无请求多少秒后退出；0 表示不退出",
    )
    parser.add_argument("--open", action="store_true", help="启动后打开浏览器")
    args = parser.parse_args()

    url = f"http://127.0.0.1:{args.port}/{PAGE}"

    if running_instance(args.port):
        # 面板已经开着（例如用户连点了两次启动器），不重复起服务。
        log(f"服务已在运行：{url}")
        if args.open:
            webbrowser.open(url)
        return 0

    try:
        server = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
    except OSError as error:
        log(f"端口 {args.port} 无法监听（可能被其它程序占用）：{error}")
        return 1

    server.daemon_threads = True
    touch(server)
    start_idle_watchdog(server, args.idle_timeout)
    log(f"面板地址：{url}")

    if args.open:
        # 绑定成功后再开浏览器，避免页面先于服务加载导致“无法访问”。
        threading.Timer(0.3, lambda: webbrowser.open(url)).start()

    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
        log("服务已停止")
    return 0


if __name__ == "__main__":
    sys.exit(main())

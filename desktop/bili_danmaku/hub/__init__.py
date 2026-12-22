"""Local-only application host for the phone library and desktop workspaces."""
from http.cookies import SimpleCookie
from http.server import BaseHTTPRequestHandler
from io import BytesIO
import json
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import sys
import threading
import time
from urllib.parse import parse_qs, urlsplit
import webbrowser

from ..relay import DirectHTTPServer, Pairing, addresses, destination, qr_image, friendly_error
from .clip import Workbench
from .transfers import DownloadQueue, downloaded

STATIC = Path(__file__).parent / "static"
TOOL = Path(__file__).resolve().parents[2] / "burn_tool.py"
OPENABLE = {".json", ".xml", ".flv", ".mp4", ".mkv", ".mov", ".ts"}
ASSETS = {"/clip.js": ("clip.js", "text/javascript; charset=utf-8"),
          "/": ("index.html", "text/html; charset=utf-8"),
          "/recorder.js": ("recorder.js", "text/javascript; charset=utf-8"),
          "/app.js": ("app.js", "text/javascript; charset=utf-8"),
          "/style.css": ("style.css", "text/css; charset=utf-8")}


def pick(mode, folder):
    # Run Tk on a short-lived main thread, isolated from server and transfer threads.
    exe = Path(sys.executable)
    if exe.name.lower() == "pythonw.exe":
        exe = exe.with_name("python.exe")
    proc = subprocess.run([exe, TOOL, "--hub-picker", mode, "--input", str(folder)],
                          stdout=subprocess.PIPE, check=True, encoding="utf-8",
                          creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    return proc.stdout.strip()


def picker(mode, folder):
    import tkinter as tk
    from tkinter import filedialog
    root = tk.Tk()
    root.withdraw()
    root.attributes("-topmost", True)
    try:
        if mode == "dir":
            result = filedialog.askdirectory(parent=root, initialdir=folder, title="选择保存目录")
        else:
            result = filedialog.askopenfilename(parent=root, initialdir=folder, title="选择场次、弹幕或视频",
                filetypes=[("录播素材", "*.json *.xml *.mp4 *.flv *.mkv *.mov *.ts")])
        print(result or "")
    finally:
        root.destroy()


def open_tk(path):
    if not path.is_file() or path.suffix.lower() not in OPENABLE:
        raise ValueError("请选择有效的场次、弹幕或视频")
    subprocess.Popen([sys.executable, TOOL, "--tk", "--input", str(path)], cwd=TOOL.parent)


class Hub:
    def __init__(self, folder=None, initial=None, config_path=None):
        self._recording = None
        self.clip = Workbench(self)
        self.config_path = config_path
        self.folder = Path(folder or Path.home() / "Videos" / "口袋切片机").resolve()
        self.initial = Path(initial).resolve() if initial else None
        self.queue = DownloadQueue()
        self.pair = None
        self.phone = None
        self.items = {}
        self.lock = threading.RLock()
        self.thumbnails = threading.BoundedSemaphore(2)
        self.recent = {}
        self.picking = threading.Lock()
        self.ips = []
        self.detail = {}
        self.checked = 0

    @property
    def recording(self):
        with self.lock:
            if self._recording is None:
                from .recording import Recording
                self._recording = Recording(self, self.config_path)
            return self._recording

    def close(self):
        self.clip.cancel.set()
        self.disconnect()
        if self._recording:
            self._recording.engine.close()

    def pair_on(self, ip=None):
        with self.lock:
            if self.phone or (self.pair and self.pair.client):
                raise ValueError("请先断开当前连接")
            self.ips = addresses()
            if ip and ip not in self.ips:
                raise ValueError("请选择可用的局域网网卡")
            if self.pair:
                self.pair.close()
                # A handshake can win the race with a refresh.
                if self.pair.client:
                    raise ValueError("请先断开当前连接")
            self.pair = Pairing(ip or self.ips[0]) if self.ips else None

    def disconnect(self):
        with self.lock:
            with self.queue.lock:
                if self.queue.busy:
                    self.queue.control("cancel")
            if self.pair:
                self.pair.close()
            phone = self.phone or (self.pair and self.pair.client)
            self.phone = self.pair = None
            self.items = {}
            self.checked = 0
            self.detail = {}
        if phone:
            phone.disconnect()

    def status(self):
        with self.lock:
            if not self.phone and self.pair and self.pair.client:
                self.phone = self.pair.client
            info = dict(folder=str(self.folder), initial=self.initial.name if self.initial else "")
            if not self.phone:
                pair = self.pair
                valid = pair and not pair.closed.is_set()
                return dict(info, connected=False, ips=self.ips, ip=pair.address.split(":")[0] if valid else "",
                            code=pair.code if valid else "", address=pair.address if valid else "")
            phone = self.phone
        if time.monotonic() - self.checked > 5 or not self.detail:
            try:
                detail = phone.status()
            except Exception:
                if self.phone is phone:
                    self.disconnect()
                    self.pair_on()
                raise ValueError("手机连接已断开，请重新扫码")
            with self.lock:
                if phone is self.phone:
                    self.detail, self.checked = detail, time.monotonic()
        return dict(info, connected=True, status=self.detail)

    def library(self):
        phone = self.phone
        if not phone:
            raise ValueError("请先连接手机")
        files = phone.manifest()
        with self.lock:
            if phone is not self.phone:
                raise ValueError("连接已断开")
            self.items = {f["id"]: f for f in files}
            return [dict(f, downloaded=downloaded(self.folder, f)) for f in files]

    def local_files(self):
        paths = {}
        if self.initial:
            paths["input"] = self.initial
        for directory in self.folder.glob("录播_*"):
            if directory.is_symlink() or directory.resolve().parent != self.folder or not directory.is_dir():
                continue
            for p in directory.iterdir():
                if p.suffix.lower() in OPENABLE and p.is_file() and not p.is_symlink():
                    paths[str(len(paths))] = p
        self.recent = paths
        return [dict(key=k, name=p.name, session=p.parent.name, modified=p.stat().st_mtime)
                for k, p in paths.items() if p.is_file()]

    def post(self, path, data):
        if path.startswith("/api/recorder/") or path in ("/api/sync/start", "/api/phone/handoff"):
            return self.recording.post(path, data)
        if path == "/api/phone/pair":
            self.pair_on(data.get("ip"))
        elif path == "/api/phone/disconnect":
            self.disconnect()
            self.pair_on()
        elif path == "/api/transfer/start":
            with self.lock:
                ids = set(data["ids"])
                if not self.phone or not ids.issubset(self.items):
                    raise ValueError("素材已变化，请刷新")
                files = [f for key, f in self.items.items() if key in ids]
                self.queue.start(self.phone, self.folder, files, bool(data.get("edit")))
        elif path in ("/api/transfer/pause", "/api/transfer/resume", "/api/transfer/cancel"):
            self.queue.control(path.rsplit("/", 1)[1])
        elif path == "/api/system/open-dir":
            self.folder.mkdir(exist_ok=True, parents=True)
            os.startfile(self.folder)
        elif path == "/api/system/pick-dir":
            with self.picking:
                if self.queue.busy:
                    raise ValueError("传输中无法更改保存目录")
                selected = pick("dir", self.folder)
                with self.lock:
                    if selected and not self.queue.busy:
                        self.folder = Path(selected).resolve()
                        self.recent.clear()
            return dict(folder=str(self.folder))
        elif path == "/api/clip/open-tk":
            if data.get("current") and self.clip.current:
                target = self.clip.current.path
            elif "id" in data:
                item = self.items[data["id"]]
                if not downloaded(self.folder, item):
                    raise ValueError("请先下载该素材")
                target, _ = destination(self.folder, item)
            elif "key" in data:
                target = self.recent[data["key"]]
            else:
                with self.picking:
                    selected = pick("file", self.folder)
                if not selected:
                    return dict(opened=False)
                target = Path(selected)
            open_tk(target)
            return dict(opened=True)
        elif path.startswith("/api/clip/"):
            return self.clip.post(path.removeprefix("/api/clip/"), data)
        else:
            return None
        return dict(ok=True)


class HubServer(DirectHTTPServer):
    def __init__(self, hub):
        super().__init__(("127.0.0.1", 0), Handler)
        self.hub = hub
        self.token = secrets.token_hex(32)
        self.origin = f"http://127.0.0.1:{self.server_port}"
        self.url = self.origin + "/?token=" + self.token
        self.last = time.monotonic()
        self.cookie = "hub_" + str(self.server_port)


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass  # Never log launch URLs.

    def setup(self):
        super().setup()
        self.connection.settimeout(10)

    def send(self, code, payload=b"", mime="application/json", headers=None):
        if not isinstance(payload, bytes):
            payload = json.dumps(payload, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", mime)
        self.send_header("Content-Length", str(len(payload)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Content-Security-Policy", "default-src 'self'; img-src 'self' https://*.hdslb.com https://*.biliimg.com; frame-ancestors 'none'; object-src 'none'; base-uri 'none'")
        for key, value in (headers or {}).items():
            self.send_header(key, value)
        self.end_headers()
        if payload:
            self.wfile.write(payload)

    def forbidden(self):
        self.send(403)
        # A close with unread POST data can reset the connection on Windows,
        # discarding the 403. Drain bounded input only, without parsing it.
        if self.command == "POST":
            try:
                size = int(self.headers.get("Content-Length", 0))
                if 0 < size <= 1024 * 1024:
                    self.connection.settimeout(.25)
                    self.rfile.read(size)
            except (OSError, ValueError):
                pass

    def do_GET(self):
        srv = self.server
        hub = srv.hub
        uri = urlsplit(self.path)
        path = uri.path
        valid = lambda v: v.isascii() and secrets.compare_digest(srv.token, v)
        if (self.headers.get("Host") != srv.origin[7:] or self.headers.get("Origin", srv.origin) != srv.origin
                or self.headers.get("Sec-Fetch-Site") in ("cross-site", "same-site")):
            return self.forbidden()
        if self.command == "GET" and path in ("/favicon.ico", "/icon.png"):
            ico = TOOL.parent / "pocket_clipper.ico"
            if not ico.is_file():
                return self.send(404)
            if path == "/favicon.ico":
                return self.send(200, ico.read_bytes(), "image/x-icon")
            from PIL import Image
            buf = BytesIO()
            with Image.open(ico) as img:
                img.convert("RGBA").save(buf, "PNG")
            return self.send(200, buf.getvalue(), "image/png")
        if self.command == "GET" and path == "/" and valid(parse_qs(uri.query).get("token", [""])[0]):
            return self.send(303, headers={"Location": "/", "Set-Cookie":
                f"{srv.cookie}={srv.token}; Path=/; HttpOnly; SameSite=Strict"})
        cookies = SimpleCookie(self.headers.get("Cookie", ""))
        if not (valid(self.headers.get("X-Hub-Token", "")) or
                srv.cookie in cookies and valid(cookies[srv.cookie].value)):
            return self.forbidden()
        srv.last = time.monotonic()
        try:
            if self.command == "POST":
                size = int(self.headers.get("Content-Length", 0))
                if not 0 <= size <= 1024 * 1024:
                    return self.send(413)
                data = json.loads(self.rfile.read(size) or b"{}")
                if not isinstance(data, dict):
                    return self.send(400)
                result = hub.post(path, data)
                return self.send(404) if result is None else self.send(200, result)
            if path.startswith("/api/recorder/") or path == "/api/sync/state":
                result = hub.recording.get(path)
                return self.send(404) if result is None else self.send(200, result)
            if path == "/favicon.ico":
                return self.send(200, (TOOL.parent / "pocket_clipper.ico").read_bytes(), "image/x-icon")
            if path in ASSETS:
                name, mime = ASSETS[path]
                return self.send(200, (STATIC / name).read_bytes(), mime)
            if path == "/api/phone/status":
                return self.send(200, hub.status())
            pair = hub.pair
            if path == "/api/phone/qr" and pair and not pair.closed.is_set():
                output = BytesIO()
                qr_image(pair.link, 232).save(output, "PNG")
                return self.send(200, output.getvalue(), "image/png")
            if path == "/api/phone/index":
                return self.send(200, hub.library())
            if path.startswith("/api/phone/thumb/"):
                uid = path.removeprefix("/api/phone/thumb/")
                phone = hub.phone
                if not phone or uid not in hub.items:
                    return self.send(404)
                with hub.thumbnails:
                    image = phone.thumb(uid)
                return self.send(200, *image) if image else self.send(204)
            if path == "/api/transfer":
                return self.send(200, hub.queue.snapshot())
            if path == "/api/clip/burn-status":
                return self.send(200, hub.clip.status)
            if path == "/api/clip/recap-preview":
                preview = hub.clip.preview
                return self.send(200, preview[1], "image/png") if preview else self.send(404)
            if path == "/api/clip/recent":
                return self.send(200, hub.local_files())
            return self.send(404)
        except (BrokenPipeError, ConnectionResetError):
            return
        except (json.JSONDecodeError, UnicodeError, OverflowError):
            return self.send(400, {"error": "数据格式无效"})
        except ValueError as exc:
            return self.send(400, {"error": str(exc)})
        except (KeyError, TypeError):
            return self.send(400, {"error": "参数无效，请刷新后重试"})
        except Exception as exc:
            return self.send(502, {"error": friendly_error(exc)})

    do_POST = do_GET


def launch(url):
    for name, relative in (("msedge", "Microsoft/Edge"), ("chrome", "Google/Chrome")):
        paths = [Path(os.environ[key]) / relative / "Application" / (name + ".exe")
                 for key in ("ProgramFiles(x86)", "ProgramFiles", "LOCALAPPDATA") if key in os.environ]
        for exe in [*paths, shutil.which(name)]:
            if exe and Path(exe).is_file():
                try:
                    subprocess.Popen([exe, "--app=" + url, "--window-size=1280,840"])
                    return
                except OSError:
                    continue
    if not webbrowser.open(url):
        raise OSError("无法启动浏览器")


def run(initial=None):
    hub = Hub(initial=initial)
    with HubServer(hub) as server:
        try:
            try:
                hub.pair_on()
            except OSError:
                pass  # Local editing remains available offline.
            launch(server.url)
            server.timeout = 1
            while time.monotonic() - server.last < 100 or hub.queue.state == "running" or hub.clip.running or hub.picking.locked() or (hub._recording and hub._recording.engine.active):
                server.handle_request()
        finally:
            hub.close()
    return 0

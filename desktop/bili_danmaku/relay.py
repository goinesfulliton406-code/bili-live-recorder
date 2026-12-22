"""One-shot reverse pairing and verified, resumable LAN library downloads."""
import hashlib
import http.client
import ipaddress
import json
import os
from pathlib import Path, PureWindowsPath
import re
import secrets
import socket
import socketserver
import threading
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

LAN = tuple(map(ipaddress.ip_network, ("192.168.0.0/16", "10.0.0.0/8", "172.16.0.0/12")))
VIRTUAL = re.compile(r"clash|vpn|hyper-v|wsl|virtual|vmware|mihomo|tailscale|zerotier|tun[0-9 ]|wireguard|vethernet|tap-|虚拟", re.I)
OFFLINE = "手机连接已断开，请在手机重新扫码连接"
INTERRUPTED = "传输中断，已保留断点进度，重新扫码连接后可续传"


def private(ip):
    try:
        addr = ipaddress.IPv4Address(ip)
        return any(addr in subnet for subnet in LAN)
    except ValueError:
        return False


def _windows_adapters():
    # IP_ADAPTER_ADDRESSES and IP_ADAPTER_UNICAST_ADDRESS, up to fields used here.
    import ctypes as c
    ptr = c.c_void_p

    class Adapter(c.Structure):
        pass

    class Address(c.Structure):
        pass

    Adapter._fields_ = [("alignment", c.c_uint64), ("next", c.POINTER(Adapter)), ("id", ptr),
                        ("first", c.POINTER(Address)), ("others", ptr*3), ("suffix", ptr),
                        ("description", c.c_wchar_p), ("name", c.c_wchar_p), ("mac", c.c_byte*8),
                        ("macLength", c.c_uint32), ("flags", c.c_uint32), ("mtu", c.c_uint32),
                        ("type", c.c_uint32), ("status", c.c_uint32)]
    Address._fields_ = [("alignment", c.c_uint64), ("next", c.POINTER(Address)), ("addr", ptr)]
    size = c.c_ulong(16384)
    for _ in range(3):
        buf = c.create_string_buffer(size.value)
        result = c.windll.iphlpapi.GetAdaptersAddresses(socket.AF_INET, 14, None, buf, c.byref(size))
        if result != 111:
            break
    if result:
        raise OSError(result)
    node = c.cast(buf, c.POINTER(Adapter))
    while node:
        a = node.contents
        if a.status == 1:
            entry = a.first
            while entry:
                yield socket.inet_ntoa(c.string_at(entry.contents.addr+4, 4)), f"{a.name} {a.description}"
                entry = entry.contents.next
        node = a.next


def addresses():
    try:
        adapters = list(_windows_adapters()) if os.name == "nt" else []
    except OSError:
        adapters = []
    if not adapters:
        adapters = [(ip, "") for ip in socket.gethostbyname_ex(socket.gethostname())[2]]
    ips = {ip for ip, name in adapters if private(ip) and not VIRTUAL.search(name)}
    return sorted(ips, key=lambda ip: next(i for i, net in enumerate(LAN) if ipaddress.ip_address(ip) in net))


def qr_image(link, side):
    from PIL import Image, ImageDraw
    import qrcode
    qr = qrcode.QRCode(border=4, box_size=1, error_correction=qrcode.constants.ERROR_CORRECT_M)
    qr.add_data(link)
    qr.make(fit=True)
    qr.box_size = max(1, (side-12)//(qr.modules_count+8))
    code = qr.make_image(fill_color="#162640", back_color="white").convert("RGB")
    image = Image.new("RGB", (side, side), "#F6F8FC")
    ImageDraw.Draw(image).rounded_rectangle((0,0,side-1,side-1), radius=side//12,
                                           fill="white", outline="#DFE5EF", width=2)
    image.paste(code, ((side-code.width)//2, (side-code.height)//2))
    return image


class DirectHTTPServer(ThreadingHTTPServer):
    def server_bind(self):
        # HTTPServer's reverse DNS lookup can block Windows startup for seconds.
        socketserver.TCPServer.server_bind(self)
        self.server_name, self.server_port = self.server_address[:2]


class Pairing:
    def __init__(self, ip, *, test_loopback=False):
        loop = test_loopback and ip == "127.0.0.1"
        if not private(ip) and not loop:
            raise ValueError("请选择真实局域网网卡")
        self.code = f"{secrets.randbelow(1000000):06d}"
        self.client = None
        self.failures = 0
        self.lock = threading.Lock()
        self.closed = threading.Event()
        outer = self

        class Handshake(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def setup(self):
                self.request.settimeout(4)
                super().setup()

            def do_POST(self):
                peer = self.client_address[0]
                try:
                    length = int(self.headers["Content-Length"])
                    if self.path != "/handshake" or not 0 < length <= 2048:
                        raise ValueError
                    payload = json.loads(self.rfile.read(length))
                    if (not (private(peer) or loop and peer == ip) or payload["ip"] != peer or
                            not secrets.compare_digest(outer.code, payload["code"])):
                        raise ValueError
                    client = Relay(peer, payload["port"], payload["token"], payload["device"], ip, loop)
                except (KeyError, ValueError, TypeError):
                    with outer.lock:
                        outer.failures += 1
                    self.send_error(403)
                    if outer.failures >= 6:
                        outer.close()
                    return
                with outer.lock:
                    if outer.closed.is_set() or outer.client or outer.failures >= 6:
                        self.send_error(403)
                        return
                    self.send_response(200)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    outer.client = client
                outer.close()

        self.server = DirectHTTPServer((ip, 0), Handshake)
        self.address = f"{ip}:{self.server.server_port}"
        self.link = f"bili-connect://{self.address}?code={self.code}"
        threading.Thread(target=self.server.serve_forever, args=(.035,), daemon=True).start()

    def close(self):
        with self.lock:
            if self.closed.is_set():
                return
            # A completed pairing must not signal closed while TCP still accepts peers.
            self.server.shutdown()
            self.server.server_close()
            self.closed.set()


class _Direct(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


class _Bound(urllib.request.HTTPHandler):
    def __init__(self, ip):
        super().__init__()
        self.ip = ip

    def http_open(self, req):
        return self.do_open(http.client.HTTPConnection, req, source_address=(self.ip,0))


def friendly_error(exc, transferring=False):
    if isinstance(exc, urllib.error.HTTPError):
        exc.close()
        if exc.code in (404,409,416):
            return "手机文件已变化，请刷新列表后重试"
    if isinstance(exc, (PermissionError, FileExistsError)) or getattr(exc, "errno", None) in (28, 36):
        return "保存失败，请检查目录权限、同名文件或剩余空间"
    if isinstance(exc, (OSError, http.client.HTTPException)):
        return INTERRUPTED if transferring else OFFLINE
    return "手机文件清单无效，请刷新列表"


def validate(files):
    names, ids = set(), set()
    allowed = {"session":{".json"}, "xml":{".xml"}, "ass":{".ass"}, "recap":{".png"},
               "video":{".mp4",".flv"}, "clip":{".xml",".ass",".flv",".mp4"}}
    for f in files:
        name, group, uid = f["name"], f["group_key"], f["id"]
        if (not re.fullmatch("[a-f0-9]{24}",group) or not re.fullmatch("[a-f0-9]{24}",uid) or
                re.search(r'[<>:"/\\|?*\x00-\x1f]',name) or name.endswith((" ",".")) or
                PureWindowsPath(name).is_reserved() or (group,name.casefold()) in names or uid in ids or
                Path(name).suffix.lower() not in allowed[f["kind"]] or
                f["kind"]=="session" and name!="session.json" or
                not isinstance(f["group_title"],str) or not isinstance(f["size"],int) or f["size"]<0 or
                not isinstance(f["modified_ms"],int) or not 0 <= f["modified_ms"] < 32503680000000):
            raise ValueError("清单含无效文件")
        names.add((group,name.casefold()))
        ids.add(uid)
    return files


def selection(files, item):
    if item["kind"] != "session":
        return {item["id"]}
    return {f["id"] for f in files if f["group_key"] == item["group_key"] and f["kind"] != "ass"}


def destination(folder, f):
    title = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", f["group_title"])[:48].strip(" .")
    directory = Path(folder)/("录播_"+title+"_"+f["group_key"][:10])
    return directory/f["name"], directory/("."+f["id"]+".part")


class Relay:
    def __init__(self, ip, port, token, device, source, test_loopback=False):
        if (not (private(ip) or test_loopback and ip=="127.0.0.1") or
                not isinstance(port,int) or not 1024 <= port <= 65535 or port==8011 or
                not re.fullmatch("[a-f0-9]{64}",token) or not isinstance(device,str)):
            raise ValueError("无效配对信息")
        self.url = f"http://{ip}:{port}"
        self.device = " ".join(device.split())[:50] or "手机"
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), _Direct(), _Bound(source))
        self.token = token

    def get(self, path, **headers):
        req = urllib.request.Request(self.url+path,headers={"Authorization":"Bearer "+self.token,**headers})
        timeout = 600 if path.startswith("/hash/") else 4 if path in ("/ping","/disconnect","/status") or path.startswith("/thumb/") else 40
        return self.opener.open(req,timeout=timeout)

    # Sync responses are private to the engine. Never forward this dictionary to the Hub.
    def _post_json(self, path, data):
        req = urllib.request.Request(self.url + path, data=json.dumps(data).encode(),
            headers={"Authorization": "Bearer " + self.token, "Content-Type": "application/json"})
        try:
            with self.opener.open(req, timeout=30) as response:
                return json.loads(response.read(8192))
        except urllib.error.HTTPError as exc:
            exc.close()
            if exc.code == 409:
                raise ValueError("上次同步尚未完成，请先在手机处理") from None
            raise ValueError("请更新手机应用并使用全部录播共享模式") from None

    def request_sync(self, want_rooms=True, want_cookie=False, computer_name=None):
        from .sync_crypto import SyncRequest
        request = SyncRequest(computer_name or socket.gethostname(), want_rooms, want_cookie)
        self._post_json("/sync/request", request.body)
        return request

    def poll_sync(self, request):
        if request.key is None or time.monotonic() >= request.deadline:
            request.key = None
            return {"state": "expired"}
        try:
            with self.get("/sync/bundle/" + request.id) as response:
                if response.status == 202:
                    return {"state": "pending"}
                bundle = json.loads(response.read(2**20))
        except urllib.error.HTTPError as exc:
            exc.close()
            if exc.code in (403, 404, 410):
                request.key = None
                return {"state": "denied" if exc.code == 403 else "expired"}
            raise
        return {"state": "approved", "payload": request.decrypt(self.token, bundle)}

    def handoff(self, room_id):
        result = self._post_json("/control/handoff", {"room_id": int(room_id)})
        return {"ok": result.get("ok") is True, "stopped": result.get("stopped") is True}

    def disconnect(self):
        try:
            with self.get("/disconnect"):
                pass
        except (OSError,http.client.HTTPException):
            pass

    def status(self):
        try:
            with self.get("/status") as response:
                obj = json.loads(response.read(256 * 1024))
                fields = ("app_version", "protocol_version", "storage_total_bytes", "storage_used_bytes",
                          "storage_free_bytes", "recording_rooms", "configured_rooms_count", "has_cookie", "cookie_user", "full_library")
                if "recording_rooms" in obj:
                    obj["recording_rooms"] = [{k:r[k] for k in ("room_id","alias","title","live") if k in r}
                        for r in obj["recording_rooms"] if isinstance(r,dict) and type(r.get("room_id")) is int]
                if not isinstance(obj.get("cookie_user",""), str):
                    obj.pop("cookie_user", None)
                return {"device": self.device, **{k: obj[k] for k in fields if k in obj}}
        except urllib.error.HTTPError as exc:
            exc.close()
            if exc.code != 404:
                raise
            return {"device": self.device, "protocol_version": 2, "recording_rooms": []}

    def thumb(self, item_id):
        if not re.fullmatch("[a-f0-9]{24}", item_id):
            raise ValueError("无效素材编号")
        try:
            with self.get("/thumb/" + item_id) as response:
                if response.status == 204:
                    return None
                mime = response.headers.get_content_type()
                data = response.read(1024 * 1024 + 1)
                if mime not in ("image/png", "image/jpeg") or len(data) > 1024 * 1024:
                    return None
                return data, mime
        except urllib.error.HTTPError as exc:
            exc.close()
            if exc.code != 404:
                raise
            return None

    def manifest(self):
        try:
            try:
                with self.get("/index") as response:
                    return validate(json.loads(response.read(16*1024*1024))["files"])
            except urllib.error.HTTPError as exc:
                exc.close()
                if exc.code != 404:
                    raise
            except (UnicodeDecodeError, json.JSONDecodeError):
                # Some legacy servers return the XML payload for unknown routes.
                pass
            with self.get("/library") as response:
                return validate(json.loads(response.read(16*1024*1024))["files"])
        except Exception as exc:
            raise ValueError(friendly_error(exc)) from exc

    def receive(self, folder, files, progress=lambda *_:None, cancel=None):
        try:
            return self._receive(Path(folder).resolve(),validate(files),progress,cancel)
        except (OSError,http.client.HTTPException) as exc:
            raise ValueError(friendly_error(exc,True)) from exc
        except (KeyError, TypeError, json.JSONDecodeError, AttributeError) as exc:
            raise ValueError("手机返回的数据无效，请刷新列表") from exc

    def _receive(self, folder, files, progress, cancel):
        def check():
            if cancel and cancel.is_set():
                raise ValueError("传输已停止，已保留断点")
        total = sum(f["size"] for f in files)
        done = 0
        saved = []
        for f in files:
            check()
            target,part = destination(folder,f)
            directory = target.parent
            if directory.resolve().parent!=folder or directory.is_symlink():
                raise ValueError("接收路径越界")
            directory.mkdir(exist_ok=True,parents=True)
            for path in (target,part):
                if path.is_symlink() or path.resolve().parent!=directory or path.exists() and path.stat().st_nlink!=1:
                    raise ValueError("接收路径越界")
            virtual = f["kind"]=="session"
            size = f["size"]
            existing = target.exists()
            if existing and not virtual and target.stat().st_size!=size:
                raise ValueError("已有同名文件，请选择新的保存目录")
            digest = hashlib.sha256()
            start = 0
            if not virtual and (existing or part.exists()):
                prefix = target if existing else part
                if prefix.stat().st_size>size:
                    raise ValueError("断点长度异常，请选择其他目录")
                progress(done,total,"检查已有数据 · "+target.name,0)
                with prefix.open("rb") as src:
                    for chunk in iter(lambda:src.read(512*1024),b""):
                        check()
                        digest.update(chunk)
                        start += len(chunk)
            if virtual or start<size or not existing and not part.exists():
                headers = {"Range":f"bytes={start}-"} if start else {}
                with self.get("/file/"+f["id"],**headers) as response:
                    raw = response.headers.get("Content-Length","")
                    if not raw.isdecimal() or len(raw)>20:
                        raise ValueError("手机未提供有效文件长度")
                    length = int(raw)
                    if virtual:
                        if not 0 < length <= 32*1024*1024:
                            raise ValueError("场次文件大小无效")
                        total += length-size
                        size = length
                    if (length!=size-start or response.status!=(206 if start else 200) or
                            start and response.headers.get("Content-Range")!=f"bytes {start}-{size-1}/{size}"):
                        raise ValueError("文件长度或续传区间不符，请刷新列表")
                    last,offset = time.monotonic(),start
                    with part.open("ab" if start else "wb") as out:
                        while start<size:
                            check()
                            chunk = response.read(min(size-start,256*1024))
                            if not chunk:
                                raise ConnectionError
                            out.write(chunk)
                            digest.update(chunk)
                            start += len(chunk)
                            now = time.monotonic()
                            if now-last>.16 or start==size:
                                progress(done+start,total,target.name,(start-offset)/max(.001,now-last))
                                last,offset = now,start
            check()
            progress(done+size,total,"校验中 · "+target.name,0)
            with self.get("/hash/"+f["id"]) as response:
                sha = json.loads(response.read(1024)).get("sha256")
            check()
            if digest.hexdigest()!=sha:
                if existing and not virtual:
                    raise ValueError("已有同名文件内容不同，请更换保存目录")
                part.unlink(missing_ok=True)
                raise ValueError(target.name+" SHA-256 校验失败，请重新下载")
            if existing and virtual:
                if target.read_bytes()!=part.read_bytes():
                    raise ValueError("已有不同的场次清单，请另选目录")
                part.unlink()
            elif not existing:
                if target.exists():
                    raise ValueError("同名文件已存在")
                part.rename(target)
            done += size
            saved.append(target)
        return saved

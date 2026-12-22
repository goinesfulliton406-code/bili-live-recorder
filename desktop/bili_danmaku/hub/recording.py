"""Private Hub routes. Keep bearer material, cookies and ephemeral keys out of responses."""
import os
import threading

from ..desktop_engine import DesktopEngine, room_number


class Recording:
    def __init__(self, hub, path=None):
        self.hub = hub
        self.engine = DesktopEngine(path)
        self.engine.initialize()
        self.guard = threading.Lock()
        self.pending = None
        self.summary = dict(state="idle")

    def sync(self, data=None):
        with self.guard:
            phone = self.hub.phone
            if data is not None:
                if not phone:
                    raise ValueError("请先连接手机")
                mode = data.get("merge_mode","merge")
                rooms, cookie = data.get("want_rooms",True), data.get("want_cookie",False)
                if mode not in ("merge","overwrite") or type(rooms) != bool or type(cookie) != bool or not (rooms or cookie):
                    raise ValueError("请选择同步内容与合并方式")
                request = phone.request_sync(rooms,cookie)
                self.pending = phone,request,mode
                self.summary = dict(state="pending")
            elif self.pending:
                peer,request,mode = self.pending
                result = peer.poll_sync(request) if peer is phone else {"state":"expired"}
                if result["state"] != "pending":
                    self.pending = None
                    self.summary = dict(state="expired")
                    if result["state"] == "approved" and peer is self.hub.phone:
                        try:
                            self.summary = self.engine.import_sync(result["payload"], request, mode)
                        except Exception:
                            raise ValueError("同步数据无效或保存失败，请检查配置") from None
                    elif result["state"] == "denied":
                        self.summary = dict(state="denied")
            return self.summary

    def get(self, path):
        if path == "/api/sync/state":
            return self.sync()
        if path == "/api/recorder/status":
            return self.engine.snapshot(self.hub.detail.get("recording_rooms", []))
        if path == "/api/recorder/cookie/status":
            return self.engine.snapshot()["account"]
        if path == "/api/recorder/following":
            return self.engine.following()

    def post(self, path, data):
        from . import pick
        e = self.engine
        if path == "/api/sync/start":
            return self.sync(data)
        if path == "/api/phone/handoff":
            phone = self.hub.phone
            rid = room_number(data["room_id"])
            if not phone:
                raise ValueError("请先连接手机")
            detail = phone.status()
            if not detail.get("full_library",True):
                raise ValueError("请切换到全部录播共享模式")
            room = next((r for r in detail.get("recording_rooms",[]) if r["room_id"] == rid), None)
            if not room:
                raise ValueError("手机已停止监控此房间")
            e.takeover(rid,room.get("alias",""))
            if phone is not self.hub.phone:
                raise ValueError("手机连接已变化，电脑已开录")
            result = phone.handoff(rid)
            with self.hub.lock:
                if phone is self.hub.phone:
                    self.hub.checked = 0
                    if result["stopped"]:
                        self.hub.detail = {**self.hub.detail, "recording_rooms": [
                            r for r in self.hub.detail.get("recording_rooms", []) if r["room_id"] != rid]}
            return result
        action = path.removeprefix("/api/recorder/")
        if action == "start":
            e.start_all()
        elif action == "stop":
            e.stop_all()
        elif action == "rooms/add":
            return e.add_room(data.get("room_id_or_url",data.get("room_id")), data.get("alias",""))
        elif action in ("rooms/batch","following-import"):
            return e.add_rooms_batch(data["rooms"])
        elif action == "rooms/toggle":
            if type(data["enabled"]) is not bool:
                raise ValueError("开关值无效")
            e.toggle_room(data["room_id"],data["enabled"])
        elif action == "rooms/remove":
            e.remove_room(data["room_id"])
        elif action == "refresh":
            return e.refresh_rooms()
        elif action == "prefs":
            e.update_prefs(**data)
        elif action == "bookmark":
            e.bookmark_now(data["room_id"],data.get("label",""))
        elif action == "split":
            e.split_now(data["room_id"])
        elif action == "cookie/set":
            return e.set_cookie(data["cookie"])
        elif action == "cookie/clear":
            return e.set_cookie()
        elif action == "open-dir":
            folder = e.cfg.output_dir
            folder.mkdir(parents=True,exist_ok=True)
            os.startfile(folder)
        elif action == "pick-dir":
            with self.hub.picking:
                return dict(folder=pick("dir",e.cfg.output_dir))
        elif action == "clip":
            return self.hub.clip.load({"key": data["key"]})
        else:
            return None
        return dict(ok=True)

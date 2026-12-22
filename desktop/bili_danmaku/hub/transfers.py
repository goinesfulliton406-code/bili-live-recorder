"""One sequential receive worker per Hub. A pause closes HTTP and retains .part files."""
from pathlib import Path
import threading

from ..relay import destination, validate


def downloaded(root, item):
    """Fast library hint. Relay.receive still verifies existing data before accepting it."""
    path, _ = destination(root, item)
    try:
        if not path.is_file() or path.is_symlink() or path.resolve().parent.parent != root:
            return False
        size = path.stat().st_size
        return size > 0 if item["kind"] == "session" else size == item["size"]
    except OSError:
        return False


class DownloadQueue:
    def __init__(self):
        self.lock = threading.Condition()
        self.stop = threading.Event()
        self.state = "idle"
        self.stats = {}
        self.history = []
        self.files = []
        self.worker = None

    @property
    def busy(self):
        return self.state in ("running", "paused", "stopping")

    def snapshot(self):
        with self.lock:
            return dict(self.stats, state=self.state, history=list(reversed(self.history)))

    def start(self, phone, folder, files, edit=False):
        with self.lock:
            if self.busy or not files:
                raise ValueError("请先选择素材或等待当前传输完成")
            self.files = validate(files)
            self.folder = Path(folder).resolve()
            self.stop.clear()
            self.state = "running"
            self.stats = dict(count=len(files), index=1, done=0, total=sum(f["size"] for f in files),
                              file_done=0, file_total=0, speed=0, edit=edit, completed=[])
            self.worker = threading.Thread(target=self._run, args=(phone,), daemon=True)
            self.worker.start()

    def control(self, action):
        with self.lock:
            if action == "pause" and self.state == "running":
                self.state = "paused"
                self.stop.set()
            elif action == "resume" and self.state == "paused":
                self.state = "running"
                # Leave the old event set for the interrupted request.
                self.stop = threading.Event()
            elif action == "cancel" and self.busy:
                self.state = "stopping"
                self.stop.set()
            else:
                raise ValueError("当前传输状态已变化")
            self.stats["speed"] = 0
            self.lock.notify_all()

    def _run(self, phone):
        done = 0
        try:
            for i, item in enumerate(self.files, 1):
                base = self.stats["total"] - item["size"]

                def progress(n, size, name, speed):
                    with self.lock:
                        self.stats.update(done=done+n, total=base+size, file_done=n, file_total=size,
                                          name=name, speed=speed if self.state == "running" else 0)

                while True:
                    with self.lock:
                        self.lock.wait_for(lambda: self.state != "paused")
                        if self.state == "stopping":
                            return
                        stop = self.stop
                        self.stats.update(index=i, name=item["name"], file_total=item["size"], file_done=0)
                    try:
                        path, = phone.receive(self.folder, [item], progress, stop)
                        break
                    except ValueError:
                        if not stop.is_set():
                            raise
                with self.lock:
                    done += path.stat().st_size
                    self.stats.update(done=done, total=base+path.stat().st_size,
                                      completed=self.stats["completed"] + [item["id"]])
                    self.history.append(dict(id=item["id"], name=path.name, size=path.stat().st_size))
                    self.history = self.history[-100:]
        except Exception as exc:
            with self.lock:
                self.stats["error"] = str(exc) if isinstance(exc, ValueError) else "无法写入保存目录"
        finally:
            with self.lock:
                self.stats["speed"] = 0
                self.state = ("cancelled" if self.state == "stopping" else
                              "error" if "error" in self.stats else "complete")
                self.lock.notify_all()

"""Search and LAN dialogs. All file and network operations run off the Tk event loop."""
import queue
import threading
import tkinter as tk
from tkinter import ttk, filedialog

from .danmaku_tools import search_xml, clip_clock, route_clip
from pathlib import Path
from datetime import datetime
from tkinter import messagebox, font
from .relay import Pairing, addresses, qr_image, selection, OFFLINE, INTERRUPTED

INK, MUTED, PINK, BLUE = "#19263C", "#68788E", "#D93F73", "#177CAC"


class Panel:
    def __init__(self, app, title, hint):
        self.app = app
        self.win = tk.Toplevel(app.root)
        self.win.title("口袋切片机 · v3.0.0    |    "+title)
        self.win.transient(app.root)
        self.win.resizable(False,False)
        self.stop = threading.Event()
        self.queue = queue.Queue()
        self.win.protocol("WM_DELETE_WINDOW",self.close)
        self.win.bind("<Escape>",lambda _:self.close())
        self.win.configure(bg="white")
        self.body = ttk.Frame(self.win,padding=self.px(24))
        self.body.pack(fill="both",expand=True)
        self.status = tk.StringVar()
        self.header = self.row(0)
        self.label(self.header,title,23,INK,True).pack(side="left")
        self.label(self.body,hint,13).pack(anchor="w",pady=(self.px(4),0))
        self.busy = False
        self.poll()

    def show(self):
        self.win.update_idletasks()
        parent = self.app.root
        x = parent.winfo_rootx()+(parent.winfo_width()-self.win.winfo_reqwidth())//2
        y = parent.winfo_rooty()+(parent.winfo_height()-self.win.winfo_reqheight())//2
        self.win.geometry(f"+{max(0,x)}+{max(32,y)}")
        self.win.grab_set()

    def close(self):
        self.stop.set()
        self.win.destroy()

    def px(self,n):
        return round(n*self.app.scale)

    def face(self,n=14,bold=False):
        return ("Microsoft YaHei UI",-self.px(n),"bold" if bold else "normal")

    def label(self,parent,text,size=14,fg=MUTED,bold=False):
        return tk.Label(parent,text=text,bg="white",fg=fg,font=self.face(size,bold),anchor="w")

    def row(self,gap=14):
        row = ttk.Frame(self.body)
        row.pack(fill="x",pady=(self.px(gap),0))
        return row

    def button(self,parent,text,command,primary=True):
        button = self.app.controls.button(parent,text,command,"primary" if primary else "neutral")
        button.configure(width=10)
        button.pack(side="right",padx=(self.px(8),0))
        return button

    def table(self,cols):
        frame = self.row()
        tree = ttk.Treeview(frame,columns=[c[0] for c in cols],show="headings",height=6,selectmode="browse")
        for key,title,w in cols:
            tree.column(key,width=self.px(w),anchor="w",stretch=False)
            tree.heading(key,text=title,anchor="w")
        tree.tag_configure("alt",background="#F7F9FC")
        tree.tag_configure("sc",foreground="#A66416",background="#FFF9ED")
        bar = ttk.Scrollbar(frame,command=tree.yview)
        tree.configure(yscrollcommand=bar.set)
        bar.pack(side="right",fill="y")
        tree.pack(side="left",fill="x",expand=True)
        return tree

    def footer(self,title,cmd):
        row = self.row()
        self.button(row,title,cmd)
        tk.Label(row,textvariable=self.status,bg="white",fg=MUTED,font=self.face(13),anchor="w",
                 wraplength=self.px(505),justify="left").pack(side="left",fill="x",expand=True)

    def work(self,fn,done):
        if self.busy:
            return
        self.busy = True
        def thread():
            try:
                result = fn()
                self.queue.put((done,result))
            except Exception as exc:
                self.queue.put((self.failed,"操作失败 · "+str(exc)))
        threading.Thread(target=thread,daemon=True).start()

    def failed(self,message):
        self.status.set(message)

    def poll(self):
        while not self.queue.empty():
            fn,data = self.queue.get()
            if fn is None:
                value,name = data
                self.bar["value"] = value*100
                self.status.set(f"{value:.0%}   ·   {name}")
            else:
                self.busy = False
                fn(data)
                if self.stop.is_set():
                    return
        self.win.after(90,self.poll)


class SearchDialog(Panel):
    def __init__(self,app):
        super().__init__(app,"搜弹幕","搜索本场或同目录的 XML。选择一条弹幕，查看前后对话。")
        row = self.row()
        self.query = tk.StringVar()
        self.field = tk.StringVar(value="全部")
        self.multi = tk.BooleanVar(value=True)
        self.button(row,"搜索",self.search)
        entry = ttk.Entry(row,textvariable=self.query,width=25,font=self.face(15))
        entry.pack(side="left",fill="x",expand=True)
        entry.bind("<Return>",lambda _:self.search())
        entry.focus_set()
        ttk.Combobox(row,textvariable=self.field,values=("全部","正文","观众名","仅 SC"),state="readonly",
                     font=self.face(),width=7).pack(side="left",padx=self.px(10))
        app.controls.check(row,text="同目录跨场",variable=self.multi).pack(side="left")
        self.tree = self.table([("source","场次",188),("time","时间",98),("user","观众",116),("body","命中正文",310)])
        self.tree.bind("<<TreeviewSelect>>",self.select)
        self.tree.bind("<Double-1>",lambda _:self.add())
        self.tree.configure(height=5)
        self.context = tk.Text(self.body,height=5,font=self.face(),borderwidth=0,highlightthickness=0,
                               padx=self.px(12),pady=self.px(10),bg="#F5F8FC",fg=MUTED,spacing3=self.px(3),
                               wrap="word",state="disabled")
        self.context.pack(fill="x",pady=(self.px(10),0))
        self.context.tag_config("time",foreground="#73839D",font=("Consolas",-self.px(14)))
        self.context.tag_config("name",foreground="#475D78",font=self.face(14,True))
        self.context.tag_config("match",foreground=PINK,background="#FFF0F5",font=self.face(14,True))
        self.context.tag_config("hitTime",font=("Consolas",-self.px(14),"bold"))
        self.footer("加入切片清单",self.add)
        self.status.set("默认保留前 45 秒和后 15 秒   ·   双击可直接加入")
        self.hits = []
        self.show()

    def search(self):
        term = self.query.get().strip()
        field = {"全部":"all","正文":"text","观众名":"user","仅 SC":"sc"}[self.field.get()]
        if self.busy or (not term and field!="sc"):
            return
        path = self.app.session().xml
        multi = self.multi.get()
        self.status.set("正在搜索…")
        self.work(lambda:search_xml(sorted(path.parent.glob("*.xml")) if multi else [path],term,field),self.display)

    def display(self,hits):
        self.hits = hits
        self.tree.delete(*self.tree.get_children())
        self.context.configure(state="normal")
        self.context.delete("1.0","end")
        self.context.configure(state="disabled")
        for i,h in enumerate(hits):
            name = h.session.xml.stem
            self.tree.insert("","end",iid=str(i),values=(name if len(name)<15 else name[:6]+"…"+name[-6:],
                clip_clock(h.sec),h.user,("SC · " if h.sc else "")+h.body),tags=("sc" if h.sc else "alt" if i%2 else "",))
        self.status.set(f"{'前 ' if len(hits)==500 else ''}{len(hits)} 条命中   ·   {len({h.session.xml for h in hits})} 场   ·   前 45 秒 / 后 15 秒")
        if hits:
            self.tree.selection_set("0")

    def select(self,_=None):
        selected = self.tree.selection()
        if not selected:
            return
        h = self.hits[int(selected[0])]
        self.context.configure(state="normal")
        self.context.delete("1.0","end")
        for index,line in enumerate([*h.before,h.text,*h.after]):
            hit = index == len(h.before)
            stamp,_,message = line.partition("  ")
            user,_,body = message.partition("   ")
            if hit:
                target = self.context.index("end-1c")
            self.context.insert("end",stamp+"  ",("match","hitTime") if hit else ("time",))
            self.context.insert("end",user+"   ",("match",) if hit else ("name",))
            self.context.insert("end",body+"\n",("match",) if hit else ())
        self.context.configure(state="disabled")
        self.context.yview_moveto(0)
        if not self.context.bbox(target):
            self.context.see(target)

    def add(self):
        if self.tree.selection():
            hit = self.hits[int(self.tree.selection()[0])]
            c = hit.clip()
            if hit.session.xml.resolve()==self.app.session().xml.resolve():
                hit.session.video = self.app.session().video
                hit.session.offset = self.app.session().offset
            self.app.checked.add(len(self.app.clips))
            self.app.clips.append(c)
            self.app.render_rows()
            self.app.tree.see(str(len(self.app.clips)-1))
            self.status.set("已加入清单   ·   "+(route_clip(hit.session,c).warning or "已勾选，可继续添加"))


def human_size(n):
    if n>=1024**3:
        return f"{n/1024**3:.2f} GB"
    if n>=1024**2:
        return f"{n/1024**2:.1f} MB"
    return f"{n/1024:.1f} KB"


class RelayDialog(Panel):
    def __init__(self,app):
        super().__init__(app,"连接手机","两台设备连接同一可信 Wi-Fi，配对后即可浏览手机录播库。")
        self.listener = self.client = None
        self.abort = threading.Event()
        self.transferring = False
        self.images = {}
        self.settings = Path.home()/".pocket-clipper-folder"
        self.wait_page()
        self.show()
        self.win.after(70,self.watch)

    def pill(self,parent,text,bg,fg,width):
        p = self.px
        c = tk.Canvas(parent,width=p(width),height=p(30),bg="white",highlightthickness=0)
        if self.app.controls.images:
            c.photo = self.app.controls.tile(p(width),p(30),p(15),bg,keep=False)
            c.create_image(0,0,anchor="nw",image=c.photo)
        c.create_text(p(width/2),p(15),text=text,fill=fg,font=self.face(13,True))
        c.pack(side="right",padx=(p(10),0))
        return c

    def wait_page(self):
        p = self.px
        self.pill(self.header,"●  等待扫码","#EAF4FF",BLUE,108)
        row = self.row(22)
        self.qr = tk.Canvas(row,width=p(254),height=p(254),bg="#F6F8FC",highlightthickness=0)
        self.qr.pack(side="left",padx=(0,p(26)))
        right = ttk.Frame(row)
        right.pack(side="left",fill="both",expand=True)
        for n,title,detail in [("01","打开手机上的口袋切片机","点顶栏右上角「连电脑」"),
                               ("02","对准左侧二维码","连接后，在电脑勾选需要下载的文件")]:
            self.label(right,n+"    "+title,16,INK,True).pack(anchor="w",pady=(p(8),p(3)))
            self.label(right,"         "+detail,13).pack(anchor="w",pady=(0,p(8)))
        ttk.Separator(right).pack(fill="x",pady=p(9))
        self.label(right,"无法扫码？在手机上手动输入",13).pack(anchor="w")
        self.code = self.label(right,"",26,PINK,True)
        self.code.pack(anchor="w")
        self.addr = self.label(right,"",14,INK,True)
        self.addr.pack(anchor="w")
        bottom = self.row(20)
        self.label(bottom,"本机网卡 IP   ",14,INK,True).pack(side="left")
        self.host = ttk.Combobox(bottom,state="readonly",width=20,font=self.face())
        self.host.pack(side="left")
        self.host.bind("<<ComboboxSelected>>",self.listen)
        self.button(bottom,"刷新二维码",self.rescan,False)
        tk.Label(self.body,textvariable=self.status,bg="white",fg=MUTED,font=self.face(12)).pack(anchor="w",pady=(p(10),0))
        self.rescan()

    def rescan(self):
        try:
            ips = addresses()
        except OSError:
            ips = []
        self.host.configure(values=ips)
        self.host.set(self.host.get() if self.host.get() in ips else next(iter(ips),""))
        self.listen()

    def stop_listening(self):
        if self.listener:
            self.listener.close()
            if self.listener.client and not self.client:
                threading.Thread(target=self.listener.client.disconnect,daemon=True).start()
            self.listener = None

    def listen(self,event=None):
        self.stop_listening()
        self.qr.delete("all")
        self.addr.config(text="")
        self.code.config(text="")
        try:
            self.listener = Pairing(self.host.get())
        except (OSError,ValueError):
            self.status.set("没有可用的局域网地址，请连接 Wi-Fi 或有线网络后刷新")
            return
        try:
            from PIL import ImageTk
            self.photo = ImageTk.PhotoImage(qr_image(self.listener.link,self.px(254)),master=self.win)
            self.qr.create_image(0,0,image=self.photo,anchor="nw")
        except ImportError:
            self.qr.create_text(self.px(127),self.px(127),text="请使用右侧配对码",font=self.face(),fill=MUTED)
        self.code.config(text=" ".join(self.listener.code))
        self.addr.config(text="电脑地址   "+self.listener.address)
        self.status.set("请勿分享二维码或配对码。连接失败时，请检查网卡与 Windows 专用网络防火墙。")

    def watch(self):
        if self.listener and self.listener.client:
            self.client = self.listener.client
            self.stop_listening()
            self.library()
            return
        if self.listener and self.listener.closed.is_set():
            self.status.set("尝试次数过多，配对码已失效，请刷新二维码")
        self.win.after(70,self.watch)

    def library(self):
        for child in self.body.winfo_children():
            child.destroy()
        self.win.title("口袋切片机 · v3.0.0    |    手机录播库")
        p = self.px
        self.files,self.checked,self.filter = [],set(),"全部"
        self.header = self.row(0)
        self.label(self.header,"手机录播库",23,INK,True).pack(side="left")
        self.button(self.header,"断开连接",self.close,False)
        self.refresh_btn = self.button(self.header,"刷新列表",self.refresh,False)
        self.offline = False
        self.badge = self.pill(self.header,"●  已连接 · "+self.client.device[:20],"#E1F8EF","#12795F",248)
        line = self.row(17)
        self.filters = {}
        for title in ("全部","按场次","弹幕 XML","直播视频","切片包"):
            btn = self.app.controls.button(line,title,lambda t=title:self.filter_by(t))
            btn.pack(side="left",padx=(0,p(6)))
            self.filters[title] = btn
        self.query = tk.StringVar()
        entry = ttk.Entry(line,textvariable=self.query,font=self.face(13),width=18)
        entry.pack(side="right")
        self.label(line,"搜索文件   ",13).pack(side="right")
        self.query.trace_add("write",lambda *_:self.filter_by(self.filter))
        head = self.row(16)
        for title,width in [("选择",54),("场次 / 文件名",398),("类型",89),("大小",108),("修改时间",132)]:
            cell = tk.Frame(head,width=p(width),height=p(32),bg="#F5F7FB")
            cell.pack(side="left")
            tk.Label(cell,text=title,bg="#F5F7FB",fg=MUTED,font=self.face(12,True)).place(x=p(12),rely=.5,anchor="w")
        holder = self.row(0)
        self.rows = tk.Canvas(holder,width=p(781),height=p(8*42),bg="white",highlightthickness=0,cursor="hand2")
        self.rows.pack(side="left",fill="x",expand=True)
        scroll = ttk.Scrollbar(holder,command=self.rows.yview)
        scroll.pack(side="right",fill="y")
        self.rows.configure(yscrollcommand=scroll.set,yscrollincrement=p(42))
        self.rows.bind("<MouseWheel>",lambda e:self.rows.yview_scroll(-int(e.delta/120),"units"))
        self.rows.bind("<Button-1>",self.toggle)
        self.summary = self.label(self.body,"",13,INK,True)
        self.summary.pack(anchor="w",pady=(p(12),0))
        foot = self.row(10)
        self.download_btn = self.button(foot,"下载所选",self.download)
        self.choose_btn = self.button(foot,"选择目录",self.choose,False)
        self.directory = self.label(foot,"",13)
        self.directory.pack(side="left")
        try:
            self.folder = self.settings.read_text("utf8").strip()
        except (OSError,UnicodeError):
            self.folder = ""
        self.directory.config(text="保存至   "+(self.folder[-46:] or "请选择电脑保存目录"))
        self.bar = self.app.controls.progress(self.body)
        self.bar.pack(fill="x",pady=(p(16),0))
        line = self.row(9)
        self.cancel_btn = self.button(line,"取消",lambda:self.interrupt(False),False)
        self.pause_btn = self.button(line,"暂停",lambda:self.interrupt(True),False)
        tk.Label(line,textvariable=self.status,anchor="w",font=self.face(13),fg=BLUE,bg="white",
                 justify="left",wraplength=p(490)).pack(side="left")
        self.filter_by("全部")
        self.controls(False)
        self.show()
        self.refresh()
        self.win.after(6000,self.ping)

    def lost_connection(self):
        self.offline = True
        self.badge.pack_forget()
        self.refresh_btn.config(text="重新连接", command=self.reconnect)

    def reconnect(self):
        if not self.busy:
            self.close()
            self.app.relay_dialog()

    def ping(self):
        if self.offline:
            return
        if not self.busy:
            def probe():
                try:
                    with self.client.get("/ping"):
                        pass
                except Exception:
                    self.queue.put(("offline",None))
            threading.Thread(target=probe,daemon=True).start()
        self.win.after(6000,self.ping)

    def refresh(self):
        if self.busy:
            return
        self.abort.clear()
        self.status.set("正在读取手机文件列表…")
        def display(files):
            self.files = files
            self.checked.intersection_update(f["id"] for f in files)
            self.filter_by(self.filter)
            self.status.set("勾选「场次」可同时下载场次清单、弹幕和关联视频。" if files else "手机暂无录播或切片")
        self.work(self.client.manifest,display)

    def filter_by(self,title):
        self.filter = title
        for name,btn in self.filters.items():
            btn.config(style=("soft" if title==name else "neutral")+".TButton")
        term = self.query.get().strip().casefold()
        clip_groups = {f["group_key"] for f in self.files if f["kind"]=="clip"}
        def match(f):
            return (title=="全部" or title=="按场次" and f["kind"]=="session" or
                    title=="弹幕 XML" and f["name"].lower().endswith(".xml") or
                    title=="直播视频" and f["kind"]=="video" or title=="切片包" and f["group_key"] in clip_groups)
        self.visible = [f for f in self.files if match(f) and term in (f["name"]+" "+f["group_title"]).casefold()]
        self.rows.yview_moveto(0)
        self.draw()

    def toggle(self,event):
        if not self.busy:
            i = int(self.rows.canvasy(event.y)//self.px(42))
            if 0 <= i < len(self.visible):
                keys = selection(self.files,self.visible[i])
                if keys <= self.checked:
                    self.checked -= keys
                else:
                    self.checked |= keys
                self.draw()

    def draw(self):
        c,p = self.rows,self.px
        c.delete("all")
        h = p(42)
        c.config(scrollregion=(0,0,p(781),len(self.visible)*h))
        styles = {"XML":("#FFEBF2",PINK),"MP4":("#E2F3FF",BLUE),"FLV":("#F0EBFD","#7250BA"),
                  "场次":("#E1F8EF","#12795F"),"ASS":("#FFF3DE","#9D6010")}
        normal = font.Font(root=self.win,font=self.face(13))
        for i,f in enumerate(self.visible):
            selected = f["id"] in self.checked
            is_group = f["kind"]=="session"
            y = i*h+h/2
            c.create_rectangle(0,i*h,p(820),(i+1)*h,fill="#FFF5F8" if selected else "#F6FAFE" if is_group else "white",outline="#EFF2F7")
            if self.app.controls.images:
                c.create_image(p(26),y,image=self.app.controls.row_icons[selected])
            else:
                c.create_text(p(26),y,text="☑" if selected else "☐",fill=PINK)
            name = f["group_title"] if is_group else f["name"]
            if f["kind"]=="clip":
                name = "切片  ·  "+name
            if normal.measure(name)>p(339):
                n = min(32,len(name)//2)
                while n>1 and normal.measure(name[:n]+"…"+name[-n:])>p(330):
                    n -= 1
                name = name[:n]+"…"+name[-n:]
            c.create_text(p(66 if is_group else 82),y,text=name,fill=INK,font=self.face(13,is_group),anchor="w")
            tag = "场次" if is_group else f["name"].split(".")[-1].upper()
            bg,fg = styles[tag]
            if self.app.controls.images:
                if tag not in self.images:
                    self.images[tag] = self.app.controls.tile(p(52),p(24),p(12),bg,keep=False)
                c.create_image(p(478),y,image=self.images[tag])
            c.create_text(p(478),y,text=tag,font=self.face(12,True),fill=fg)
            size = "按需生成" if is_group else human_size(f["size"])
            c.create_text(p(553),y,text=size,anchor="w",font=self.face(13),fill=MUTED)
            date = datetime.fromtimestamp(f["modified_ms"]/1000).strftime("%m-%d  %H:%M")
            c.create_text(p(661),y,text=date,anchor="w",font=self.face(13),fill=MUTED)
        if not self.visible:
            c.create_text(p(390),p(150),text="暂无匹配文件",font=self.face(),fill=MUTED)
        size = sum(f["size"] for f in self.files if f["id"] in self.checked)
        self.summary.config(text=f"已选 {len(self.checked)} 个文件   ·   {human_size(size)}      /      列表 {len(self.visible)} 项")

    def choose(self):
        dest = filedialog.askdirectory(parent=self.win,title="选择保存目录",initialdir=self.folder or None)
        if dest:
            self.folder = dest
            self.directory.config(text="保存至   "+dest[-46:])
            try:
                self.settings.write_text(dest,"utf8")
            except OSError:
                pass
        return bool(dest)

    def controls(self,active):
        self.transferring = active
        for btn in (self.download_btn,self.choose_btn,self.refresh_btn):
            btn.config(state="disabled" if active else "normal")
        for btn in (self.pause_btn,self.cancel_btn):
            btn.config(state="normal" if active else "disabled")

    def interrupt(self,pause):
        self.paused = pause
        self.abort.set()
        self.pause_btn.config(state="disabled")
        self.status.set("正在停止，保留断点…")

    def poll(self):
        while not self.queue.empty():
            fn,data = self.queue.get()
            if fn=="progress":
                self.progress(*data)
            elif fn=="offline":
                self.lost_connection()
                self.status.set(OFFLINE)
                return self.win.after(70,self.poll)
            else:
                self.busy = False
                fn(data)
                if self.stop.is_set():
                    return
        self.win.after(70,self.poll)

    def progress(self,done,total,name,rate):
        if self.abort.is_set():
            return
        self.bar["value"] = 100*done/max(1,total)
        speed = f"    ·    {rate/1048576:.1f} MB/s" if rate else ""
        self.status.set(f"{name[:44]}\n{human_size(done)} / {human_size(total)}{speed}")

    def failed(self,message):
        self.controls(False)
        if self.abort.is_set():
            message = "已暂停，点「继续下载」从断点恢复" if self.paused else "已取消，保留断点文件"
            self.download_btn.config(text="继续下载" if self.paused else "下载所选")
        elif OFFLINE in message or INTERRUPTED in message:
            self.lost_connection()
        self.status.set(message)

    def download(self):
        if self.busy:
            return
        if not self.checked:
            self.status.set("请先勾选文件或场次")
            return
        if not self.folder and not self.choose():
            return
        self.controls(True)
        self.download_btn.config(text="下载所选")
        self.abort.clear()
        self.paused = False
        self.status.set("正在连接手机…")
        files = [f for f in self.files if f["id"] in self.checked]
        def progress(*args):
            self.queue.put(("progress",args))
        def done(saved):
            self.controls(False)
            self.bar["value"] = 100
            self.status.set(f"已下载并校验 {len(saved)} 个文件")
            xml = next((p for p in saved if p.suffix.lower()==".xml"),None)
            if xml and messagebox.askyesno("口袋切片机 · v3.0.0","已通过 SHA-256 校验。载入 "+xml.stem+" 开始剪辑？",parent=self.win):
                self.close()
                session = xml.parent/"session.json"
                self.app.load_initial_path(session if session in saved else xml)
        self.work(lambda:self.client.receive(self.folder,files,progress,self.abort),done)

    def close(self):
        self.abort.set()
        self.stop_listening()
        if self.client:
            threading.Thread(target=self.client.disconnect,daemon=True).start()
        super().close()

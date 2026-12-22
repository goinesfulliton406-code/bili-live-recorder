"""Minimal GUI and CLI tool for Bilibili danmaku highlight analysis, XML->ASS export,
and one-click FFmpeg video burning (with real image emotes).
"""

from __future__ import annotations

import argparse
import os
import queue
import sys
import threading
from pathlib import Path

from bili_danmaku.danmaku_tools import (
    HAS_PILLOW, Clip, route_clip, search_xml, associated_session, chapters,
    Session, batch_burn, clip_clock, cmx_edl, load_session, recap_card, report_clips, timeline,
    DanmakuDocument,
    HighlightReport,
    analyze_highlights,
    burn_danmaku_video,
    convert_xml_to_ass,
    find_ffmpeg,
    format_clock_sec,
    format_highlights_text,
    load_danmaku_xml,
    parse_time_spec,
)


def _configure_portable_tcltk() -> None:
    """Ensure portable/embedded Python finds bundled Tcl/Tk libraries."""
    prefixes = [
        Path(sys.executable).resolve().parent,
        Path(getattr(sys, "base_prefix", sys.prefix)).resolve(),
    ]
    for base in prefixes:
        for tcl_root in (base / "tcl", base / "Lib"):
            tcl_dir = tcl_root / "tcl8.6"
            tk_dir = tcl_root / "tk8.6"
            if tcl_dir.is_dir() and not os.environ.get("TCL_LIBRARY"):
                os.environ["TCL_LIBRARY"] = str(tcl_dir)
            if tk_dir.is_dir() and not os.environ.get("TK_LIBRARY"):
                os.environ["TK_LIBRARY"] = str(tk_dir)


def _default_ass_output(xml_path: Path, start_sec: float | None, end_sec: float | None) -> Path:
    if start_sec is None and end_sec is None:
        return xml_path.with_suffix(".ass")
    s_tag = format_clock_sec(start_sec or 0.0).replace(":", "")
    e_tag = format_clock_sec(end_sec or (start_sec or 0.0)).replace(":", "")
    return xml_path.with_name(f"{xml_path.stem}_cut_{s_tag}-{e_tag}.ass")


def _default_video_output(video_path: Path, start_sec: float | None, end_sec: float | None) -> Path:
    if start_sec is None and end_sec is None:
        return video_path.with_name(f"{video_path.stem}_弹幕.mp4")
    s_tag = format_clock_sec(start_sec or 0.0).replace(":", "")
    e_tag = format_clock_sec(end_sec or (start_sec or 0.0)).replace(":", "")
    return video_path.with_name(f"{video_path.stem}_弹幕_{s_tag}-{e_tag}.mp4")


def _find_sibling_video(xml_path: Path) -> Path | None:
    for ext in (".mp4", ".flv", ".mkv"):
        cand = xml_path.with_suffix(ext)
        if cand.is_file():
            return cand
    return None


def _find_sibling_xml(video_path: Path) -> Path | None:
    cand = video_path.with_suffix(".xml")
    if cand.is_file():
        return cand
    return None


class DanmakuBurnApp:
    """Compact native Tkinter UI for highlight picking, ASS export, and video burning."""

    def __init__(self, root, initial_input: str | None = None) -> None:
        import tkinter as tk
        from tkinter import ttk

        self.tk = tk
        self.ttk = ttk
        self.root = root
        self.root.title("口袋切片机 · v3.0.0")
        self.scale = min(root.winfo_fpixels("1i") / 96, root.winfo_screenwidth()/1080, root.winfo_screenheight()/988)
        width, height = int(1030*self.scale), int(908*self.scale)
        left = max(0, (root.winfo_screenwidth()-width)//2)
        top = max(0, (root.winfo_screenheight()-height)//2)
        self.root.geometry(f"{width}x{height}+{left}+{top}")
        self.root.minsize(int(930*self.scale), int(675*self.scale))
        self.data = {}
        self.preset = tk.StringVar(value="普通场")
        self.clips = []
        self.checked = set()
        self.heading = tk.StringVar(value="选择一场直播")
        self.fps = tk.StringVar(value="30")
        self.xml_var = tk.StringVar()
        self.video_var = tk.StringVar()
        self.out_var = tk.StringVar()
        self.font_size_var = tk.StringVar(value="60")
        self.lanes_var = tk.StringVar(value="8")
        self.offset_var = tk.StringVar(value="0")
        self.start_var = tk.StringVar(value="")
        self.end_var = tk.StringVar(value="")
        self.emotes_var = tk.BooleanVar(value=HAS_PILLOW)
        self.sc_var = tk.BooleanVar(value=True)
        self.hide_pure_var = tk.BooleanVar(value=False)
        self.status_var = tk.StringVar(value="也可将 XML 或视频拖到 burn_danmaku.cmd 打开")
        self.summary_var = tk.StringVar(value="支持场次 JSON、弹幕 XML 和同名视频")

        self.current_doc: DanmakuDocument | None = None
        self.current_report: HighlightReport | None = None
        self._worker: threading.Thread | None = None
        self._cancel_event: threading.Event | None = None
        self._ui_queue: queue.Queue[tuple[str, object]] = queue.Queue()
        self._output_manually_edited = False

        self._build_widgets()
        self._poll_queue()

        if initial_input:
            self.load_initial_path(Path(initial_input))

    def _build_widgets(self) -> None:
        ttk = self.ttk
        tk = self.tk

        def px(n):
            return round(n*self.scale)
        def face(n, bold=False):
            return ("Microsoft YaHei UI", -px(n), "bold" if bold else "normal")
        page, ink, muted, accent = "#F4F6FA", "#1C2538", "#657288", "#DD4074"
        style = ttk.Style()
        style.theme_use("clam")
        style.configure(".", font=face(14), background="white", foreground=ink, borderwidth=0)
        style.configure("Page.TFrame", background=page)
        from bili_danmaku.widgets import Controls
        self.controls = Controls(self.root, self.scale)
        style.configure("TCombobox",padding=px(5),arrowsize=px(14),bordercolor="#DFE5EF",lightcolor=page,darkcolor=page)
        style.map("TCombobox",fieldbackground=[("readonly",page)],background=[("readonly",page)],
                  selectbackground=[("readonly",page)],selectforeground=[("readonly",ink)])
        style.configure("TEntry", padding=px(5),fieldbackground=page, bordercolor="#DFE5EF", lightcolor=page,darkcolor=page)
        style.configure("Treeview", rowheight=px(37.5), fieldbackground="white",background="white",
                        borderwidth=0, bordercolor="white", font=face(14), lightcolor="white",darkcolor="white")
        style.configure("Treeview.Heading",background=page,foreground=muted,font=face(13,True),
                        padding=(px(7),px(9)),relief="flat",borderwidth=0)
        style.map("Treeview",background=[("selected","#FFEDF4")],foreground=[("selected",accent)])
        style.configure("Vertical.TScrollbar", troughcolor="#F6F8FB", background="#DAE2EE",
                        bordercolor="white", lightcolor="#DAE2EE", darkcolor="#DAE2EE", arrowsize=px(9))
        style.layout("Vertical.TScrollbar", [("Vertical.Scrollbar.trough", {"sticky":"ns","children":[
            ("Vertical.Scrollbar.thumb", {"expand":True, "sticky":"nswe"})]})])
        def card(parent):
            return tk.Frame(parent,bg="white",highlightthickness=1,highlightbackground="#E4E9F2",
                            padx=px(20),pady=px(12))
        def button(parent, title, cmd, key="neutral", side="left"):
            widget = self.controls.button(parent,title,cmd,key)
            widget.pack(side=side,padx=(0,px(8)))
            return widget
        def row(parent, gap=0, bg=False):
            box = ttk.Frame(parent,style="Page.TFrame" if bg else "TFrame")
            box.pack(fill="x",pady=(px(gap),0))
            return box
        def label(parent, text, color=ink, n=14, bold=False, bg="white", **kw):
            var = {"text":text} if isinstance(text,str) else {"textvariable":text}
            return tk.Label(parent,**var,fg=color,bg=bg,font=face(n,bold),anchor="w",**kw)

        outer = ttk.Frame(self.root,style="Page.TFrame",padding=(px(24),px(16)))
        outer.pack(fill="both",expand=True)
        header = row(outer,bg=True)
        logo = tk.Canvas(header,width=px(42),height=px(42),bg=page,highlightthickness=0)
        logo.pack(side="left",padx=(0,px(10)))
        logo.create_oval(0,0,px(42),px(42),fill=accent,outline="")
        for i,h in enumerate([5,10,6,8,3]):
            x = px(11+i*5)
            logo.create_line(x,px(21-h),x,px(21+h),fill="white",width=px(3),capstyle="round")
        label(header,"口袋切片机",ink,24,True,page).pack(side="left")
        label(header," · v3.0.0",muted,14,False,page).pack(side="left")
        button(header,"打开场次 / XML",self._browse_xml,"dark","right")
        button(header,"连接手机",self.relay_dialog,"soft","right")
        button(header,"搜弹幕",self.search_dialog,side="right")
        label(header,"●  FFmpeg 已就绪   " if find_ffmpeg() else "未找到 FFmpeg   ",
              "#16876F" if find_ffmpeg() else accent,13,False,page).pack(side="right")

        files = card(outer)
        files.pack(fill="x",pady=(px(14),0))
        info = row(files)
        label(info,self.heading,ink,19,True).pack(side="left",fill="x",expand=True)
        label(info,self.summary_var,muted,13).pack(side="right")
        paths = row(files,10)
        for i,(role,var,cmd) in enumerate([("弹幕",self.xml_var,self._browse_xml),
                                          ("视频",self.video_var,self._browse_video),("输出",self.out_var,self._browse_output)]):
            paths.columnconfigure(i,weight=1,uniform="file")
            field = self.controls.path(paths,role,var,cmd)
            field.grid(row=0,column=i,sticky="ew",padx=(0,px(8) if i<2 else 0))

        bottom = ttk.Frame(outer,style="Page.TFrame")
        bottom.pack(side="bottom",fill="x")
        params = card(bottom)
        params.pack(fill="x",pady=(px(14),px(14)))
        inputs = row(params)
        for name,var,width in (("字号",self.font_size_var,4),("轨道",self.lanes_var,3),
                               ("偏移 / 秒",self.offset_var,6),("开始",self.start_var,10),("结束",self.end_var,10)):
            label(inputs,name,muted,13).pack(side="left",padx=(0,px(5)))
            entry = ttk.Entry(inputs,textvariable=var,width=width,font=face(14))
            entry.pack(side="left",padx=(0,px(12)))
            entry.bind("<KeyRelease>", lambda e:self._suggest_output())
        button(inputs,"恢复整场",self.clear_slice,side="right")
        checks = row(params,10)
        self.chk_emotes = self.controls.check(checks,text="还原 B 站图片表情",variable=self.emotes_var,command=self._sync_emote_toggle)
        self.chk_emotes.pack(side="left")
        if not HAS_PILLOW:
            self.chk_emotes.configure(state="disabled")
        self.controls.check(checks,text="包含醒目留言",variable=self.sc_var).pack(side="left",padx=px(16))
        self.chk_hide_pure = self.controls.check(checks,text="隐藏纯表情弹幕",variable=self.hide_pure_var)
        self.chk_hide_pure.pack(side="left")
        self._sync_emote_toggle()
        ttk.Combobox(checks,textvariable=self.fps,values=("24","25","30","50","60"),state="readonly",width=4,font=face(13)).pack(side="right")
        label(checks,"EDL 帧率  ",muted,13).pack(side="right")
        actions = row(bottom,bg=True)
        self.btn_ass = button(actions,"导出 ASS",self.start_export_ass)
        self.btn_burn = button(actions,"单段压制",self.start_burn_video)
        self.btn_stop = button(actions,"停止",self.cancel_task)
        self.btn_stop.configure(state="disabled")
        self.btn_batch = button(actions,"批量压制",self.batch,"primary","right")
        button(actions,"生成战报图",lambda:self.export("png"),"soft","right")
        button(actions,"导出 EDL",lambda:self.export("edl"),side="right")
        button(actions,"空降评论",lambda:self.export("txt"),side="right")
        self.progress = self.controls.progress(bottom)
        self.progress.pack(fill="x",pady=(px(12),px(6)))
        label(bottom,self.status_var,muted,13,False,page).pack(fill="x")

        panel = card(outer)
        panel.pack(fill="both",expand=True,pady=(px(14),0))
        tools = row(panel)
        label(tools,"切片清单",ink,18,True).pack(side="left")
        mode = ttk.Combobox(tools,textvariable=self.preset,values=("普通场","歌回"),state="readonly",width=7,font=face(13))
        mode.pack(side="left",padx=px(14))
        mode.bind("<<ComboboxSelected>>",lambda e:self.reanalyze())
        self.info = tk.StringVar(value="双击填入时间")
        label(tools,self.info,muted,13).pack(side="left")
        button(tools,"全选 / 取消",self.toggle_all,side="right")
        button(tools,"复制高能清单",self.copy_highlights,side="right")
        frame = ttk.Frame(panel)
        frame.pack(fill="both",expand=True,pady=(px(10),0))
        columns = ("check","kind","range","title","stats")
        self.tree = ttk.Treeview(frame,columns=columns,show="headings",height=7,selectmode="browse")
        for col,title,w in zip(columns,("选择","来源","视频区间","热词 / 标签","弹幕数与峰值"),(60,108,202,280,196)):
            anchor = "w" if col=="title" else "center"
            self.tree.heading(col,text=title,anchor=anchor)
            self.tree.column(col,width=px(w),stretch=col=="title",anchor=anchor)
        self.controls.check_column(self.tree)
        self.tree.tag_configure("chapter",background="#F6F3FD",foreground="#7754AF")
        self.tree.tag_configure("gap",background="#F1F3F6",foreground="#657288")
        self.tree.tag_configure("warn",background="#FFF8EA",foreground="#AC6011")
        self.tree.tag_configure("mark",background="#EFF8FF",foreground="#0879AE")
        self.tree.tag_configure("top1",background="#FFF2F6",foreground="#B82C5B")
        self.tree.tag_configure("peak",background="#F9FAFC",foreground=ink)
        self.tree.tag_configure("plain",background="white",foreground=ink)
        scroll = ttk.Scrollbar(frame,orient="vertical",command=self.tree.yview)
        self.tree.configure(yscrollcommand=scroll.set)
        scroll.pack(side="right",fill="y")
        self.tree.pack(side="left",fill="both",expand=True)
        self.empty = tk.Frame(frame,bg="white")
        self.empty.place(relx=.5,rely=.56,anchor="center")
        label(self.empty,"在这里挑选高能片段",ink,17,True).pack(anchor="center")
        label(self.empty,"打开场次或连接手机，查看打点、直播章节和断流提示",muted,13).pack(pady=px(6))
        self.tree.bind("<Button-1>", self.toggle)
        self.tree.bind("<space>", self.toggle)
        self.tree.bind("<Double-1>",lambda e:self.fill_selected_moment())
        self.tree.bind("<Return>",lambda e:self.fill_selected_moment())

    def refresh_checks(self):
        for i in range(len(self.clips)):
            self.controls.row_check(self.tree,str(i),i in self.checked)
        self.btn_batch.configure(text=f"批量压制  ·  {len(self.checked)} 段")

    def toggle_all(self):
        eligible = set(range(len(self.clips)))
        if self.current_doc:
            try:
                session = self.session()
                eligible = {i for i,c in enumerate(self.clips)
                            if not (c.source or self.data.get("segments") or self.data.get("gaps"))
                            or not route_clip(session,c).warning}
            except ValueError:
                self.status_var.set("请检查录制偏移")
                return
        self.checked = set() if self.checked==eligible else eligible
        self.refresh_checks()

    def toggle(self,event):
        key = self.tree.focus() if event.keysym=="space" else self.tree.identify_row(event.y)
        if key and key.isdigit():
            self.checked.symmetric_difference_update({int(key)})
            self.refresh_checks()

    def selected(self):
        return [self.clips[i] for i in sorted(self.checked)]

    def export(self,ext):
        from tkinter import filedialog
        if not self.current_doc or (not self.checked and ext!="png"):
            self.status_var.set("请先加载场次并勾选片段")
            return
        name = {"png":"弹幕战报","edl":"剪辑清单","txt":"空降评论"}[ext]
        target = filedialog.asksaveasfilename(initialfile=name+"."+ext,defaultextension="."+ext,
                                               filetypes=[(name,"*."+ext)])
        if not target:
            return
        try:
            if ext=="png":
                recap_card(self.current_doc,Path(target),[c for c in self.clips if not c.source],float(self.offset_var.get()),self.data,self.mode())
            else:
                value = timeline(self.selected(),self.data) if ext=="txt" else cmx_edl(self.selected(),self.video_var.get(),int(self.fps.get()),self.session())
                Path(target).write_text(value,encoding="utf-8")
            self.status_var.set(f"{name}已保存至 {target}")
        except Exception as exc:
            self.status_var.set(f"导出失败：{exc}")

    def batch(self):
        from tkinter import filedialog
        if not self.checked:
            self.status_var.set("请选择视频并勾选需要压制的片段")
            return
        directory = filedialog.askdirectory(title="选择批量压制的输出文件夹")
        if not directory:
            return
        try:
            font, lanes, offset = int(self.font_size_var.get()),int(self.lanes_var.get()),float(self.offset_var.get())
        except ValueError:
            self.status_var.set("请检查字号、轨道和偏移")
            return
        session = self.session()
        self._cancel_event = threading.Event()
        options = dict(font_size=font, lanes=lanes, enable_emotes=self.emotes_var.get(), include_sc=self.sc_var.get(),
                       hide_pure_emote=self.hide_pure_var.get(), cancel_event=self._cancel_event,
                       progress_cb=lambda f,m:self._ui_queue.put(("status",(f,m))))
        self._set_running(True)
        def worker():
            try:
                results = batch_burn(session, Path(directory), **options)
                self._ui_queue.put(("done",f"已导出 {len(results)} 段至 {directory}"))
            except Exception as exc:
                self._ui_queue.put(("error",str(exc)))
        self._worker = threading.Thread(target=worker,daemon=True)
        self._worker.start()

    def _sync_emote_toggle(self) -> None:
        state = "disabled" if self.emotes_var.get() else "normal"
        self.chk_hide_pure.configure(state=state)

    def load_initial_path(self, path: Path) -> None:
        if not path.is_file():
            return
        ext = path.suffix.lower()
        if ext == ".json":
            try:
                session = load_session(path)
                self.load_xml(session.xml,session)
            except Exception as exc:
                self.status_var.set(f"读取场次失败：{exc}")
        elif ext == ".xml":
            self.video_var.set("")
            self.load_xml(path)
        elif ext in (".mp4", ".flv", ".mkv", ".mov", ".ts"):
            self.video_var.set(str(path))
            sibling_xml = _find_sibling_xml(path)
            if sibling_xml is not None:
                self.load_xml(sibling_xml)
            self._suggest_output()

    def _browse_xml(self) -> None:
        from tkinter import filedialog

        picked = filedialog.askopenfilename(
            title="选择场次或弹幕 XML",
            filetypes=[("场次 / XML", "*.json *.xml"), ("所有文件", "*.*")],
        )
        if picked:
            self.load_initial_path(Path(picked))

    def _browse_video(self) -> None:
        from tkinter import filedialog

        picked = filedialog.askopenfilename(
            title="选择录播视频",
            filetypes=[("视频文件", "*.mp4 *.flv *.mkv *.mov *.ts"), ("所有文件", "*.*")],
        )
        if picked:
            self.video_var.set(picked)
            if not self.xml_var.get().strip():
                sibling = _find_sibling_xml(Path(picked))
                if sibling is not None:
                    self.load_xml(sibling)
            self._suggest_output()

    def _browse_output(self) -> None:
        from tkinter import filedialog

        has_video = bool(self.video_var.get().strip())
        picked = filedialog.asksaveasfilename(
            title="选择输出文件",
            defaultextension=".mp4" if has_video else ".ass",
            filetypes=[("MP4 视频", "*.mp4"), ("ASS 字幕", "*.ass"), ("所有文件", "*.*")],
        )
        if picked:
            self._output_manually_edited = True
            self.out_var.set(picked)

    def load_xml(self, xml_path: Path, session=None) -> None:
        try:
            doc = load_danmaku_xml(xml_path)
            session = session or associated_session(xml_path,doc)
            self.data = session.data
            self.preset.set("歌回" if self.data.get("analysis_preset")=="singing" else "普通场")
            report = analyze_highlights(doc, preset=self.mode())
        except Exception as exc:
            self.status_var.set(f"读取 XML 失败：{exc}")
            return

        self.current_doc = doc
        self.current_report = report
        self.xml_var.set(str(xml_path))

        if session.video or session.data:
            self.video_var.set(str(session.video) if session.video else "")
        offset = session.offset if session else doc.metadata.auto_record_offset_sec
        self.offset_var.set(f"{offset:.3f}".rstrip("0").rstrip("."))
        self.start_var.set("")
        self.end_var.set("")

        if not self.video_var.get().strip():
            sib = _find_sibling_video(xml_path)
            if sib is not None:
                self.video_var.set(str(sib))

        self.summary_var.set(
            f"时长 {format_clock_sec(report.duration_sec)} · 弹幕 {report.total_danmaku} 条 · "
            f"SC {report.total_sc} 条 · 图片表情 {report.total_image_emotes} 次"
            + (f" · 自动对齐偏移 {self.offset_var.get()}s" if offset > 0.5 else "")
        )

        self.clips = list(session.clips)
        if not any(not c.manual for c in self.clips):
            self.clips.extend(report_clips(report))
        self.checked = set(range(len(self.clips)))
        heading = (doc.metadata.user_name+"   /   "+doc.metadata.room_title).strip(" /") or xml_path.stem
        self.heading.set(heading if len(heading)<24 else heading[:21]+"…")
        self.render_rows()
        self._output_manually_edited = False
        self._suggest_output()

    def mode(self):
        return "singing" if self.preset.get()=="歌回" else "standard"

    def session(self):
        return Session(Path(self.xml_var.get()), Path(self.video_var.get()) if self.video_var.get() else None,
                       self.selected(),float(self.offset_var.get() or 0),self.data)

    def reanalyze(self):
        if self.current_doc:
            self.current_report = analyze_highlights(self.current_doc,preset=self.mode())
            self.clips = [c for c in self.clips if c.manual]+report_clips(self.current_report)
            self.checked = set(range(len(self.clips)))
            self.render_rows()

    def render_rows(self):
        self.empty.place_forget()
        self.tree.delete(*self.tree.get_children())
        session = self.session()
        rank = 0
        issues = 0
        for i,c in enumerate(self.clips):
            if not c.manual:
                rank += 1
            kind = "搜索命中" if c.source else "手动打点" if c.manual else f"高能  {rank:02}"
            route = route_clip(session,c)
            warn = route.warning if c.source or self.data.get("segments") or self.data.get("gaps") else ""
            count = sum(c.start_sec<=d.time_sec-session.offset<c.end_sec for d in self.current_doc.danmakus) if c.manual else c.danmaku_count
            stats = f"{count} 条    ·    " + (f"{c.end_sec-c.start_sec:g} 秒" if c.manual else f"{c.peak_per_min} / 分")
            if c.source:
                stats = c.source.xml.stem
            if warn:
                self.checked.discard(i)
                issues += 1
            self.tree.insert("", "end", iid=str(i), values=("",kind,
                f"{clip_clock(c.start_sec)}  –  {clip_clock(c.end_sec)}",c.title,warn or stats),
                tags=("warn" if warn else "mark" if c.manual else "top1" if rank==1 else "peak" if rank%2 else "plain",))
        changes = list(chapters(self.data))
        gaps = self.data.get("gaps",[])
        for sec,title in changes:
            self.tree.insert("","end",values=("◇","直播章节",clip_clock(sec),title,"标题 / 分区变更"),tags=("chapter",))
        for gap in gaps:
            a,b = [gap["video_"+key] if "video_"+key in gap else gap[key]-session.offset for key in ("start_sec","end_sec")]
            self.tree.insert("","end",values=("∕","断流",f"{clip_clock(a)}  –  {clip_clock(b)}",gap.get("reason","断流重连"),f"缺画面  {b-a:g} 秒"),tags=("gap",))
        self.info.set(f"{len(self.data.get('segments',[]))} 个分段   ·   {len(changes)} 个章节   ·   {len(gaps)} 处断流" if self.data else "双击填入时间")
        self.refresh_checks()
        self.status_var.set(f"已加载 {session.xml.name}   ·   双击填入时间" + (f"   ·   已跳过 {issues} 个缺画面区间" if issues else ""))

    def search_dialog(self):
        from bili_danmaku.dialogs import SearchDialog
        if not self.current_doc:
            self._browse_xml()
        if self.current_doc:
            return SearchDialog(self)

    def relay_dialog(self):
        from bili_danmaku.dialogs import RelayDialog
        return RelayDialog(self)

    def _suggest_output(self) -> None:
        if self._output_manually_edited:
            return
        try:
            s = parse_time_spec(self.start_var.get())
            e = parse_time_spec(self.end_var.get())
        except ValueError:
            s, e = None, None
        vid = self.video_var.get().strip()
        xml = self.xml_var.get().strip()
        if vid:
            if e is not None and self.data.get("segments"):
                try:
                    route = route_clip(self.session(),Clip(0,s or 0,e,""))
                    if not route.warning:
                        vid = str(route.video)
                except ValueError:
                    pass
            self.out_var.set(str(_default_video_output(Path(vid), s, e)))
        elif xml:
            self.out_var.set(str(_default_ass_output(Path(xml), s, e)))

    def fill_selected_moment(self) -> None:
        if not self.clips:
            return
        sel = self.tree.selection()
        if not sel:
            return
        if not sel[0].isdigit():
            return
        idx = int(sel[0])
        m = self.clips[idx]
        if m.source and m.source.xml.resolve()!=Path(self.xml_var.get()).resolve():
            self.status_var.set("跨场搜索结果请勾选后使用批量压制")
            return
        self.start_var.set(str(m.start_sec))
        self.end_var.set(str(m.end_sec))
        self._output_manually_edited = False
        self._suggest_output()
        self.status_var.set(f"已填入 片段 {idx+1}：{self.start_var.get()} - {self.end_var.get()}")

    def clear_slice(self) -> None:
        self.start_var.set("")
        self.end_var.set("")
        self._output_manually_edited = False
        self._suggest_output()
        self.status_var.set("已恢复为整场模式")

    def copy_highlights(self) -> None:
        if not self.current_report:
            self.status_var.set("请先选择弹幕 XML")
            return
        title = (
            self.current_doc.metadata.room_title
            if self.current_doc and self.current_doc.metadata.room_title
            else Path(self.xml_var.get()).stem
        )
        text = timeline(self.clips,self.data) if self.data else format_highlights_text(self.current_report, title=title)
        self.root.clipboard_clear()
        self.root.clipboard_append(text)
        self.root.update_idletasks()
        self.status_var.set("已复制高能时刻清单到剪贴板")

    def _parse_params(self) -> tuple[int, int, float, float | None, float | None]:
        font_size = int(self.font_size_var.get().strip() or "60")
        lanes = int(self.lanes_var.get().strip() or "8")
        offset = float(self.offset_var.get().strip() or "0")
        start_sec = parse_time_spec(self.start_var.get())
        end_sec = parse_time_spec(self.end_var.get())
        if start_sec is not None and end_sec is not None and end_sec <= start_sec:
            raise ValueError("结束时间必须大于开始时间")
        return font_size, lanes, offset, start_sec, end_sec

    def _set_running(self, running: bool) -> None:
        state = "disabled" if running else "normal"
        self.btn_ass.configure(state=state)
        self.btn_burn.configure(state=state)
        self.btn_batch.configure(state=state)
        self.btn_stop.configure(state="normal" if running else "disabled")
        if not running:
            self.progress.stop()
            self.progress.configure(mode="determinate")

    def start_export_ass(self) -> None:
        if self._worker and self._worker.is_alive():
            return
        xml_str = self.xml_var.get().strip()
        if not xml_str or not Path(xml_str).is_file():
            self.status_var.set("请先选择有效的弹幕 XML 文件")
            return
        try:
            font_size, lanes, offset, start_sec, end_sec = self._parse_params()
        except Exception as exc:
            self.status_var.set(f"参数错误：{exc}")
            return

        out_str = self.out_var.get().strip()
        out_path = Path(out_str) if out_str and out_str.lower().endswith(".ass") else _default_ass_output(Path(xml_str), start_sec, end_sec)
        self._launch_worker(
            mode="ass",
            xml_path=Path(xml_str),
            video_path=None,
            output_path=out_path,
            font_size=font_size,
            lanes=lanes,
            offset=offset,
            start_sec=start_sec,
            end_sec=end_sec,
        )

    def start_burn_video(self) -> None:
        if self._worker and self._worker.is_alive():
            return
        xml_str = self.xml_var.get().strip()
        vid_str = self.video_var.get().strip()
        if not xml_str or not Path(xml_str).is_file():
            self.status_var.set("请先选择有效的弹幕 XML 文件")
            return
        if not vid_str or not Path(vid_str).is_file():
            self.status_var.set("压制视频需要先选择录播视频文件")
            return
        try:
            font_size, lanes, offset, start_sec, end_sec = self._parse_params()
        except Exception as exc:
            self.status_var.set(f"参数错误：{exc}")
            return

        if self.data.get("segments") or self.data.get("gaps"):
            if end_sec is None:
                self.status_var.set("分段场次请指定结束时间或使用批量压制")
                return
            route = route_clip(self.session(),Clip(0,start_sec or 0,end_sec,""))
            if route.warning:
                self.status_var.set(route.warning)
                return
            vid_str,start_sec,end_sec,offset = str(route.video),route.start,route.end,route.offset
        out_str = self.out_var.get().strip()
        out_path = Path(out_str) if out_str and not out_str.lower().endswith(".ass") else _default_video_output(Path(vid_str), start_sec, end_sec)
        self._launch_worker(
            mode="burn",
            xml_path=Path(xml_str),
            video_path=Path(vid_str),
            output_path=out_path,
            font_size=font_size,
            lanes=lanes,
            offset=offset,
            start_sec=start_sec,
            end_sec=end_sec,
        )

    def _launch_worker(
        self,
        *,
        mode: str,
        xml_path: Path,
        video_path: Path | None,
        output_path: Path,
        font_size: int,
        lanes: int,
        offset: float,
        start_sec: float | None,
        end_sec: float | None,
    ) -> None:
        cancel = threading.Event()
        self._cancel_event = cancel
        self._set_running(True)
        self.progress.configure(mode="indeterminate")
        self.progress.start(14)

        enable_emotes = self.emotes_var.get()
        include_sc = self.sc_var.get()
        hide_pure = self.hide_pure_var.get()

        def _work() -> None:
            try:
                if mode == "ass":
                    self._ui_queue.put(("status", (None, "正在解析并转换 ASS…")))
                    doc = load_danmaku_xml(xml_path)
                    res = convert_xml_to_ass(
                        doc,
                        out_ass_path=output_path,
                        font_size=font_size,
                        lanes=lanes,
                        time_offset_sec=offset,
                        start_sec=start_sec,
                        end_sec=end_sec,
                        include_sc=include_sc,
                        enable_emotes=enable_emotes,
                        hide_pure_emote=hide_pure,
                        progress_cb=lambda msg: self._ui_queue.put(("status", (None, msg))),
                        cancel_event=cancel,
                    )
                    total = res.comment_count + res.sc_count
                    self._ui_queue.put(
                        (
                            "done",
                            f"ASS 已导出：{output_path}（{total} 条弹幕，矢量表情 {res.vector_emote_count} 个）",
                        )
                    )
                else:
                    assert video_path is not None
                    res = burn_danmaku_video(
                        video_path=video_path,
                        xml_path=xml_path,
                        output_path=output_path,
                        font_size=font_size,
                        lanes=lanes,
                        time_offset_sec=offset,
                        start_sec=start_sec,
                        end_sec=end_sec,
                        include_sc=include_sc,
                        enable_emotes=enable_emotes,
                        hide_pure_emote=hide_pure,
                        progress_cb=lambda frac, msg: self._ui_queue.put(("status", (frac, msg))),
                        cancel_event=cancel,
                    )
                    total = res.comment_count + res.sc_count
                    self._ui_queue.put(
                        (
                            "done",
                            f"视频压制完成：{output_path}（{total} 条弹幕，矢量表情 {res.vector_emote_count} 个）",
                        )
                    )
            except Exception as exc:
                self._ui_queue.put(("error", str(exc)))

        self._worker = threading.Thread(target=_work, daemon=True)
        self._worker.start()

    def cancel_task(self) -> None:
        if self._cancel_event:
            self._cancel_event.set()
            self.status_var.set("正在停止…")

    def _poll_queue(self) -> None:
        try:
            while True:
                kind, payload = self._ui_queue.get_nowait()
                if kind == "status":
                    frac, msg = payload  # type: ignore[misc]
                    self.status_var.set(str(msg))
                    if frac is None:
                        if str(self.progress.cget("mode")) != "indeterminate":
                            self.progress.configure(mode="indeterminate")
                            self.progress.start(14)
                    else:
                        if str(self.progress.cget("mode")) != "determinate":
                            self.progress.stop()
                            self.progress.configure(mode="determinate", maximum=100)
                        self.progress["value"] = max(0.0, min(100.0, float(frac) * 100.0))
                elif kind == "done":
                    self._set_running(False)
                    self.progress["value"] = 100.0
                    self.status_var.set(str(payload))
                elif kind == "error":
                    self._set_running(False)
                    self.progress["value"] = 0.0
                    self.status_var.set(f"失败：{payload}")
        except queue.Empty:
            pass
        try:
            if self.root.winfo_exists():
                self.root.after(100, self._poll_queue)
        except Exception:
            pass


def build_gui(initial_input: str | None = None):
    if sys.platform == "win32":
        import ctypes
        ctypes.windll.user32.SetProcessDPIAware()
    _configure_portable_tcltk()
    import tkinter as tk

    root = tk.Tk()
    app = DanmakuBurnApp(root, initial_input=initial_input)
    return root, app


def _run_cli(args: argparse.Namespace) -> int:
    session = load_session(Path(args.session)) if args.session else None
    xml_path = session.xml if session else Path(args.xml)
    if not xml_path.is_file():
        print(f"错误: 弹幕 XML 不存在: {xml_path}", file=sys.stderr)
        return 1

    doc = load_danmaku_xml(xml_path)
    if session is None and (xml_path.with_suffix(".session.json").is_file() or (xml_path.parent/"session.json").is_file()):
        sibling = associated_session(xml_path,doc)
        if sibling.data:
            session = sibling
    offset = doc.metadata.auto_record_offset_sec if args.offset is None else args.offset

    if session:
        if args.offset is None:
            offset = session.offset
        session.offset = offset
        if not args.video and session.video:
            args.video = str(session.video)
    data = session.data if session else {}
    preset = args.preset or data.get("analysis_preset","standard")
    if args.search is not None:
        paths = sorted(xml_path.parent.glob("*.xml")) if args.all_xml else [xml_path]
        for hit in search_xml(paths,args.search,args.field):
            print(f"\n{hit.session.xml.name}")
            print("\n".join(hit.before+["▶ "+hit.text]+hit.after))
        return 0
    clips = session.clips if session else []
    if args.preset or not any(not c.manual for c in clips):
        clips = [c for c in clips if c.manual]+report_clips(analyze_highlights(doc,preset=preset,top_n=args.top_n))
    all_clips = clips
    if args.select:
        ids = [int(v) for v in args.select.split(",")]
        if any(i < 1 or i > len(clips) for i in ids):
            raise ValueError("片段编号超出范围")
        clips = [clips[i-1] for i in ids]
    if args.batch_burn or args.edl or args.timeline or args.recap_card:
        directory = Path(args.output) if args.output else xml_path.parent / "切片"
        directory.mkdir(exist_ok=True, parents=True)
        for option, name, text in ((args.edl, "剪辑.edl", lambda: cmx_edl(clips, args.video, args.fps,session)),
                                   (args.timeline, "空降评论.txt", lambda: timeline(clips,data))):
            if option:
                target = directory / name if option is True else Path(option)
                target.write_text(text(), encoding="utf-8")
                print(target)
        if args.recap_card:
            target = directory / "战报.png" if args.recap_card is True else Path(args.recap_card)
            recap_card(doc,target,all_clips,offset,data,preset)
            print(target)
        if args.batch_burn:
            selected = Session(xml_path, Path(args.video) if args.video else None, clips, offset, data)
            for path, result in batch_burn(selected, directory, font_size=args.font_size, lanes=args.lanes,
                                           enable_emotes=not args.no_emotes, include_sc=not args.no_sc,
                                           hide_pure_emote=args.hide_pure_emote):
                print(f"{path}  弹幕={result.comment_count} 矢量表情={result.vector_emote_count} 占位={result.fallback_emote_count}")
        return 0

    if args.highlights:
        if session:
            print(timeline(clips,data))
            return 0
        report = analyze_highlights(doc, use_record_offset=(args.offset is None), top_n=args.top_n,preset=preset)
        print(format_highlights_text(report, title=doc.metadata.room_title or xml_path.stem))
        return 0

    start_sec = parse_time_spec(args.start) if args.start else None
    end_sec = parse_time_spec(args.end) if args.end else None
    if start_sec is not None and end_sec is not None and end_sec <= start_sec:
        print("错误: --end 必须大于 --start", file=sys.stderr)
        return 1

    enable_emotes = not args.no_emotes
    include_sc = not args.no_sc

    if args.ass_only or not args.video:
        out_ass = Path(args.output) if args.output else _default_ass_output(xml_path, start_sec, end_sec)
        res = convert_xml_to_ass(
            doc,
            out_ass_path=out_ass,
            font_size=args.font_size,
            lanes=args.lanes,
            time_offset_sec=offset,
            start_sec=start_sec,
            end_sec=end_sec,
            include_sc=include_sc,
            enable_emotes=enable_emotes,
            hide_pure_emote=args.hide_pure_emote,
            progress_cb=lambda msg: print(msg),
        )
        print(
            f"ASS 已导出: {out_ass} | 弹幕={res.comment_count}, SC={res.sc_count}, "
            f"矢量表情={res.vector_emote_count}, 占位表情={res.fallback_emote_count}"
        )
        return 0

    video_path = Path(args.video)
    if session and (data.get("segments") or data.get("gaps")):
        if end_sec is None:
            raise ValueError("分段场次请指定结束时间或使用批量压制")
        route = route_clip(session,Clip(0,start_sec or 0,end_sec,""))
        if route.warning:
            raise ValueError(route.warning)
        video_path,start_sec,end_sec,offset = route.video,route.start,route.end,route.offset
    out_video = Path(args.output) if args.output else _default_video_output(video_path, start_sec, end_sec)
    last_pct = [-1]

    def _on_progress(frac: float | None, msg: str) -> None:
        if frac is None:
            print(msg)
        else:
            pct = int(frac * 100)
            if pct != last_pct[0] and (pct % 10 == 0 or pct == 100):
                last_pct[0] = pct
                print(msg)

    res = burn_danmaku_video(
        video_path=video_path,
        xml_path=xml_path,
        output_path=out_video,
        font_size=args.font_size,
        lanes=args.lanes,
        time_offset_sec=offset,
        start_sec=start_sec,
        end_sec=end_sec,
        include_sc=include_sc,
        enable_emotes=enable_emotes,
        hide_pure_emote=args.hide_pure_emote,
        progress_cb=_on_progress,
    )
    print(
        f"压制完成: {out_video} | 弹幕={res.comment_count}, SC={res.sc_count}, "
        f"矢量表情={res.vector_emote_count}, 占位表情={res.fallback_emote_count}"
    )
    return 0


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="口袋切片机 · v3.0.0 · B站弹幕高能分析、XML 转 ASS 与一键压制工具")
    parser.add_argument("--gui", action="store_true", help="启动桌面工作台")
    parser.add_argument("--tk", action="store_true", help="打开经典切片压制窗口")
    parser.add_argument("--hub-picker", choices=("dir", "file"), help=argparse.SUPPRESS)
    parser.add_argument("--input", help="拖放或预加载的 XML / 视频文件路径")
    parser.add_argument("--session", help="Android 场次 JSON")
    parser.add_argument("--preset",choices=("standard","singing"),help="普通场或歌回")
    parser.add_argument("--search",help="搜索弹幕 / 观众名 / SC")
    parser.add_argument("--all-xml",action="store_true",help="搜索同目录全部 XML")
    parser.add_argument("--field",choices=("all","text","user","sc"),default="all")
    parser.add_argument("--batch-burn", action="store_true", help="批量压制所选片段，-o 指定目录")
    parser.add_argument("--select", help="按顺序选择片段编号，例如 1,3,5")
    parser.add_argument("--fps", type=int, default=30, help="EDL 非丢帧时间码帧率")
    for flag in ("--edl", "--timeline", "--recap-card"):
        parser.add_argument(flag, nargs="?", const=True, metavar="PATH")
    parser.add_argument("--xml", help="弹幕 XML 文件路径 (CLI 模式)")
    parser.add_argument("--video", help="录播视频路径 (MP4/FLV)")
    parser.add_argument("--highlights", action="store_true", help="输出高能时刻分析摘要")
    parser.add_argument("--ass-only", action="store_true", help="仅转换并导出 ASS 字幕")
    parser.add_argument("--burn", action="store_true", help="执行视频压制 (提供 --video 时默认启用)")
    parser.add_argument("--start", default="", help="切片起始时间 (秒 / MM:SS / HH:MM:SS)")
    parser.add_argument("--end", default="", help="切片结束时间 (秒 / MM:SS / HH:MM:SS)")
    parser.add_argument("--offset", type=float, default=None, help="时间轴偏移秒数 (默认读取 XML record_start_time)")
    parser.add_argument("--font-size", type=int, default=60, help="弹幕字号 (默认 60)")
    parser.add_argument("--lanes", type=int, default=8, help="滚动轨道数 (默认 8)")
    parser.add_argument("--top-n", type=int, default=5, help="高能时刻数量 (默认 5)")
    parser.add_argument("--no-emotes", action="store_true", help="不下载图片表情，改用 [表情] 占位")
    parser.add_argument("--hide-pure-emote", action="store_true", help="关闭矢量表情时隐藏纯表情弹幕")
    parser.add_argument("--no-sc", action="store_true", help="不包含醒目留言 (SC)")
    parser.add_argument("-o", "--output", default="", help="输出文件路径 (.ass 或 .mp4)")
    return parser


def main(argv: list[str] | None = None) -> int:
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            try:
                stream.reconfigure(encoding="utf-8", errors="replace")
            except Exception:
                pass

    parser = build_arg_parser()
    args = parser.parse_args(argv)

    if args.hub_picker:
        _configure_portable_tcltk()
        from bili_danmaku.hub import picker
        picker(args.hub_picker, args.input)
        return 0

    if args.search is not None and not (args.xml or args.session or args.gui or args.tk):
        files = sorted(Path.cwd().glob("*.xml"))
        if not files:
            parser.error("当前目录没有 XML，请用 --xml 或 --session 指定场次")
        args.xml,args.all_xml = str(files[0]),True
    if args.tk or args.gui or not (args.xml or args.session):
        initial = args.input or args.session or args.xml or args.video
        if not args.tk:
            try:
                from bili_danmaku.hub import run
                return run(initial)
            except (ImportError, OSError):
                pass
        try:
            root, _app = build_gui(initial_input=initial)
        except ImportError as exc:
            print(f"当前 Python 环境缺少 tkinter，无法打开图形界面: {exc}", file=sys.stderr)
            print("可使用命令行模式：python burn_tool.py --xml <弹幕.xml> [--video <录播.mp4> | --ass-only | --highlights]", file=sys.stderr)
            return 2
        root.mainloop()
        return 0

    try:
        return _run_cli(args)
    except (ValueError, OSError, RuntimeError, TypeError, KeyError) as exc:
        print(f"操作失败：{exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())

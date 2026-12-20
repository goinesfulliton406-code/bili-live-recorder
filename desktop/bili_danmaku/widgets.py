"""DPI-aware ttk elements shared by the main window and its dialogs."""
import tkinter as tk
from tkinter import ttk, font
from pathlib import Path

PINK = "#DD4074"
PALETTE = {
    "primary": (PINK, "#C83265", "#AD2453", "#FFFFFF"),
    "dark": ("#1C2538", "#34415B", "#121B2B", "#FFFFFF"),
    "soft": ("#FFEBF2", "#FFDBE8", "#FFCCDD", "#C23161"),
    "neutral": ("#EAF0F8", "#DEE7F4", "#D2DEEE", "#364961"),
}


class Controls:
    def __init__(self, root, scale):
        self.root = root
        self.scale = scale
        self.images = []
        self.style = ttk.Style(root)
        try:
            from PIL import Image, ImageDraw, ImageTk
        except ImportError:
            # The source distribution also supports subtitle export without Pillow.
            return
        self.pil = Image, ImageDraw, ImageTk
        px, style = self.px, self.style
        for name, (base, hover, down, fg) in PALETTE.items():
            key = name + ".TButton"
            element = name + ".surface"
            radius = px(18)
            def tile(color, outline=None):
                return self.tile(px(100), px(36), radius, color, outline)
            style.element_create(element, "image", tile(base),
                ("disabled",tile("#E9EDF3")), ("pressed",tile(down)),
                ("active",tile(hover)), ("focus",tile(base, "#889BC0")), border=radius, width=0, height=0, padding=0, sticky="nsew")
            style.layout(key, [(element, {"sticky":"nsew", "children":[
                ("Button.padding", {"sticky":"nsew", "children":[("Button.label", {"sticky":"nsew"})]})
            ]})])
            style.configure(key, font=self.face(14, True), padding=(px(15),px(8)),
                            foreground=fg, anchor="center", width=0)
            style.map(key, foreground=[("disabled","#9BA8BC")])

            for prefix, bg in (("", "white"),("Page.", "#F4F6FA")):
                style.configure(prefix+key, background=bg)
                style.map(prefix+key, background=[("disabled",bg),("active",bg),("!disabled",bg)])

        def box(fill, border=None, tick=False):
            return self.tile(px(17), px(17), px(5), fill, border, tick)
        self.row_icons = (box("white","#B4C2D5"),box(PINK,tick=True))
        self.markers = {}
        for name, color in (("chapter","#8066BD"), ("gap","#8897AD")):
            n = px(16)
            im = Image.new("RGBA",(4*n,4*n))
            pen = ImageDraw.Draw(im)
            if name == "chapter":
                pen.polygon([(2*n,n//2),(n*3.5,2*n),(2*n,n*3.5),(n//2,2*n)],fill=color)
            else:
                for x in (1.6,2.7):
                    pen.line([(x*n,n*0.7),((x-0.9)*n,n*3.3)],color,width=px(7))
            self.markers[name] = ImageTk.PhotoImage(im.resize((n,n),Image.Resampling.LANCZOS),master=root)
        style.layout("Check.Treeview.Item", [("Treeitem.image", {"sticky":""})])
        style.element_create("pocket.check", "image", box("white","#B4C2D5"),
            ("disabled","selected",box("#DFE5ED",tick=True)), ("disabled",box("#F2F5F9","#E2E8F0")),
            ("selected","active",box("#C53264",tick=True)), ("selected",box(PINK,tick=True)),
            ("active",box("#FFF1F6",PINK)), ("focus",box("white",PINK)))
        style.layout("Pocket.TCheckbutton", [("Checkbutton.padding", {"sticky":"nsew","children":[
            ("pocket.check", {"side":"left","sticky":"w"}),
            ("Checkbutton.label", {"side":"left","sticky":"w"})
        ]})])
        style.configure("Pocket.TCheckbutton", background="white",foreground="#2D3D56",font=self.face(14))
        style.map("Pocket.TCheckbutton", background=[("active","white")],
                  foreground=[("disabled","#A0ADBF"),("focus","#C23161")])
        h = max(4,px(5))
        for key,color in (("trough","#E2E8F2"),("pbar",PINK)):
            style.element_create("pocket."+key, "image", self.tile(px(160),h,h//2,color), border=h//2, width=px(60) if key=="pbar" else h*2,
                                 padding=0, sticky="nsew")
        style.layout("Pocket.Horizontal.TProgressbar",[("pocket.trough",{"sticky":"nsew","children":[
            ("pocket.pbar",{"side":"left","sticky":"ns"})]})])
        style.configure("Pocket.Horizontal.TProgressbar",thickness=h,background="#F4F6FA")

    def px(self,n):
        return round(n*self.scale)

    def face(self,n,bold=False):
        return ("Microsoft YaHei UI",-self.px(n),"bold" if bold else "normal")

    def tile(self,w,h,r,color,outline=None,tick=False,keep=True):
        # Supersample the corners only once per state. Tk stretches the flat center.
        Image, ImageDraw, ImageTk = self.pil
        im = Image.new("RGBA",(4*w,4*h))
        draw = ImageDraw.Draw(im)
        draw.rounded_rectangle((0,0,4*w-1,4*h-1),radius=4*r,fill=color,outline=outline,
                               width=max(4,round(self.scale*4)))
        if tick:
            draw.line([(w*0.9,h*2.05),(w*1.72,h*2.86),(w*3.18,h*1.23)],
                      "white",width=max(5,round(self.scale*8)),joint="curve")
        photo = ImageTk.PhotoImage(im.resize((w,h),Image.Resampling.LANCZOS),master=self.root)
        if keep:
            self.images.append(photo)
        return photo

    def button(self,parent,text,command,kind="neutral"):
        prefix = "Page." if parent.cget("style") == "Page.TFrame" else ""
        return ttk.Button(parent,text=text,command=command,style=prefix+kind+".TButton",takefocus=True)

    def check_column(self,tree):
        if not self.images:
            return
        tree.configure(style="Check.Treeview",show="tree headings",displaycolumns=tree["columns"][1:])
        for tag, marker in self.markers.items():
            tree.tag_configure(tag,image=marker)
        tree.heading("#0",text="选择",anchor="center")
        tree.column("#0",width=self.px(60),stretch=False,anchor="center")

    def row_check(self,tree,key,checked):
        if self.images:
            tree.item(key,image=self.row_icons[checked])
        else:
            tree.set(key,"check","☑" if checked else "☐")

    def check(self,parent,text,variable,command=None):
        return ttk.Checkbutton(parent,text="  "+text,variable=variable,command=command,
                               style="Pocket.TCheckbutton",takefocus=True)

    def progress(self,parent):
        return ttk.Progressbar(parent,style="Pocket.Horizontal.TProgressbar", maximum=100)

    def path(self,parent,role,variable,command):
        px = self.px
        c = tk.Canvas(parent,width=1,height=px(38),bg="white",highlightthickness=0,
                      cursor="hand2",takefocus=True)
        face = font.Font(root=self.root,font=self.face(13))
        tint,ink = {"弹幕":("#FFE6F0","#BD3563"),"视频":("#E0F2FF","#146D9F"),
                    "输出":("#E8E8FF","#6450A9")}[role]
        c.hot = False
        def draw(*_):
            w,h = c.winfo_width(),c.winfo_height()
            if w < px(84):
                return
            hot = c.hot or c.focus_get() == c
            c.delete("all")
            c.photos = []
            def surface(x,y,width,height,r,color,border=None):
                if not self.images:
                    c.create_rectangle(x,y,x+width,y+height,fill=color,outline=border or color)
                    return
                photo = self.tile(width,height,r,color,border,keep=False)
                c.photos.append(photo)
                c.create_image(x,y,anchor="nw",image=photo)
            surface(0,0,w,h,px(11),"#F1F5FC" if hot else "#F6F8FC",ink if hot else "#EBEFF6")
            surface(px(6),px(6),px(46),h-2*px(6),px(8),tint)
            c.create_text(px(29),h/2,text=role,font=self.face(12,True),fill=ink)
            name = Path(variable.get()).name or "点击选择文件"
            limit = w-px(90)
            if face.measure(name)>limit:
                n = min(30,len(name)//2)
                while n and face.measure(name[:n]+"…"+name[-n:])>limit:
                    n -= 1
                name = name[:n]+"…"+name[-n:] if n else "…"
            c.create_text(px(60),h/2,text=name,font=face,fill="#40506B",anchor="w")
            c.create_line(w-px(17),h/2-px(4),w-px(13),h/2,w-px(17),h/2+px(4),
                          fill=ink if hot else "#94A4BA",width=px(1.4))
        def hover(value):
            c.hot = value
            draw()
        c.bind("<Enter>",lambda _:hover(True))
        c.bind("<Leave>",lambda _:hover(False))
        for event in ("<FocusIn>","<FocusOut>","<Configure>"):
            c.bind(event,draw)
        for event in ("<Button-1>","<Return>","<space>"):
            c.bind(event,lambda _:command())
        trace = variable.trace_add("write",draw)
        c.bind("<Destroy>",lambda _:variable.trace_remove("write",trace))
        return c

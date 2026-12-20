"""1080 px share card. All blocks are measured before allocating the canvas."""
from datetime import timedelta, timezone
from functools import lru_cache
from pathlib import Path
from PIL import Image, ImageDraw, ImageFont
from .danmaku_tools import clip_clock, extract_hotwords, _engagement

INK, GRAY, PINK, GOLD, BLUE = "#1D2129", "#6B7280", "#F75485", "#D97706", "#0EA5E9"
PAPER, WHITE = "#F6F7FA", "#FFFFFF"


@lru_cache(maxsize=96)
def font(size, bold=False, mono=False):
    names = ["consolab.ttf"] if mono else ["msyhbd.ttc" if bold else "msyh.ttc"]
    for name in names + ["NotoSansCJK-Regular.ttc", "DejaVuSans.ttf"]:
        try:
            return ImageFont.truetype(name, size)
        except OSError:
            continue
    return ImageFont.load_default()


def wrap(text, width, size, bold=False):
    face = font(size, bold)
    lines = []
    for paragraph in str(text).splitlines() or [""]:
        line = ""
        for char in paragraph:
            if line and face.getlength(line + char) > width:
                lines.append(line)
                line = ""
            line += char
        lines.append(line)
    return lines


def render(doc, report, clips, path, offset, chapters=()):
    meta = doc.metadata
    duration = max(1, doc.duration_sec - offset)
    name = meta.user_name or "直播回顾"
    title = meta.room_title or "本场直播弹幕战报"
    names = wrap(name, 560, 76, True)
    size = 36
    while len(wrap(title, 560, size)) > 2 and size > 24:
        size -= 2
    titles = wrap(title, 560, size)
    banner = 178 + len(names) * 92 + len(titles) * 50
    stamp = meta.record_start_dt or meta.live_start_dt
    date = stamp.astimezone(timezone(timedelta(hours=8))).strftime("%Y.%m.%d") if stamp else "直播回顾"
    words = extract_hotwords(doc.danmakus, 10)
    chips, x, dy = [], 0, 0
    for i, word in enumerate(words):
        w = int(font(30, i < 3).getlength(word)) + 54
        if x and x + w > 912:
            dy += 82
            x = 0
        chips.append((x, dy, w, word))
        x += w + 16
    groups = []
    for manual in (False, True):
        rows = []
        for c in (c for c in clips if c.manual == manual):
            lines = wrap(c.title, 640, 32, True)
            count = sum(c.start_sec <= d.time_sec-offset < c.end_sec for d in doc.danmakus) if manual else c.danmaku_count
            sub = f"{count} 条弹幕   ·   " + (f"{c.end_sec-c.start_sec:g} 秒片段" if manual else f"峰值 {c.peak_per_min} 条/分")
            rows.append((c, lines, sub, 80 + 44 * len(lines)))
        if rows:
            groups.append((manual, rows, 116 + sum(r[-1] for r in rows)))
    messages = []
    for sc in report.top_super_chats[:5]:
        users = wrap(sc.user or "观众", 620, 32, True)
        body = wrap(sc.message, 852, 32)
        messages.append((sc, users, body, 78 + 45*len(users) + 48*len(body)))
    msg_h = 120 + sum(m[-1]+16 for m in messages) if messages else 0
    chip_h = (dy + 214) if chips else 0
    chapter_rows = [(sec,wrap(label,680,32,True)) for sec,label in chapters]
    chapter_h = 130 + sum(30+44*len(lines) for _,lines in chapter_rows)
    heights = [342, 440] + ([chapter_h] if chapter_rows else []) + ([chip_h] if chips else []) + [g[-1] for g in groups] + ([msg_h] if messages else [])
    height = banner + sum(h + 26 for h in heights) + 108
    if height > 32000:
        raise ValueError("内容过长，请减少打点或分段生成")
    im = Image.new("RGB", (1080, height), PAPER)
    d = ImageDraw.Draw(im)
    def text(x, y, s, px, color=INK, bold=False, align="l", mono=False, limit=0):
        s = str(s)
        while limit and px > 16 and font(px, bold, mono).getlength(s) > limit:
            px -= 1
        face = font(px, bold, mono)
        box = face.getbbox(s)
        d.text((x, y - (box[1]+box[3])/2), s, fill=color, font=face, anchor=align+"a")

    def rect(x, y, w, h, color, r=30, outline=None):
        d.rounded_rectangle((x, y, x+w, y+h), radius=r, fill=color, outline=outline)
    def card(y, h, title="", color=PINK):
        rect(44, y+5, 992, h, "#ECEFF5", 38)
        rect(44, y, 992, h, WHITE, 38, "#EAEEF5")
        if title:
            rect(86, y+44, 9, 37, color, 5)
            text(116, y+62, title, 39, bold=True)
    def dot(x, y, radius, color):
        d.ellipse((x-radius,y-radius,x+radius,y+radius), fill=color)

    for x in range(1080):
        t = x / 1080
        d.line((x,0,x,banner+55), fill=(251+int(4*t),114+int(29*t),153+int(24*t)))
    glass = ImageDraw.Draw(im, "RGBA")
    for radius in (137, 196, 255):
        glass.ellipse((917-radius,150-radius,917+radius,150+radius), outline=(255,255,255,58), width=3)
    glass.ellipse((758,-8,1076,310), fill=(255,255,255,22))
    for i, bar in enumerate([32,72,115,58,91,44,22]):
        glass.rounded_rectangle((838+i*24,150-bar/2,851+i*24,150+bar/2),7,(255,255,255,125))
    glass.rounded_rectangle((72,52,516,116),32,(255,255,255,50),outline=(255,255,255,94))
    dot(108,84,8,WHITE)
    text(138,84,f"{date}    /    {clip_clock(duration)}",29,WHITE,True,limit=348)
    for i, line in enumerate(names):
        text(72,192+92*i,line,76,WHITE,True)
    for i, line in enumerate(titles):
        text(76,164+len(names)*92+50*i,line,size,WHITE)
    y = banner
    card(y,342)
    bins = [0]*92
    bucket = report.bucket_sec
    buckets = {}
    rates = {}
    for item in doc.danmakus:
        sec = item.time_sec-offset
        if sec < 0:
            continue
        idx = int(sec/bucket)
        rates[idx] = rates.get(idx,0)+1
        buckets.setdefault(idx,[]).append(item)
    peak = max(rates, key=rates.get, default=0)
    per_min = round(rates.get(peak,0)*60/bucket)
    for idx, n in rates.items():
        slot = min(91, int((idx+.5)*bucket/duration*92))
        bins[slot] = max(_engagement(buckets[idx],False),bins[slot])
    kpis = [("总弹幕", f"{report.total_danmaku:,}", "条"), ("弹幕峰值", str(per_min), "条 / 分"),
            ("醒目留言", str(report.total_sc), f"条    ¥ {sum(s.price_value for s in doc.super_chats):g}"),
            ("图片表情", f"{report.total_image_emotes:,}", f"次    礼物 {report.total_gifts}")]
    for i,(label,n,unit) in enumerate(kpis):
        x, top = 100 + 484*(i%2), y+49+152*(i//2)
        rect(x,top-10,7,19,(PINK,"#FF806F",GOLD,BLUE)[i],4)
        text(x+21,top,label,28,GRAY)
        text(x,top+66,n,64,GOLD if i==2 else INK,True,limit=230)
        pos = x+min(230,int(font(64,True).getlength(n)))+18
        text(pos,top+75,unit,26,GRAY,limit=x+414-pos)
    d.line((95,y+170,985,y+170),fill="#EDF0F5",width=2)
    d.line((540,y+38,540,y+304),fill="#EDF0F5",width=2)
    y += 368
    card(y,440,"弹幕热度")
    violet = "#8066BD"
    legend = [(538,"高能峰",PINK),(698,"SC",GOLD),(806,"手动打点",BLUE)]
    if chapter_rows:
        legend = [(466,"高能峰",PINK),(602,"SC",GOLD),(698,"手动打点",BLUE),(865,"章节",violet)]
    for x, lab, color in legend:
        dot(x,y+63,8,color)
        text(x+20,y+63,lab,25,GRAY)
    for j in range(4):
        d.line((88,y+174+j*58,992,y+174+j*58),fill="#EDF0F5",width=2)
    maxv = max(1, max(bins))
    for i, val in enumerate(bins):
        h = max(6,round(166*val/maxv))
        x = 89+round(i*9.82)
        rect(x,y+348-h,7,h,"#FFC6D7",4)
        for j in range(h-3):
            a = 1-j/h
            d.line((x,y+345-j,x+7,y+345-j),fill=(251,round(116+80*a),round(157+58*a)))
    def xpos(sec):
        return max(90,min(990,90+900*sec/duration))
    for sec,_ in chapter_rows:
        x = round(xpos(sec))
        for dy in range(210,341,14):
            d.line((x,y+dy,x,y+dy+7), "#B6A5E0", 3)
        d.polygon([(x,y+191),(x+8,y+199),(x,y+207),(x-8,y+199)], fill=violet)
    for sc in doc.super_chats:
        dot(xpos(sc.time_sec-offset),y+335,9,GOLD)
    previous, level = -100, 0
    for c in sorted((c for c in clips if c.manual), key=lambda c:c.time_sec):
        x = xpos(c.time_sec)
        level = (level + 1) % 4 if x - previous < 20 else 0
        previous = x
        d.line((x,y+226+level*24,x,y+348),BLUE,3)
        dot(x,y+226+level*24,9,BLUE)
    if report.moments:
        peak_sec = min(duration,max(0,report.moments[0].peak_xml_sec-offset))
        x = xpos(peak_sec)
        center = max(234,min(846,x))
        rect(center-145,y+106,290,56,PINK,28)
        text(center,y+134,f"TOP 1   {clip_clock(peak_sec)}",26,WHITE,True,"m")
        d.line((x,y+165,x,y+182),PINK,3)
        dot(x,y+182,7,PINK)
    for i in range(5):
        text(90+225*i,y+388,clip_clock(duration*i/4),24,GRAY,False,"lmmmr"[i],True)
    y += 466
    if chips:
        card(y,chip_h,"本场热词")
        for i,(x,dy,w,word) in enumerate(chips):
            rect(86+x,y+112+dy,w,64,"#FFF0F5" if i<3 else PAPER,32)
            text(86+x+w/2,y+144+dy,word,30,"#DC4676" if i<3 else "#4B5563",i<3,"m")
        y += chip_h+26
    if chapter_rows:
        card(y,chapter_h,"直播章节",violet)
        top = y+132
        for sec,lines in chapter_rows:
            text(92,top,clip_clock(sec),30,violet,True,mono=True)
            for line in lines:
                text(296,top,line,32,bold=True)
                top += 44
            top += 30
        y += chapter_h+26
    for manual,rows,h in groups:
        accent = BLUE if manual else PINK
        card(y,h,"手动打点" if manual else "高能时刻",accent)
        text(986,y+62,f"{len(rows):02}   /   {'MARKS' if manual else 'TOP'}",25,GRAY,True,"r")
        top = y+100
        for i,(c,lines,sub,rh) in enumerate(rows):
            if i:
                d.line((90,top,990,top),fill="#ECF0F5",width=2)
            rect(86,top+23,54,54,accent if i<3 or manual else "#FFE4ED",18)
            text(113,top+50,f"{i+1:02}",24,WHITE if i<3 or manual else PINK,True,"m")
            rect(155,top+23,170,54,"#EAF8FF" if manual else "#FFF1F6",24)
            text(240,top+50,clip_clock(c.time_sec),30,"#047EBD" if manual else "#D94978",True,"m",True)
            for j,line in enumerate(lines):
                text(352,top+46+44*j,line,32,bold=True)
            text(352,top+rh-34,sub,25,GRAY)
            top += rh
        y += h+26
    if messages:
        card(y,msg_h,"醒目留言精选",GOLD)
        top = y+104
        for sc,users,body,h in messages:
            rect(86,top,908,h,"#FFFBEB",24)
            rect(114,top+23,166,56,"#FDECC3",28)
            text(197,top+51,f"¥ {sc.price_value:g}",30,GOLD,True,"m",limit=150)
            for i,line in enumerate(users):
                text(308,top+51+i*45,line,32,bold=True)
            for i,line in enumerate(body):
                text(115,top+64+len(users)*45+i*48,line,32)
            top += h+16
        y += msg_h+26
    for x in range(210,871):
        alpha = round(255*(1-abs(x-540)/330))
        glass.line((x,y+7,x,y+8), fill=(196,204,220,alpha))
    text(540,y+50,"口袋切片机 · v2.0.1 · 弹幕高能战报",26,GRAY,False,"m")
    Path(path).parent.mkdir(exist_ok=True, parents=True)
    im.save(path,format="PNG")

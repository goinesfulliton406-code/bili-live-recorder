"use strict";
const $ = id => document.getElementById(id);
const esc = x => String(x ?? "").replace(/[&<>"']/g, c =>
  ({"&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;","'":"&#39;"}[c]));
const paths = {
  history:"M3 4v6h6 M3 10a9 9 0 1 1 1 7 M12 7v5l4 2",
  video:"M3 5h18v14H3z M10 9l5 3-5 3z",
  clip:"M4 3l16 17 M4 21L20 4 M9 6a3 3 0 1 1-6 0 3 3 0 1 1 6 0 M9 18a3 3 0 1 1-6 0 3 3 0 1 1 6 0",
  xml:"M3 5h18v13H9l-5 3v-3H3z M7 10h10 M7 14h6",
  recap:"M3 4h18v16H3z M3 16l5-5 4 4 3-3 6 6 M16 8h.5",
  session:"M5 3h10l4 4v14H5z M14 3v5h5 M9 12h6 M9 16h4",
  local:"M3 4h18v13H3z M8 21h8 M12 17v4",
  folder:"M2 6a2 2 0 0 1 2-2h5l3 3h8a2 2 0 0 1 2 2v10H2z",
  download:"M12 3v12 M7 10l5 5 5-5 M4 15v5h16v-5",
  settings:"M3 7h5m4 0h9M3 17h10m4 0h4 M12 7a2 2 0 1 1-4 0 2 2 0 1 1 4 0 M17 17a2 2 0 1 1-4 0 2 2 0 1 1 4 0",
  sync:"M4 9a8 8 0 0 1 14-3l2 3m0-6v6h-6 M20 15a8 8 0 0 1-14 3l-2-3m0 6v-6h6",
  unlink:"M3 3l18 18 M10 6l2-2a5 5 0 0 1 7 7l-1 1 M6 10l-2 2a5 5 0 0 0 7 7l1-1",
  arrow:"M9 5l7 7-7 7", up:"M5 15l7-7 7 7", down:"M5 9l7 7 7-7",
  filter:"M3 4h18l-7 9v6l-4 2v-8z",
  grid:"M3 3h7v7H3z M14 3h7v7h-7z M3 14h7v7H3z M14 14h7v7h-7z",
  list:"M3 5h1m4 0h13 M3 12h1m4 0h13 M3 19h1m4 0h13",
  search:"M17 10a7 7 0 1 1-14 0 7 7 0 1 1 14 0 M15 15l6 6",
  refresh:"M20 11a8 8 0 1 1-3-5l3 3 M20 3v6h-6",
  close:"M6 6l12 12 M18 6L6 18", pause:"M8 5v14M16 5v14", play:"M6 4l13 8-13 8z",
  chart:"M4 10v4 M8 6v12 M12 3v18 M16 8v8 M20 10v4"
};
const icon = key => `<svg class="i" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="${paths[key] || paths.session}"/></svg>`;
const labels = {history:"最近场次",video:"直播视频",clip:"高能片段",xml:"弹幕 XML",recap:"战报长图",local:"电脑已下载"};
const types = {...labels,session:"场次信息",ass:"ASS 字幕"};
const size = n => {
  const i = Math.max(0, Math.min(4, Math.floor(Math.log2(n || 1)/10)));
  return `${+(n/1024**i).toFixed(i>2?2:1)} ${["B","KB","MB","GB","TB"][i]}`;
};
const total = rows => size(rows.reduce((sum,f)=>sum+f.size,0));
const clock = n => [Math.floor(n/3600),Math.floor(n/60)%60,Math.floor(n%60)]
  .map(v=>String(v).padStart(2,"0")).slice(n>=3600?0:1).join(":");
const groupBy = (rows,key) => {
  const result = new Map();
  for(const f of rows){
    const k = key(f);
    if(!result.has(k)) result.set(k,[]);
    result.get(k).push(f);
  }
  return result;
};
let tab="phone", info={}, files=[], mode="grid", category="history", streamer="", fresh=false;
let selected=new Set(), collapsed=new Set(), checks=[], byId=new Map(), groups=new Map();
let tx={state:"idle"}, timer, paired="", opening=false, loading=false, editPending=false;
const busy = ()=>["running","paused","stopping"].includes(tx.state);
const editable = f => ["json","xml","mp4","flv"].includes(f.ext);
const rank = f => ["video","clip","xml","recap","session","ass"].indexOf(f.kind);
const title = f => f.room_title || f.group_title.replace(/^.*?_\d+_\d{8}-\d{6}_?/,"") || f.group_title;
const msg = text => {
  clearTimeout(timer);
  $("toast").textContent=text;
  $("toast").hidden=false;
  timer=setTimeout(()=>$("toast").hidden=true,4000);
};
async function api(path,data){
  const response=await fetch("/api/"+path,data===undefined?{}:{
    method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify(data)
  });
  const result=await response.json().catch(()=>({}));
  if(!response.ok) throw Error(result.error || "工作台连接失败，请重新打开");
  return result;
}
window.addEventListener("unhandledrejection",e=>msg(e.reason.message));
function modal(html){
  $("modal").innerHTML=html;
  document.querySelector("dialog").showModal();
}
async function switchTab(name){
  tab=name;
  for(const id of ["phone","record","clip"]) $(id).hidden=id!==tab;
  document.querySelectorAll("nav button").forEach(b=>b.classList.toggle("active",b.dataset.tab===tab));
  if(tab==="record") return loadRecorder();
  if(tab==="clip" && !$("clipEmpty").hidden){
    const recent=await api("clip/recent");
    recent.sort((a,b)=>(b.key==="input")-(a.key==="input") || b.modified-a.modified);
    $("recent").innerHTML=recent.length?"<h3>最近素材</h3>"+recent.map(f=>
      `<button data-recent="${esc(f.key)}"><span class="ellipsis">${esc(f.name==="session.json"?f.session+" · "+f.name:f.name)}</span>${icon("arrow")}</button>`).join(""):"";
  }
}
function showPair(){
  const {address,code,ips,ip}=info;
  if(paired===address && $("nic").childElementCount) return;
  paired=address;
  $("pin").textContent=code || "------";
  $("codeImage").innerHTML=code?`<img width="232" height="232" alt="手机配对二维码" src="/api/phone/qr?v=${Date.now()}">`:"请连接局域网后刷新";
  $("nic").innerHTML=ips.map(a=>`<option ${ip===a?"selected":""}>${esc(a)}</option>`).join("") || "<option>未找到可用网卡</option>";
  $("address").textContent=address?"配对地址  "+address:"请检查 Wi-Fi 和防火墙设置";
}
function overview(){
  const s=info.status;
  const live=s.recording_rooms?.filter(r=>r.live).length || 0;
  const gb=n=>(n/1e9).toFixed(1).replace(/\.0$/,"");
  const storage=s.storage_total_bytes?`已用 ${gb(s.storage_used_bytes)} / ${gb(s.storage_total_bytes)} GB`:"手机未提供存储信息";
  const count=files.filter(f=>!f.downloaded).length;
  const account=s.has_cookie?"已配置"+(s.cookie_user?" · "+s.cookie_user:""):"未配置";
  const config=s.configured_rooms_count==null?"旧版手机暂不支持":"已配置 "+s.configured_rooms_count+" 个房间 · 原画账号"+account;
  $("overview").innerHTML=`
    <div class="overview device">
      <div class="row"><h2 class="ellipsis" title="${esc(s.device)}">${esc(s.device)}</h2><span class="pill online">局域网已连接</span></div>
      <p>${storage}</p><progress value="${+s.storage_used_bytes||0}" max="${+s.storage_total_bytes||1}"></progress>
      <div class="buttons row"><button class="outline" id="history">${icon("history")}传输记录</button>
      <button class="icon" title="断开连接" aria-label="断开连接" id="disconnect">${icon("unlink")}</button></div>
    </div>
    <button class="overview" data-op="sync" title="${esc(config)}">
      <span class="feature mint">${icon("sync")}</span><span class="corner">${icon("arrow")}</span>
      <h3>同步配置与账号</h3><p>${esc(config)}</p>
    </button>
    <button class="overview" data-tab="record">
      <span class="feature">${icon("local")}</span><span class="corner">${icon("arrow")}</span>
      <h3>电脑接力开录</h3><p>${live?"手机正在录制 "+live+" 场":"手机暂无录制中的场次"}</p>
    </button>
    <button class="overview ${fresh?"chosen":""}" data-act="fresh">
      <span class="feature pink">${icon("filter")}</span><span class="corner">${icon("arrow")}</span>
      <h3>筛选未下载新素材</h3><p>${count} 项素材尚未下载</p>
    </button>`;
}
function side(){
  const people=groupBy(files,f=>f.streamer);
  const button=(name,key,count,active,mark)=>`<button class="side ${active?"active":""}" data-side="${key}" title="${esc(name)}">
    ${mark}<span>${esc(name)}</span><small>${count}</small></button>`;
  $("categories").innerHTML=Object.entries(labels).map(([key,label])=>{
    const count=key==="history"?groups.size:files.filter(f=>key==="local"?f.downloaded:f.kind===key).length;
    return button(label,key,count,category===key && !streamer,icon(key));
  }).join("")+(people.size?'<div class="divider">按主播筛选</div>':"")+
    [...people].map(([name,rows],i)=>button(name,"person"+i,rows.length,streamer===name,
      `<b class="marker">${esc(Array.from(name)[0])}</b>`)).join("");
}
function checkbox(rows,label){
  const index=checks.push(rows)-1;
  return `<input type="checkbox" data-check="${index}" aria-label="${esc(label)}">`;
}
function poster(f){
  const thumb=f.has_thumb && info.status.protocol_version>=3;
  const text=f.ext==="xml" && f.danmaku_count!=null?Number(f.danmaku_count).toLocaleString()+" 条":
    ["mp4","flv"].includes(f.ext) && f.duration_sec?clock(f.duration_sec):"";
  return `<div class="poster ${esc(f.ext)}">${icon(f.ext==="xml"?"chart":f.kind)}
    ${thumb?`<img loading="lazy" alt="" src="/api/phone/thumb/${f.id}">`:""}
    <span class="badge">${esc(f.ext.toUpperCase())}</span>
    ${f.downloaded?'<span class="badge saved">已下载</span>':""}
    ${text?`<span class="badge duration">${esc(text)}</span>`:""}</div>`;
}
const bytes=f=>f.kind==="session" && !f.size?"场次清单":size(f.size);
function card(f){
  const extra=mode==="list"?`<span class="rowTitle sub">${esc(title(f))}</span><span class="sub">${bytes(f)}</span>
    <span class="${f.downloaded?"success":"sub"}">${f.downloaded?"已下载":"未下载"}</span>`:
    `<div class="meta">${bytes(f)}</div>`;
  return `<div class="item" data-id="${f.id}" tabindex="0" title="${esc(f.name)} · 双击预览">
    ${checkbox([f],f.name)}${poster(f)}<div class="fileName">${esc(f.name)}</div>${extra}</div>`;
}
function render(){
  if(!info.connected) return;
  overview();
  side();
  checks=[];
  const term=$("search").value.trim().toLowerCase();
  const visible=files.filter(f=>(!fresh || !f.downloaded) && (!streamer || streamer===f.streamer)
    && (category==="history" || (category==="local"?f.downloaded:f.kind===category))
    && [f.streamer,f.group_title,f.name,f.room_title].join(" ").toLowerCase().includes(term));
  $("filters").innerHTML=`<label class="check">${checkbox(visible,"全选")}全选</label>
    <button class="chip ${fresh?"active":""}" data-act="fresh">仅看未下载</button>
    <div class="summary">共 ${visible.length} 项 · ${total(visible)}</div>`;
  for(const key of ["grid","list"]) $(key).classList.toggle("active",mode===key);
  const today=new Date(), yesterday=new Date();
  yesterday.setDate(today.getDate()-1);
  const date=d=>d.toLocaleDateString("zh-CN",{year:"numeric",month:"long",day:"numeric"});
  const sessions=[...groupBy(visible,f=>f.group_key)].map(([key,rows])=>({
    key,rows,time:Math.max(...groups.get(key).map(f=>f.modified_ms))
  })).sort((a,b)=>b.time-a.time);
  const days=groupBy(sessions,s=>date(new Date(s.time)));
  $("timeline").innerHTML=[...days].map(([day,sets])=>{
    const relative=day===date(today)?"今天":day===date(yesterday)?"昨天":"";
    return `<div class="date"><div class="day">${checkbox(sets.flatMap(s=>s.rows),day)}
      ${relative || day}${relative?`<small>${day}</small>`:""}</div>`+
      sets.map(({key,rows})=>{
        const full=groups.get(key), first=full[0], fold=collapsed.has(key);
        const name=[...new Set([first.streamer,title(first)])].join(" · ");
        const table=mode==="list"?'<div class="columns"><span></span><span>预览</span><span>文件名</span><span>场次</span><span>大小</span><span>状态</span></div>':"";
        return `<div class="group">${checkbox(full,"整场下载 · "+name)}<strong title="${esc(name)}">${esc(name)}</strong>
          <span class="sub">${full.length} 项 · ${total(full)}</span>
          <button data-fold="${key}" aria-label="${fold?"展开":"收起"}">${icon(fold?"down":"up")}</button></div>
          ${fold?"":`<div class="${mode}">${table}${rows.sort((a,b)=>rank(a)-rank(b)).map(card).join("")}</div>`}`;
      }).join("")+"</div>";
  }).join("") || '<div class="empty">没有符合条件的素材</div>';
  updateChecks();
}
function updateChecks(){
  document.querySelectorAll("[data-check]").forEach(input=>{
    const rows=checks[input.dataset.check], count=rows.filter(f=>selected.has(f.id)).length;
    input.checked=count>0 && count===rows.length;
    input.indeterminate=count>0 && count<rows.length;
    input.closest(".item")?.classList.toggle("selected",input.checked);
  });
  drawer();
}
function drawer(){
  const rows=files.filter(f=>selected.has(f.id));
  const pct=tx.total?Math.floor(tx.done/tx.total*100):0;
  const title={idle:"等待传输",paused:"已暂停",cancelled:"已取消 · 已保留断点",stopping:"正在取消",
    error:tx.error,complete:"传输完成",running:tx.name || "等待传输"}[tx.state];
  const filePct=tx.file_total?Math.floor(tx.file_done/tx.file_total*100):0;
  const status=busy()?`${tx.index}/${tx.count} · 单项 ${filePct}% · ${title}`:title;
  $("destination").innerHTML=`<strong>已选 ${rows.length} 项 · ${total(rows)}</strong>
    <div class="row">${icon("folder")}<span class="ellipsis" title="${esc(info.folder)}">${esc(info.folder)}</span>
    <button class="link" data-act="folder" ${busy()?"disabled":""}>更改</button></div>`;
  $("progress").innerHTML=`<div class="row"><span class="ellipsis" title="${esc(status)}">${esc(status)}</span>
    <span>${tx.state==="running"?((tx.speed||0)/1048576).toFixed(1)+" MB/s · ":""}总计 ${pct}%</span></div>
    <progress value="${pct}" max="100" title="${size(tx.done||0)} / ${size(tx.total||0)}"></progress>`;
  const buttons=`${busy() && tx.state!=="stopping"?`<button class="outline" data-act="${tx.state==="paused"?"resume":"pause"}">
    ${tx.state==="paused"?icon("play")+"继续":icon("pause")+"暂停"}</button><button data-act="cancel">取消</button>`:""}
    <button class="outline" data-act="open">打开目录</button><button class="outline" data-act="load">${icon("clip")}载入剪辑</button>`;
  if($("actions").dataset.state!==tx.state){
    $("actions").innerHTML=buttons;
    $("actions").dataset.state=tx.state;
  }
  $("download").disabled=$("toClip").disabled=busy();
}
function preview(f){
  modal(`<h3>${esc(f.name)}</h3>${poster(f)}<p>${esc(f.streamer)} · ${esc(title(f))}</p>
    <p>${esc(types[f.kind])} · ${bytes(f)} · ${new Date(f.modified_ms).toLocaleString()}</p>
    <p>${[f.duration_sec!=null?"时长 "+clock(f.duration_sec):"",f.danmaku_count!=null?"弹幕 "+Number(f.danmaku_count):"",
    f.sc_count!=null?"醒目留言 "+Number(f.sc_count):""].filter(Boolean).join(" · ")}</p>
    ${editable(f) && f.downloaded?`<button class="primary" data-load="${f.id}">载入剪辑</button>`:""}`);
}
function loadSelection(rows){
  const target=rows.filter(f=>f.downloaded && editable(f)).sort((a,b)=>
    ["json","xml","mp4","flv"].indexOf(a.ext)-["json","xml","mp4","flv"].indexOf(b.ext))[0];
  return target?openClip({id:target.id}):switchTab("clip");
}
async function transfer(){
  const previous=tx;
  tx=await api("transfer");
  if(tx.state==="error" && previous.state!=="error") msg(tx.error);
  if(["error","cancelled","stopping"].includes(tx.state)) editPending=false;
  let changed=false;
  for(const key of tx.completed || []){
    const f=byId.get(key);
    if(f && !f.downloaded && !previous.completed?.includes(key)){
      f.downloaded=true;
      changed=true;
    }
  }
  if(changed) render();
  else if(previous.state!==tx.state || busy()) drawer();
  if(tx.state==="complete" && editPending){
    editPending=false;
    await loadSelection(files.filter(f=>tx.completed.includes(f.id)));
  }
}
async function start(edit){
  if(!selected.size) return msg("请先勾选要下载的素材");
  if(busy()) return;
  const ids=new Set(selected);
  if(edit){
    for(const id of selected){
      const f=byId.get(id);
      for(const sibling of groups.get(f.group_key)) if(editable(sibling)) ids.add(sibling.id);
    }
    if(!files.some(f=>ids.has(f.id) && editable(f))) return msg("请选择含 XML 或视频的场次");
  }
  await api("transfer/start",{ids:[...ids],edit});
  editPending=edit;
  await transfer();
}
async function refresh(){
  if(loading) return;
  loading=true;
  try{
    const rows=await api("phone/index");
    files=rows.map(f=>({...f,ext:f.name.split(".").pop().toLowerCase(),
      streamer:f.streamer || f.group_title.split("_")[0] || "未知主播"}));
    groups=groupBy(files,f=>f.group_key);
    byId=new Map(files.map(f=>[f.id,f]));
    selected=new Set([...selected].filter(id=>byId.has(id)));
    if(!files.some(f=>f.streamer===streamer)) streamer="";
    render();
  } finally { loading=false; }
}
async function status(){
  const was=info;
  info=await api("phone/status");
  $("connection").classList.toggle("online",info.connected);
  $("connection").textContent=info.connected?"手机已连接":"等待连接";
  $("settings").title="保存目录 · "+info.folder;
  $("library").hidden=!info.connected;
  $("pairing").hidden=info.connected;
  if(!info.connected){
    if(was.connected){
      files=[]; selected.clear(); collapsed.clear(); byId.clear(); groups.clear();
      category="history"; streamer=""; fresh=false; $("search").value="";
    }
    showPair();
  } else if(!was.connected){
    await refresh();
    await transfer();
  } else if(JSON.stringify(was.status)!==JSON.stringify(info.status)) overview();
  if(!was.folder && info.initial) await openClip({key:"input"});
}
async function poll(){
  try {
    await status();
    if(info.connected && busy()) await transfer();
  } catch(e){ msg(e.message); }
  finally { setTimeout(poll,busy()?500:info.connected?2500:750); }
}
async function pair(ip){
  await api("phone/pair",{ip});
  paired=null;
  await status();
}
async function folder(){
  const changed=await api("system/pick-dir",{});
  info.folder=changed.folder;
  if(info.connected) await refresh();
  if(tab==="clip") await switchTab("clip");
  msg("保存至 "+changed.folder);
}
document.addEventListener("error",e=>{
  if(e.target.matches?.(".poster img")) e.target.remove();
},true);
document.addEventListener("change",e=>{
  const input=e.target;
  if(input.id==="nic") return pair(input.value);
  if(!input.matches("[data-check]")) return;
  for(const f of checks[input.dataset.check]){
    if(input.checked) selected.add(f.id);
    else selected.delete(f.id);
  }
  updateChecks();
});
document.addEventListener("click",async e=>{
  const el=e.target.closest("button");
  if(!el){
    const item=e.target.closest(".item");
    if(item && !e.target.matches("input") && e.detail===1) item.querySelector("input").click();
    return;
  }
  const d=el.dataset;
  if(d.tab) return switchTab(d.tab);
  if(d.recent) return openClip({key:d.recent});
  if(d.load) return openClip({id:d.load});
  if(d.side){
    streamer=d.side.startsWith("person")?[...new Set(files.map(f=>f.streamer))][+d.side.slice(6)]:"";
    category=streamer?"history":d.side;
    if(category==="local") fresh=false;
    $("timeline").scrollTop=0;
    return render();
  }
  if(d.fold){
    if(collapsed.has(d.fold)) collapsed.delete(d.fold); else collapsed.add(d.fold);
    return render();
  }
  switch(d.act || el.id){
    case "fresh":
      fresh=!fresh;
      if(category==="local") category="history";
      return render();
    case "grid":case "list":mode=el.id;return render();
    case "download":case "toClip":return start(el.id==="toClip");
    case "pause":case "resume":case "cancel":
      await api("transfer/"+d.act,{});
      return transfer();
    case "folder":case "settings":return folder();
    case "open":return api("system/open-dir",{});
    case "pickFile":return openClip({pick:true});
    case "load":return loadSelection(files.filter(f=>selected.size?selected.has(f.id):tx.completed?.includes(f.id)));
    case "refreshPair":return pair(info.ip || undefined);
    case "refresh":return refresh();
    case "disconnect":
      if(busy() && !confirm("传输尚未完成，是否保留断点并断开连接？")) return;
      await api("phone/disconnect",{});
      return status();
    case "history":
      return modal("<h3>传输记录</h3>"+(tx.history?.map(f=>`<div class="history"><span>${esc(f.name)}</span><small>${size(f.size)}</small></div>`).join("") || "<p>本次连接暂无传输记录</p>"));
  }
});
$("timeline").ondblclick=e=>{
  const item=e.target.closest(".item");
  if(item) preview(byId.get(item.dataset.id));
};
$("timeline").onkeydown=e=>{
  if(e.key==="Enter" && e.target.dataset.id) preview(byId.get(e.target.dataset.id));
};
$("search").oninput=render;
for(const [id,key,text] of [["settings","settings"],["glass","search"],["download","download","下载所选到电脑"],
  ["toClip","clip","下载并进入剪辑"],["grid","grid"],["list","list"],["refresh","refresh"],
  ["refreshPair","refresh","刷新"],["scissors","clip"]]){
  $(id).innerHTML=icon(key)+(text||"");
}
document.querySelector(".close").innerHTML=icon("close");
document.querySelector(".close").onclick=()=>document.querySelector("dialog").close();
switchTab("phone");
window.addEventListener("DOMContentLoaded",poll);

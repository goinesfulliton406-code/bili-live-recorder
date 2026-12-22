"use strict";
Object.assign(paths,{
  plus:"M12 4v16 M4 12h16",stop:"M5 5h14v14H5z",
  mark:"M6 3h12v18l-6-5-6 5z", delete:"M4 6h16M9 6V3h6v3M6 6l1 15h10l1-15M10 10v7m4-7v7",
  phone:"M6 2h12v20H6z M11 18h2",lock:"M5 10h14v11H5zM8 10V7a4 4 0 1 1 8 0v3M12 14v3",
  account:"M16 8a4 4 0 1 1-8 0 4 4 0 1 1 8 0 M4 21a8 7 0 1 1 16 0",
  disk:"M5 4h14l3 10v6H2v-6z M2 14h20M6 17h2M11 17h1"
});
let rec, refreshing=false, syncBusy=false, followRows=[], selectedRooms=new Set();
const dialogBox=document.querySelector("dialog");
const closeModal=()=>dialogBox.close();
const action=(key,text,glyph,cls="",extra="")=>
  `<button class="${cls}" data-op="${key}" ${extra}>${glyph?icon(glyph):""}${text}</button>`;
const confirmButton=(key,text,glyph="")=>action(key,text,glyph,"primary wide");
function form(title,body){
  modal(`<div class="recForm"><h2>${title}</h2>${body}<div id="formError" role="alert"></div></div>`);
}
dialogBox.addEventListener("close",()=>{$("modal").replaceChildren()});
function notice(text){
  if(dialogBox.open && $("formError")) $("formError").textContent=text;
  else msg(text);
}
for(const [i,glyph] of ["plus","account","refresh","folder"].entries())
  document.querySelectorAll(".tools button")[i].insertAdjacentHTML("afterbegin",icon(glyph));

async function loadRecorder(){
  rec=await api("recorder/status");
  const a=rec.account;
  $("loginPill").innerHTML=icon("account")+`<span class="ellipsis">${a.logged_in?"原画已解锁 · "+esc(a.uname):"未登录"}</span>`;
  $("loginPill").classList.toggle("mint",a.logged_in);
  if(tab!=="record") return;
  const rows=rec.rooms, p=rec.prefs;
  const sum=k=>rows.reduce((v,r)=>v+(r[k]||0),0);
  const metrics=[
    ["chart","直播中",rows.filter(r=>r.live_status===1).length],
    ["local","监控房间",rows.filter(r=>r.monitoring).length],
    ["xml","累计弹幕",(rec.total_danmaku??sum("danmaku_count")).toLocaleString()],
    ["disk","已写体积 / 磁盘剩余",size(rec.total_video_bytes??sum("video_bytes"))+" / "+size(rec.disk_free_bytes)]
  ];
  const quality=({10000:"原画",400:"蓝光",250:"超清"})[p.video_quality_qn]||("清晰度 "+p.video_quality_qn);
  const params=p.record_video?(p.record_danmaku?"弹幕 + ":"")+quality+" "+p.video_format.toUpperCase()+" · "+size(p.video_split_mb*1048576)+" 分段":"仅弹幕 · XML";
  const user=a.logged_in?(a.source==="phone"?"已继承手机账号":"已登录")+" · "+esc(a.uname)+" · 原画":"未登录 · 设置账号";
  $("console").innerHTML=`<div class="row controls">
    ${rec.running?action("stop","停止监控","stop","pink"):action("start","开始全部监控","play","primary")}
    ${action("prefs",params,"settings","controlPill")}
    ${action("account",'<span class="ellipsis">'+user+'</span>',"account","controlPill "+(a.logged_in?"mint":""))}
    </div><div class="measure">${metrics.map(([g,l,n])=>`<div class="row"><span class="feature">${icon(g)}</span><div><small>${l}</small><strong>${n}</strong></div></div>`).join("")}</div>`;
  $("rooms").innerHTML=rows.map(roomCard).join("")||`<div class="panel empty"><h3>还没有监控房间</h3><p>添加房间号、从关注导入，或从手机同步。</p>${action("sync","从手机同步","sync","outline")}</div>`;
  $("finished").innerHTML=`<h3 class="row">${icon("history")}最近完成</h3>${rec.recent_sessions.length?
    rec.recent_sessions.map(f=>action("recent",`<span class="ellipsis">${esc(f.name)}</span>${icon("arrow")}`,"clip","",`data-key="${esc(f.key)}" title="打开切片工具"`)).join(""):"<small>录制完成后，可在这里打开切片工具</small>"}`;
}
function roomCard(r,i){
  const id=+r.room_id, phone=r.phone_recording;
  const status=phone?"手机录制中":r.recording_video?"录制中":r.recording?(rec.prefs.record_danmaku?"录制弹幕":"等待视频"):r.monitoring?"待机轮询":r.enabled?"待启动":"已停用";
  const cover=/^https:\/\/[\w.-]+\.(hdslb|biliimg)\.com\//i.test(r.cover_url)?`<img src="${esc(r.cover_url)}" alt="">`:"";
  const stat=[["时长",clock(r.duration_sec)],["弹幕",r.danmaku_count.toLocaleString()],["体积",size(r.video_bytes)],["码率",r.bitrate_kbps+" kb/s"]];
  return `<div class="panel room ${phone?"fromPhone":""}" data-room="${id}">
    <div class="roomCover tone${i%4}">${icon("chart")}${cover}
      <span class="state ${phone?"onPhone":r.recording?"onAir":""}">${phone?icon("phone"):""}${status}</span>
      ${r.recording_video?`<span class="volume">第 ${r.segment_count} 卷</span>`:""}
    </div>
    <div class="roomBody">
      <div class="row"><h3 class="ellipsis">${esc(r.alias)}</h3><small>${id}</small>
      ${r.configured?`<button data-op="toggle" role="switch" aria-label="启用监控" aria-checked="${r.enabled}"></button>`:""}</div>
      <p class="ellipsis" title="${esc(r.title)}">${esc(r.error||r.title||(r.monitoring?"等待主播开播":"暂无直播信息"))}</p>
      <div class="numbers">${stat.map(([l,n])=>`<div><small>${l}</small><b>${n}</b></div>`).join("")}</div>
      <div class="row quick">
        ${phone?action("handoff","接力到电脑","local","pink"):action("bookmark","打点","mark","outline",r.recording?"":"disabled")+action("split","截断","clip","outline",r.recording_video?"":"disabled")}
        ${r.configured?action("remove","删除","delete"):""}
      </div>
    </div></div>`;
}
function syncForm(){
  if(!info.connected){closeModal();switchTab("phone");return msg("请先连接手机")}
  if(info.status?.full_library===false) return notice("请使用全部录播共享模式连接");
  if(syncBusy) return waiting();
  const cookie=info.status?.has_cookie;
  form("同步配置与账号",`<p>选择要从手机同步到这台电脑的内容。</p>
    <div class="options">
      <label><input type="checkbox" id="wantRooms" checked>监控直播间 <small>${info.status?.configured_rooms_count??0} 个</small></label>
      <label><input type="checkbox" id="wantCookie" ${cookie?"checked":"disabled"}>B 站登录态 Cookie（端到端加密）${cookie?"":"<small>手机未登录</small>"}</label>
    </div>
    <h4>房间列表处理方式</h4>
    <label><input type="radio" name="merge" checked value="merge">智能合并（保留电脑原有房间）</label>
    <label><input type="radio" name="merge" value="overwrite">以手机列表为准覆盖</label>
    <p class="hint">${icon("lock")}需在手机确认。登录态将保存在本机的 cookie.txt。</p>
    ${confirmButton("sendSync","发起加密同步","sync")}`);
}
function waiting(){
  form("等待手机确认",'<div id="waiting" class="center"><span class="feature mint">'+icon("phone")+'</span><p>请在手机弹窗中点击「确认加密同步」…</p><small>请求将在 90 秒后失效</small></div>');
}
async function sendSync(){
  const data={want_rooms:$("wantRooms").checked,want_cookie:$("wantCookie").checked,
    merge_mode:document.querySelector('input[name="merge"]:checked').value};
  await api("sync/start",data);
  syncBusy=true;
  if($("wantRooms")) waiting();
  try{
    for(;;){
      const result=await api("sync/state");
      if(result.state==="pending"){await new Promise(resolve=>setTimeout(resolve,850));continue}
      const ok=result.state==="approved";
      const text=ok?`新增 ${result.rooms_added} 个房间，共 ${result.rooms_total} 个`:result.state==="denied"?"手机已拒绝同步":"请求已过期，请重试";
      if($("waiting")) form(ok?"同步完成":"同步未完成",`<p>${text}</p>${result.cookie_synced?
        `<span class="tag mint">${result.uname?"原画已解锁 · "+esc(result.uname):"登录态已保存，验证未通过"}</span>`:""}${confirmButton("done","完成")}`);
      else msg(text);
      await loadRecorder();
      break;
    }
  } finally {syncBusy=false}
}
function params(){
  const p=rec.prefs;
  const choices=(id,list,value)=>`<select id="${id}">${list.map(([v,l])=>`<option value="${v}" ${v===value?"selected":""}>${l}</option>`).join("")}</select>`;
  form("录制参数",`<p>参数将在下次开录时生效。</p>
    <label>录制模式${choices("tracks",[["xml","仅弹幕"],["both","音画同录 + 弹幕"],["video","仅视频与声音"]],p.record_video?(p.record_danmaku?"both":"video"):"xml")}</label>
    <label>视频质量${choices("qn",Array.from(new Map([[10000,"原画 10000"],[400,"蓝光"],[250,"超清"],...([10000,400,250].includes(p.video_quality_qn)?[]:[[p.video_quality_qn,"清晰度 "+p.video_quality_qn]])])),p.video_quality_qn)}</label>
    <label>文件格式${choices("format",[["flv","FLV"],["mp4","MP4（结束后无损转封装）"]],p.video_format)}</label>
    <label>分段大小（MB）<input type="number" id="splitMB" min="1" max="102400" value="${+p.video_split_mb}"></label>
    <h4>录播目录</h4><div class="row"><input id="outputDir" value="${esc(p.output_dir)}">${action("choose","选择","folder","outline")}</div>
    ${confirmButton("savePrefs","保存参数")}`);
}
function account(){
  form("B 站账号",`<p>${rec.account.logged_in?"已登录 · "+esc(rec.account.uname):"登录后可导入关注，并按账号权限获取原画。"}</p>
    ${action("sync","从手机同步","sync","outline wide")}
    ${action("manual","手动设置 Cookie","lock","outline wide")}
    ${action("logout","退出登录","","wide")}`);
}
async function roomDialog(follow=false){
  form("添加直播间",`<div class="segments addTabs">${action("add","手动输入","",follow?"":"active")}${action("follow","从 B 站关注导入","",follow?"active":"")}</div>`+
    (follow?`<label class="search">${icon("search")}<input type="search" id="findRoom" placeholder="搜索主播、房间号或分区"></label>
      <div id="followList"><p>正在读取关注列表…</p></div>${confirmButton("batch","导入已选（0）")}`:
      `<h4>房间号或直播链接</h4><input id="rid" placeholder="例如 123456 或 https://live.bilibili.com/123456">
      <h4>备注名（可选）</h4><input id="alias" maxlength="80" placeholder="主播昵称">${confirmButton("addOne","添加直播间","plus")}`));
  if(!follow) return $("rid").focus();
  const list=$("followList");
  selectedRooms.clear();
  followRows=[];
  const btn=document.querySelector('[data-op="batch"]');
  btn.disabled=true;
  try{
    const rows=await api("recorder/following");
    if(list!==$("followList")) return;
    followRows=rows;
    const existing=new Set(rec.rooms.filter(r=>r.configured).map(r=>r.room_id));
    const draw=()=>{
      const query=$("findRoom").value.toLowerCase().trim();
      list.innerHTML=followRows.filter(r=>[r.uname,r.room_id,r.area_name,r.title].join(" ").toLowerCase().includes(query)).map((r,i)=>{
        const id=+r.room_id, exists=existing.has(id), live=r.live_status===1;
        return `<label class="followItem ${exists?"exists":""}"><input type="checkbox" value="${id}" ${exists?"disabled":selectedRooms.has(id)?"checked":""}>
          <span class="avatar tone${i%4}">${esc(Array.from(r.uname||"播")[0])}</span>
          <div><strong class="ellipsis">${esc(r.uname)}</strong><small>${id} · ${esc(r.area_name||"其他")}</small></div>
          <span class="tag ${live&&!exists?"pink":""}">${exists?"已添加":live?"直播中":"未开播"}</span></label>`;
      }).join("")||"<p>没有符合条件的直播间</p>";
    };
    $("findRoom").oninput=draw;
    list.onchange=e=>{
      const id=+e.target.value;
      if(e.target.checked) selectedRooms.add(id);else selectedRooms.delete(id);
      btn.textContent=`导入已选（${selectedRooms.size}）`;
      btn.disabled=!selectedRooms.size;
    };
    draw();
  }catch(e){if(list===$("followList"))list.innerHTML="<p>请先在电脑端登录 B 站。</p>"+action("account","设置账号","account","outline");throw e}
}
document.addEventListener("click",async event=>{
  const b=event.target.closest("[data-op]");
  if(!b||b.disabled) return;
  const op=b.dataset.op, id=+b.closest("[data-room]")?.dataset.room;
  const post=(path,data={})=>api("recorder/"+path,data);
  b.disabled=true;
  try{
    let text="";
    switch(op){
      case "done":return closeModal();
      case "sync":return syncForm();
      case "sendSync":return await sendSync();
      case "prefs":return params();
      case "choose":{const r=await post("pick-dir");if(r.folder&&$("outputDir"))$("outputDir").value=r.folder;return}
      case "savePrefs":
        await post("prefs",{record_danmaku:$("tracks").value!=="video",record_video:$("tracks").value!=="xml",
          video_quality_qn:+$("qn").value,video_format:$("format").value,video_split_mb:+$("splitMB").value,output_dir:$("outputDir").value});
        text="录制参数已保存";break;
      case "account":return account();
      case "manual":return form("手动设置 Cookie",'<p>仅保存在本机 cookie.txt，请勿向他人分享。</p><input type="password" id="secret" autocomplete="off" placeholder="粘贴 B 站 Cookie">'+confirmButton("saveCookie","保存并验证"));
      case "saveCookie":{
        const cookie=$("secret").value.trim();$("secret").value="";
        const user=await post("cookie/set",{cookie});text=user.logged_in?"已登录 · "+user.uname:"已保存，登录验证未通过";break;
      }
      case "logout":await post("cookie/clear");text="已清除本机登录态";break;
      case "add":case "follow":return await roomDialog(op==="follow");
      case "addOne":text=(await post("rooms/add",{room_id_or_url:$("rid").value,alias:$("alias").value})).rooms_added?"已添加直播间":"房间已存在";break;
      case "batch":{
        const rooms=followRows.filter(r=>selectedRooms.has(r.room_id));
        const r=await post("following-import",{rooms});text=`已导入 ${r.rooms_added} 个直播间`;break;
      }
      case "start":case "stop":case "open-dir":await post(op);break;
      case "refresh":text=(await post(op)).failed?"部分直播间刷新失败":"已刷新状态";break;
      case "toggle":await post("rooms/toggle",{room_id:id,enabled:b.getAttribute("aria-checked")!=="true"});break;
      case "remove":if(!confirm("移除此直播间并结束其监控？已录文件将保留。"))return;await post("rooms/remove",{room_id:id});break;
      case "bookmark":case "split":await post(op,{room_id:id});text=op==="split"?"将在下一个关键帧截断":"已添加打点";break;
      case "handoff":{
        msg("正在等待电脑收到视频关键帧…");
        const r=await api("phone/handoff",{room_id:id});
        text=r.stopped?"接力成功，手机已停录":"电脑已开录，请检查手机状态";await status();break;
      }
      case "recent":await openClip({key:b.dataset.key});return;
      default:return;
    }
    if(b.closest("dialog"))closeModal();
    if(text)msg(text);
    await loadRecorder();
  }catch(e){notice(e.message)}
  finally{b.disabled=false}
});
document.addEventListener("error",e=>{if(e.target.matches?.(".roomCover img")) e.target.remove()},true);
async function refreshRecorder(){
  if(!refreshing && (!rec || tab==="record" || !rec.account.logged_in)){
    refreshing=true;
    try{await loadRecorder()}catch(e){if(tab==="record")msg(e.message)}
    finally{refreshing=false}
  }
  setTimeout(refreshRecorder,tab==="record"?2000:6000);
}
refreshRecorder();

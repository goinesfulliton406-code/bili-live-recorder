"use strict";
Object.assign(paths,{copy:"M8 8h12v13H8z M16 5V3H4v13h1"});
for(const el of document.querySelectorAll("[data-glyph]")) el.insertAdjacentHTML("afterbegin",icon(el.dataset.glyph));

let material, cuts=[], hits=[], burnTimer, burning=false, lastBurn=false;
const checkedCuts=()=>cuts.filter(c=>c.checked);
const postClip=(name,data={})=>api("clip/"+name,{uid:material?.uid,...data});
const fmtSec=n=>{
  const ms=Math.round(n*1000);
  const fraction=String(ms%1000).padStart(3,"0").replace(/0+$/,"");
  return clock(Math.floor(ms/1000))+(fraction?"."+fraction:"");
};
const parseSec=value=>{
  const fields=value.trim().split(":");
  if(fields.length>3 || fields.some((x,i)=>!/^(\d+)(\.\d+)?$/.test(x) || (i && +x>=60))) return NaN;
  return fields.reduce((n,x)=>n*60+Number(x),0);
};
function cutRange(){
  const start_sec=parseSec($("cutStart").value),end_sec=parseSec($("cutEnd").value);
  if(!(end_sec>start_sec)) throw Error("请填写有效起止时间，终点须晚于起点");
  return {start_sec,end_sec};
}
function options(){
  return {font_size:$("fontSize").valueAsNumber,lanes:$("lanes").valueAsNumber,
    offset:$("offset").valueAsNumber,emotes:$("emotes").checked,sc:$("showSC").checked,hide_pure:$("hidePure").checked};
}
async function openClip(data){
  if(opening) return;
  opening=true;
  try{
    if(dialogBox.open) closeModal();
    const m=await api("clip/load",data);
    if(!m.loaded) return;
    const extras=cuts.filter(c=>c.extra && (data.preset || c.source)).map(c=>
      c.source===m.xml?{...c,source:""}:c);
    material=m;
    $("clipEmpty").hidden=true;
    $("workbench").hidden=false;
    await switchTab("clip");
    $("clipTitle").textContent=[m.user,m.title].filter(Boolean).join(" · ");
    $("clipTitle").title=m.path;
    $("badges").innerHTML=[["XML",m.xml],["视频",m.video],["场次清单",m.manifest]].map(([label,file])=>
      file?`<span title="${esc(file===true?m.path:file)}">${label}</span>`:label!=="场次清单"?`<button data-clip="pair">+ 关联${label}</button>`:"").join("");
    for(const b of document.querySelectorAll(".material .segments button")) b.classList.toggle("active",b.dataset.clip===m.preset);
    $("clipStats").textContent=`${clock(m.duration)}　·　${m.stats.danmaku.toLocaleString()} 条弹幕　·　${m.stats.sc} 条 SC`;
    $("ffmpeg").textContent=m.ffmpeg?"FFmpeg 就绪":"未找到 FFmpeg";
    $("ffmpeg").classList.toggle("online",m.ffmpeg);
    $("offset").value=m.offset;
    cuts=[...m.highlights,...m.bookmarks].map((c,i)=>({...c,rank:i+1,checked:!c.warning||!m.video})).concat(extras);
    renderCuts();
    selectCut(cuts[0]||{start_sec:0,end_sec:m.duration});
    await burnStatus();
  } finally { opening=false; }
}
function renderCuts(){
  $("moments").innerHTML=cuts.map((c,i)=>`<div class="row moment" title="${esc(c.warning||c.source||c.title)}">
    <input type="checkbox" aria-label="勾选${esc(c.title)}" data-cut="${i}" ${c.checked?"checked":""}>
    <button data-select="${i}"><b>${c.manual?icon("mark"):String(c.rank).padStart(2,"0")}</b>
    <strong class="ellipsis">${esc(c.title)}</strong><time>${fmtSec(c.start_sec)} – ${fmtSec(c.end_sec)}</time>
    <span class="ellipsis ${c.warning?"warn":""}">${esc(c.warning||(c.extra?(c.source?"跨场":"自选"):c.manual?"手动打点":c.danmaku_count+" 条弹幕"))}</span></button>
    ${c.extra?`<button data-remove="${i}" aria-label="移除">${icon("close")}</button>`:""}</div>`).join("") ||
    `<p>${material.xml?"暂无高能时刻，点击曲线或填写区间加入队列":"已载入视频，请关联 XML 以分析弹幕"}</p>`;
  countCuts();
}
function countCuts(){
  const n=checkedCuts().length;
  $("clipCount").textContent=`已勾选 ${n} / ${cuts.length}`;
  $("checkAll").textContent=n===cuts.length && n?"取消全选":"全选";
  for(const b of document.querySelectorAll("#workbench [data-clip]")){
    const op=b.dataset.clip;
    b.disabled=(["edl","copy","batch"].includes(op) && !n) ||
      (["batch","burn"].includes(op) && (burning||!material.ffmpeg)) ||
      (op==="burn" && !material.video) || (!material.xml && !["pick","pair","tk"].includes(op));
  }
}
function selectCut(c){
  $("cutStart").value=fmtSec(c.start_sec);
  $("cutEnd").value=fmtSec(c.end_sec);
  updateCurve();
}
function updateCurve(){
  if(!material || tab!=="clip") return;
  const a=parseSec($("cutStart").value),b=parseSec($("cutEnd").value);
  document.querySelectorAll(".moment").forEach((el,i)=>{
    const c=cuts[i];
    el.classList.toggle("chosen",!c.source && Math.abs(a-c.start_sec)<.001 && Math.abs(b-c.end_sec)<.001);
  });
  const canvas=$("curve"), ratio=window.devicePixelRatio||1;
  const w=canvas.clientWidth,h=canvas.clientHeight;
  if(!w||!h)return;
  canvas.width=w*ratio;canvas.height=h*ratio;
  const ctx=canvas.getContext("2d");
  ctx.scale(ratio,ratio);
  const {duration,bins,bucket_sec,sc,chapters,gaps}=material;
  const X=t=>Math.min(w-1,Math.max(1,t/duration*(w-2)+1)),base=h-25,peak=Math.max(...bins,1);
  const line=(x,y,x2,y2,color,width=1)=>{
    ctx.beginPath();ctx.moveTo(x,y);ctx.lineTo(x2,y2);ctx.strokeStyle=color;ctx.lineWidth=width;ctx.stroke();
  };
  ctx.font='12px "Segoe UI"';ctx.fillStyle="#697489";
  const ticks=w<700?4:8;
  for(let i=0;i<=ticks;i++){
    ctx.textAlign=i===0?"left":i===ticks?"right":"center";
    ctx.fillText(clock(Math.round(duration*i/ticks)),X(duration*i/ticks),h-4);
  }
  for(let i=0;i<=3;i++)line(0,base-i*(base-10)/3,w,base-i*(base-10)/3,"#edf0f6");
  for(const g of gaps){
    const x=X(g.start_sec),right=X(g.end_sec);
    ctx.save();ctx.beginPath();ctx.rect(x,6,right-x,base-6);ctx.clip();
    ctx.fillStyle="#f2f4f8";ctx.fillRect(x,6,right-x,base-6);
    for(let u=x;u<right+base;u+=7)line(u,6,u-base,base,"#cfd6e1");
    ctx.restore();
  }
  for(const c of chapters)line(X(c.time_sec),5,X(c.time_sec),base,"#bba6ee",2);
  if(b>a){ctx.fillStyle="#e13b7217";ctx.fillRect(X(a),4,X(b)-X(a),base-4)}
  const grad=ctx.createLinearGradient(0,8,0,base);
  grad.addColorStop(0,"#e13b7266");grad.addColorStop(1,"#e13b720c");
  ctx.beginPath();ctx.moveTo(0,base);
  let x=0,y=base;
  bins.forEach((n,i)=>{
    const nx=X((i+.5)*bucket_sec),ny=base-n/peak*(base-15);
    ctx.quadraticCurveTo(x,y,(x+nx)/2,(y+ny)/2);x=nx;y=ny;
  });
  ctx.lineTo(x,y);ctx.lineTo(w,base);ctx.strokeStyle="#e13b72";ctx.lineWidth=2;ctx.stroke();
  ctx.closePath();ctx.fillStyle=grad;ctx.fill();
  for(const c of sc){
    const sx=X(c.time_sec);
    line(sx,6,sx,20,"#e99916",2);
    ctx.beginPath();ctx.arc(sx,6,3,0,2*Math.PI);ctx.fillStyle="#f4aa23";ctx.fill();
  }
  if(b>a)for(const t of [a,b])line(X(t),4,X(t),base,"#d92c67",1.5);
}
new ResizeObserver(updateCurve).observe($("plot"));
for(const id of ["cutStart","cutEnd"]) $(id).oninput=updateCurve;
const point=e=>Math.min(material.duration,Math.max(0,e.offsetX/$("curve").clientWidth*material.duration));
$("curve").onpointermove=e=>{
  const t=point(e),m=material,tip=$("tip");
  const count=m.bins[Math.min(m.bins.length-1,Math.floor(t/m.bucket_sec))];
  const marker=[...m.chapters,...m.sc].find(c=>Math.abs(t-c.time_sec)<m.duration*6/e.target.clientWidth);
  tip.textContent=`${clock(t)}　${count} 条 / ${m.bucket_sec} 秒`+(marker?"　"+(marker.title||"SC · "+marker.message):"");
  tip.hidden=false;
  tip.style.left=Math.max(0,Math.min(e.offsetX+10,e.target.clientWidth-tip.offsetWidth))+"px";
};
$("curve").onpointerleave=()=>$("tip").hidden=true;
$("curve").onclick=e=>{
  const t=point(e),near=material.highlights.find(c=>c.start_sec<=t&&c.end_sec>=t);
  selectCut(near||{start_sec:Math.max(0,Math.floor(t)-45),end_sec:Math.min(material.duration,Math.floor(t)+15)});
};
$("moments").onchange=e=>{cuts[+e.target.dataset.cut].checked=e.target.checked;countCuts()};
function addCut(c){
  cuts.push({...c,manual:true,extra:true,checked:true});
  renderCuts();
  if(!c.source) selectCut(c);
  $("moments").scrollTop=$("moments").scrollHeight;
}
$("hidePure").onchange=()=>{if($("hidePure").checked)$("emotes").checked=false};
$("emotes").onchange=()=>{if($("emotes").checked)$("hidePure").checked=false};
function searchDialog(){
  modal(`<div class="clipModal"><h3>跨场搜弹幕</h3>
    <form class="row" id="clipSearch"><input type="search" autofocus required placeholder="输入弹幕、观众名或 SC 内容" maxlength="200">
    <select><option value="all">全部场次</option><option value="current">当前场次</option></select>
    <button class="primary">搜索</button></form>
    <p>搜索当前素材、已下载场次和最近完成的录制。每条结果保留前 45 秒、后 15 秒。</p>
    <div id="hits"></div><div id="formError" role="alert"></div></div>`);
  $("clipSearch").onsubmit=async e=>{
    e.preventDefault();
    const [query,scope,btn]=e.target.elements;
    btn.disabled=true;
    try{
      const r=await postClip("search",{query:query.value,scope:scope.value});
      if(!e.target.isConnected)return;
      hits=r.results;
      $("hits").innerHTML=hits.map((v,i)=>`<div class="hit"><small>${esc(v.name)} · ${clock(v.time_sec)} ${v.sc?"· SC":""}</small>
        <p>${esc(v.before.join("\n"))}</p><strong>${esc(v.user)}　${esc(v.body)}</strong><p>${esc(v.after.join("\n"))}</p>
        <div class="row"><button data-jump="${i}" class="outline">跳转 ${clock(v.start_sec)} – ${clock(v.end_sec)}</button>
        <button data-queue="${i}" class="pink">加入切片队列</button></div></div>`).join("")||"<p>没有找到匹配的弹幕</p>";
    }catch(err){notice(err.message)}finally{btn.disabled=false}
  };
}
async function burnStatus(status){
  clearTimeout(burnTimer);
  const s=status||await api("clip/burn-status");
  burning=s.state==="running";
  lastBurn=s.state==="complete";
  $("burnMessage").textContent=s.message||(!material.xml?"请关联弹幕 XML":!material.video?"仅字幕模式 · 可关联视频":"等待压制");
  $("burnMessage").title=$("burnMessage").textContent;
  $("burnProgress").value=s.progress;
  document.querySelector('[data-clip="cancel"]').hidden=!burning;
  countCuts();
  if(burning)burnTimer=setTimeout(()=>burnStatus(),500);
}
document.addEventListener("click",async e=>{
  const b=e.target.closest("button");
  if(!b)return;
  const d=b.dataset;
  try{
    if(d.select!==undefined){
      const c=cuts[+d.select];
      if(c.source)await openClip({source:c.source});
      return selectCut(c);
    }
    if(d.remove!==undefined){cuts.splice(+d.remove,1);renderCuts();return updateCurve()}
    if(d.jump!==undefined || d.queue!==undefined){
      const {source,body,time_sec,start_sec,end_sec,warning}=hits[+(d.jump??d.queue)];
      const h={source,body,time_sec,start_sec,end_sec,warning};
      if(d.queue!==undefined){
        addCut({...h,title:h.body});
        b.textContent="已加入";b.disabled=true;return;
      }
      closeModal();
      if(h.source)await openClip({source:h.source});
      return selectCut(h);
    }
    if(!d.clip)return;
    const op=d.clip;
    switch(op){
      case "pick":case "pair":return await openClip({pick:true,pair:op==="pair"});
      case "tk":return await postClip("open-tk",{current:!!material});
      case "standard":case "singing":return await openClip({path:material.path,preset:op});
      case "check":{
        const all=cuts.every(c=>c.checked);
        cuts.forEach(c=>c.checked=!all);renderCuts();return updateCurve();
      }
      case "whole":return selectCut({start_sec:0,end_sec:material.duration});
      case "add":{
        const r=cutRange();return addCut({...r,time_sec:r.start_sec,title:"自选片段 "+clock(r.start_sec)});
      }
      case "copy":{
        const {text}=await postClip("timeline",{clips:checkedCuts()});
        await navigator.clipboard.writeText(text);return msg("已复制空降时间轴");
      }
      case "output":return await postClip("open-dir",{burn:lastBurn});
      case "search":return searchDialog();
      case "cancel":return await postClip("burn-cancel");
      case "burn":case "batch":{
        const payload=op==="batch"?{clips:checkedCuts()}:cutRange();
        return await burnStatus(await postClip("burn",{...options(),...payload}));
      }
    }
    b.disabled=true;
    try{
      if(op==="recap"){
        const r=await postClip("recap",options());
        modal(`<div class="clipModal"><h3>战报长图预览</h3><div class="previewScroll"><img src="${r.preview}" alt="本场弹幕战报"></div>
          <div class="row recapSave"><small>保存到素材旁的「切片输出」目录</small>
          <button class="primary" data-clip="save-recap">${icon("download")}保存战报</button></div><div id="formError"></div></div>`);
        return;
      }
      const result=op==="ass"?await postClip("export-ass",{...options(),...cutRange()}):
        op==="edl"?await postClip("export-edl",{clips:checkedCuts(),fps:+$("fps").value,offset:$("offset").valueAsNumber}):
        await postClip("save-recap");
      if(dialogBox.open)closeModal();
      lastBurn=false;msg("已保存到切片输出 · "+result.name);
    }finally{b.disabled=false}
  }catch(err){notice(err.message)}
});

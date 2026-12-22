'use strict';
const $ = selector=>document.querySelector(selector);
const esc = value=>String(value ?? '').replace(/[&<>"']/g,c=>`&#${c.charCodeAt(0)};`);
const icon = name=>`<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${(icons[name]||[]).map(([tag,attrs])=>`<${esc(tag)} ${Object.entries(attrs).map(([k,v])=>`${esc(k)}="${esc(v)}"`).join(' ')}/>`).join('')}</svg>`;
const button = (op,text,symbol='',style='',disabled=false)=>`<button data-op="${esc(op)}" class="${esc(style)}" ${disabled?'disabled':''}>${symbol?icon(symbol):''}${text}</button>`;
const mins = ms=>Math.round(ms/60000);
const BASE_PREFIX = (location.pathname === '/tv' || location.pathname.startsWith('/tv/')) ? '/tv' : '';
const withPrefix = u => (BASE_PREFIX && typeof u === 'string' && u.startsWith('/') && !u.startsWith('//') && !u.startsWith(BASE_PREFIX + '/')) ? BASE_PREFIX + u : u;
const coverBlobCache = new Map();
const tabs = [['今天','House'],['选片','Clapperboard'],['规则','SlidersHorizontal'],['我的','UserRound']];
const feedback = {like:'喜欢',skip:'不感兴趣',hard:'太难了'};
const stageLabels = {
  auto: '自动演进（按观看进度）',
  icebreak: '破冰适应（轻松好玩为主）',
  explore: '兴趣探索（趣味与拓展均衡）',
  growth: '深度成长（科普与长片为主）'
};
let tab=0,filter=0,deviceId='',current,library,settings,weekly,passport,digest,seedList,busy=false,revision=0,timer,sseTimer;
let author;
let visibleCount=24;
const query = ()=>'?deviceId='+encodeURIComponent(deviceId);
$('#brand').insertAdjacentHTML('afterbegin',icon('TvMinimalPlay'));
$('dialog button').innerHTML=icon('X');
$('dialog').onclose=()=>{ $('video').removeAttribute('src'); $('video').load(); };
function notify(text) {
  clearTimeout(timer);
  $('output').hidden=false;
  $('output').textContent=text;
  timer=setTimeout(()=>$('output').hidden=true,3000);
}
async function api(path,body,method=body?'POST':'GET') {
  const r=await fetch('/api/'+path,{method,body:body?JSON.stringify(body):undefined,headers:{'Content-Type':'application/json'}});
  const result=await r.json();
  if(!r.ok) throw Error(result.message || '请求失败');
  return result;
}
async function load() {
  const version=++revision;
  const {devices}=await api('devices');
  if(version!==revision) return;
  const target=devices.find(d=>d.id===deviceId)||devices.find(d=>d.online)||devices[0];
  deviceId=target?.id||'';
  const results=await Promise.all([
    api('catalog'+query()),
    api('config'),
    api('weekly'+query()),
    api('growth/passport'+query()).catch(()=>({passport:null})),
    api('growth/digest'+query()).catch(()=>({digest:null})),
    seedList ? Promise.resolve(seedList) : api('seeds').catch(()=>null)
  ]);
  if(version!==revision) return;
  current=target;
  [library,settings,weekly]=results;
  passport=results[3]?.passport||null;
  digest=results[4]?.digest||null;
  if(results[5]) seedList=results[5];
  $('#device').innerHTML=devices.map(d=>`<option value="${esc(d.id)}">${esc(d.name||d.model||d.id)} · ${d.online?'在线':'离线'}</option>`).join('')||'<option value="">家庭档案</option>';
  $('#device').value=deviceId;
  render();
}
function card(item) {
  const {id,title,topic,cover,admission}=item;
  const image=/^(?:\/tv)?\/api\/cover\/local-[a-f0-9]{16}$/.test(cover)
    ? `<img data-cover="${esc(cover)}" alt="">`
    : /^https?:\/\//.test(cover)?`<img loading="lazy" referrerpolicy="no-referrer" src="${esc(cover)}" alt="">`:'';
  const inside=`${esc(topic||'新发现')}${image}${icon('Play')}${item.duration?`<span>${Math.ceil(item.duration/60)} 分钟</span>`:''}`;
  const preview=`<button class="cover" title="预览" data-op="preview">${inside}</button>`;
  const controls=[
    item.pending?button('approve','批准观看','','primary'):'',
    item.choice==='block'?'':button('block','屏蔽','Ban'),
    item.choice?button('reset','撤销设置'):'',
    item.seriesKey?button(item.trusted?'untrust':'trust',item.trusted?'取消信任':'信任系列'):''
  ].join('');
  const ageText=library.profile.age!=null?`${library.profile.age} 岁`:(library.profile.ageBandLabel||'');
  const reason=item.pending?`${item.author||'未知作者'} · ${library.profile.name||library.profile.id} · ${ageText} · ${item.verdict?.reason||item.admission}`:
    item.playable?item.reason:item.verdict?.reason;
  return `<article data-id="${esc(id)}">${preview}<div><small>${esc(topic||item.author||'外部片源')} · ${esc(admission)}</small>
    <h3 title="${esc(title)}">${esc(title)}</h3><p>${esc(reason)} ${esc(feedback[item.feedback])}</p></div>
    <div class="actions">${controls}</div></article>`;
}
function grid(items) {
  return items.length?`<div class="grid">${items.map(card).join('')}</div>`:'<p>暂无节目</p>';
}
function today() {
  const {profile:p,budget:b,items}=library;
  const usedMins=Math.floor((b.todayWatchMs||0)/60000);
  const state=current?.online&&current.state;
  const ageLabel = p.age != null ? `${esc(p.age)} 岁` : esc(p.ageBandLabel || '');
  return `<div class="row"><h1>今天</h1><small>${ageLabel} · ${esc(p.ageBandLabel)} · ${esc(p.grade)}</small></div>
    <section class="summary"><div><div class="row"><div><b>${usedMins}</b> 分钟</div></div>
    <p>今日已探索 ${usedMins} 分钟 · 每连续观看 30 分钟自动护眼休息</p></div>
    <div><p>${state?state.playing?'正在播放':'已连接':'设备未在线'}</p>
    <h3>${esc(state?.title||'小小放映室')}</h3><div class="actions">${button('pause','暂停','Pause','',!state?.playing)}
    <a href="${esc(withPrefix('/remote'+query()))}">${icon('RemoteControl')}遥控器</a></div></div></section>
    ${library.timeRequest==='schedule'?button('unlock','孩子申请延时 · 全家解禁 10 分钟','TimerReset','primary'):''}
    <section class="summary"><div><h2>好习惯探索星</h2><p>用正向成长激励替代时长焦虑，点亮孩子的探索护照</p><div class="actions">
      ${button('reward:户外运动','户外运动 +2星','TimerReset')}
      ${button('reward:自主阅读','自主阅读 +2星','TimerReset')}
      ${button('reward:按时完成作业','按时完成作业 +2星','TimerReset')}
    </div></div>
    <div><h2>今晚餐桌话题卡</h2>${(digest?.dinnerTopics||[]).map(t=>`<p><b>${esc(t.title)}</b><br>${esc(t.prompt)}</p>`).join('')||'<p>今天看完节目后会自动生成亲子聊天话题</p>'}</div></section>
    ${library.subscriptions?button('pending',`待复核 ${items.filter(i=>i.pending).length}`,'ChevronRight','queue'):''}
    <div class="row"><h2>今日推荐</h2>${button('all','全部片库','ChevronRight')}</div>
    ${grid(items.filter(i=>i.playable&&i.featured).slice(0,3))}`;
}
function subscriptions() {
  const identity=a=>`<div class="actions">${/^https:\/\/[\w.]+\.hdslb\.com\//.test(a.avatar)?`<img width="44" height="44" referrerpolicy="no-referrer" alt="" src="${esc(a.avatar)}">`:''}
    <b>${esc(a.name)}</b><small>UID ${esc(a.uid)}</small></div>`;
  const subscribedUids=new Set((library.subscriptions||[]).map(a=>String(a.uid)));
  const biliSeeds=(seedList?.BILIBILI_SEEDS||[]).filter(s=>!subscribedUids.has(String(s.uid)));
  const ageHeading=library.profile?.age!=null?`${library.profile.age} 岁`:(library.profile?.ageBandLabel||'适龄');
  return `<div class="actions"><input id="uid" inputmode="numeric" placeholder="B 站 UP 主 UID" aria-label="UP 主 UID">${button('lookup','查找')}</div>
    ${biliSeeds.length?`<section><h3>${esc(ageHeading)}精选推荐 UP 主（一键订阅）</h3><div class="actions">${biliSeeds.map(s=>`<button data-op="seed-sub" data-uid="${esc(s.uid)}" data-name="${esc(s.name)}">+ ${esc(s.name)}</button>`).join('')}</div></section>`:''}
    ${author?`<section>${identity(author)}${button('subscribe','确认订阅','','primary')}</section>`:''}
    ${(library.subscriptions||[]).map(a=>`<section data-uid="${esc(a.uid)}"><hr>${identity(a)}
      <p>${a.paused?'已暂停':esc(a.error||a.scope||'等待同步')}</p>
      <p>上次成功 ${a.lastSuccess?new Date(a.lastSuccess).toLocaleString():'暂无'}
      ${a.next&&!a.paused?` · ${a.error?'重试':'下次同步'} ${new Date(a.next).toLocaleString()}`:''}</p>
      <div class="actions">${button('sync','刷新','','',a.paused)}${button(a.paused?'resume':'stop',a.paused?'恢复':'暂停')}${button('unsubscribe','取消订阅')}</div></section>`).join('')}`;
}
function choose() {
  const lists=[library.items.filter(i=>i.playable),library.items.filter(i=>!i.playable&&!i.pending),library.items.filter(i=>i.pending)];
  const names=library.subscriptions?['可观看','受限','待复核','UP 主订阅']:['可观看','受限'];
  const list=lists[filter]||[];
  return `<h1>家庭片库</h1><p>外部候选仅检查标题、作者等信息。信任范围为同一平台和作者下的系列。</p>
    <h2 class="actions">${names.map((name,i)=>button('filter'+i,i===3?esc(name):`${esc(name)} ${lists[i].length}`,'',i===filter?'active':'')).join('')}</h2>
    ${filter===3?subscriptions():grid(list.slice(0,visibleCount))}
    ${list.length>visibleCount?button('more',`显示更多 · 剩余 ${list.length-visibleCount}`):''}`;
}
function rules() {
  const p=library.profile,s=settings.schedule,pb=settings.playback||library.playback||{autoPlayNext:true,postWatchQuiz:true};
  const field=(name,text,value,type='text',attrs='')=>`<label>${text}<input name="${esc(name)}" type="${esc(type)}" value="${esc(value)}" ${attrs}></label>`;
  const check=(name,text,value)=>field(name,text,'yes','checkbox',value?'checked':'');
  return `<h1>观看规则</h1><p>${esc(p.ageBandLabel)} · 推荐 ${p.ageMin} 至 ${p.ageMax} 岁内容</p>
  <form><div class="columns"><section><h2>成长档案</h2>
    ${field('birthDate','生日（自动升龄）',p.birthDate,'date',`max="${weekly.days.at(-1).date}"`)}
    ${field('age','周岁',p.age,'number','min="0" max="18" required '+(p.birthDate?'disabled':''))}
    ${check('autoGrade','按生日推算年级',p.autoGrade)}
    ${field('grade','年级',p.grade)}
    ${field('interests','兴趣（逗号分隔）',p.interests.join('，'))}
    <label>内容引导阶段<select name="guidanceStage">${Object.entries(stageLabels).map(([val,label])=>`<option value="${esc(val)}" ${(p.guidanceStage||'auto')===val?'selected':''}>${esc(label)}</option>`).join('')}</select></label>
    <h2>主题难度</h2>${library.topics.map((topic,i)=>`<label>${esc(topic)}<select name="level${i}">${['轻松','适中','挑战'].map((label,j)=>`<option value="${j-1}" ${(library.levels[topic]||0)===j-1?'selected':''}>${label}</option>`).join('')}</select></label>`).join('')}</section>
  <section><h2>播放与互动</h2>
    ${check('autoPlayNext','单集播完自动连播下一集',pb.autoPlayNext!==false)}
    ${check('postWatchQuiz','播完弹出趣味探索答题卡',pb.postWatchQuiz!==false)}
    <h2>全家观看时段</h2>
    ${check('enabled','限定可观看时段',s.enabled)}
    ${Object.entries({weekdayStart:'工作日开始',weekdayEnd:'工作日结束',weekendStart:'周末开始',weekendEnd:'周末结束',bedtime:'睡觉时间'}).map(([key,label])=>field(key,label,s[key],'time','required')).join('')}
    ${check('hardStop','禁看时段强制停止',s.hardStop)}
    <h2>外部新片</h2><p>文字筛选通过且适龄的新片自动入选。每连续观看 30 分钟自动提醒护眼休息。</p></section></div>
    <button class="primary">${icon('Check')}保存规则</button></form>`;
}
function mine() {
  const {days,titles,topics,signals}=weekly;
  const pairing=library.pairing;
  const peak=Math.max(1,...days.map(d=>d.ms));
  const lines=entries=>entries.map(([name,value])=>`<div class="line"><span>${esc(name)}</span><small>${esc(value)}</small></div>`).join('')||'<p>暂无记录</p>';
  const times=entries=>lines(entries.map(([name,ms])=>[name,mins(ms)+' 分钟']));
  const passportBox=passport?`<section><h2>探索护照 · Lv.${passport.explorerLevel}（${passport.totalStars} 颗探索星）</h2>
    ${lines((passport.topics||[]).map(t=>[t.topic,`Lv.${t.level} · ${t.stars} 星`]))}
    ${(passport.completedSeries||[]).length?'<h3>系列完结勋章</h3>'+lines(passport.completedSeries.map(b=>['★ '+b.label,b.topic])):''}
    </section>`:'';
  const ins=library.insights;
  const insightBox=ins?`<section><h2>真实兴趣雷达 · ${esc(stageLabels[ins.effectiveStage]||ins.effectiveStage)}</h2>
    <p>已完整看完 ${ins.completedCount||0} 部 · 系统会顺着爱看的延伸，自动避开秒退类型</p>
    ${Object.keys(ins.topicScores||{}).length?'<h3>主题真实亲和度</h3>'+lines(Object.entries(ins.topicScores).sort((a,b)=>b[1]-a[1]).map(([t,v])=>[t,(v>0?'+':'')+v+' 分'])):''}
    ${(ins.lovedItems||[]).length?'<h3>最近完整看完 / 喜欢</h3>'+lines(ins.lovedItems.map(i=>[i.title,Math.round((i.completion||0)*100)+'%'])):''}
    ${(ins.bouncedItems||[]).length?'<h3>点开不久就退出（系统将避开同类）</h3>'+lines(ins.bouncedItems.map(i=>[i.title,'看了 '+i.watchedSec+' 秒'])):''}
    </section>`:'';
  return `<div class="row"><h1>近七天</h1><a href="${esc(withPrefix('/advanced'))}">${icon('Settings')}高级设置</a></div>
    ${insightBox}
    ${passportBox}
    <div class="columns"><section><h2>近七天共探索 ${mins(days.reduce((sum,d)=>sum+d.ms,0))} 分钟</h2>
    <div class="chart">${days.map(d=>`<div>${mins(d.ms)}<i style="height:${Math.max(2,d.ms/peak*130)}px"></i>${esc(d.date.slice(5))}</div>`).join('')}</div>
    <h2>观看主题</h2>${times(topics)}</section><section><h2>看过的节目</h2>${times(titles)}
    <h2>孩子的反馈</h2>${lines(signals.map(s=>[s.title,feedback[s.value]]))}</section></div>
    <h2>设备配对</h2>
    ${pairing.locked?'':button('strict',pairing.required?'停用强制配对':'启用强制配对','Settings')}
    ${pairing.required?pairing.pending.map((p,i)=>`<div class="line">${esc(p.ip)} · ${esc(p.code)}${button('pair'+i,'确认配对')}</div>`).join(''):''}
    ${pairing.ids.map((id,i)=>{const d=(pairing.devices||[]).find(x=>x.id===id);const meta=[d?.name,d?.lastSeen?new Date(d.lastSeen).toLocaleString('zh-CN',{month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit'}):''].filter(Boolean).join(' · ');return `<div class="line"><span>${esc(meta?meta+' · ':'')}${esc(id)}</span>${button('remove'+i,'解除配对')}</div>`;}).join('')}
    <h2 class="actions">${button('clear','清除观看明细','Trash2','danger')}${button('logout','退出登录','LogOut')}</h2>`;
}
function loadCoverImage(image) {
  const rawUrl = image.dataset.cover;
  const fetchPath = rawUrl.startsWith(BASE_PREFIX + '/') ? rawUrl.slice(BASE_PREFIX.length) : rawUrl;
  if (coverBlobCache.has(fetchPath)) {
    image.src = coverBlobCache.get(fetchPath);
    return;
  }
  fetch(fetchPath).then(async response=>{
    if (!response.ok) throw Error('cover');
    const blob=await response.blob();
    let blobUrl = coverBlobCache.get(fetchPath);
    if (!blobUrl) {
      if (coverBlobCache.size >= 200) {
        const oldestKey = coverBlobCache.keys().next().value;
        const oldestUrl = coverBlobCache.get(oldestKey);
        coverBlobCache.delete(oldestKey);
        if (oldestUrl) URL.revokeObjectURL(oldestUrl);
      }
      blobUrl = URL.createObjectURL(blob);
      coverBlobCache.set(fetchPath, blobUrl);
    }
    if (image.isConnected) image.src = blobUrl;
  }).catch(()=>image.remove());
}
function render() {
  $('nav').innerHTML=tabs.map(([text,symbol],i)=>button('tab'+i,text,symbol,i===tab?'active':'')).join('');
  $('main').innerHTML=[today,choose,rules,mine][tab]();
  for (const image of document.querySelectorAll('img[data-cover]')) {
    loadCoverImage(image);
  }
  if(tab===2) {
    const f=$('form').elements;
    const update=()=>{
      f.age.disabled=!!f.birthDate.value;
      f.grade.disabled=f.age.disabled&&f.autoGrade.checked;
    };
    f.birthDate.onchange=f.autoGrade.onchange=update;
    update();
  }
}
async function save(f) {
  const schedule={enabled:f.enabled.checked,hardStop:f.hardStop.checked};
  for(const name of ['weekdayStart','weekdayEnd','weekendStart','weekendEnd','bedtime']) schedule[name]=f[name].value;
  if(schedule.weekdayStart>=schedule.weekdayEnd||schedule.weekendStart>=schedule.weekendEnd||
    schedule.bedtime<=schedule.weekdayStart||schedule.bedtime<=schedule.weekendStart) throw Error('结束和睡觉时间需晚于开始时间');
  const playback={autoPlayNext:f.autoPlayNext.checked,postWatchQuiz:f.postWatchQuiz.checked};
  const profile={age:Number(f.age.value),birthDate:f.birthDate.value,autoAge:true,autoGrade:f.autoGrade.checked,
    grade:f.grade.value,guidanceStage:f.guidanceStage?f.guidanceStage.value:'auto',
    interests:f.interests.value.split(/[,，]/).map(s=>s.trim()).filter(Boolean)};
  const levels=Object.fromEntries(library.topics.map((t,i)=>[t,Number(f['level'+i].value)]));
  await api('smart/config',library.defaultProfile?{profile}:{profiles:{[library.profile.id]:profile}});
  await api('catalog',{levels});
  await api('config',{schedule,playback});
}
async function run(action) {
  if(busy) return;
  busy=true;
  $('#device').disabled=true;
  ++revision;
  try { await action(); }
  catch(error) { notify(error.message); }
  finally { busy=false; $('#device').disabled=false; }
}
$('#device').onchange=e=>run(()=>{deviceId=e.target.value;return load();});
document.addEventListener('error',e=>{if(e.target.tagName==='IMG') e.target.remove();},true);
document.onsubmit=e=>{
  if(!e.target.closest('main')) return;
  e.preventDefault();
  run(async()=>{ await save(e.target.elements);await load();notify('规则已保存');scrollTo(0,0); });
};
document.onclick=e=>{
  const op=e.target.closest('[data-op]')?.dataset.op;
  if(!op) return;
  if(op==='close') return $('dialog').close();
  const id=e.target.closest('article')?.dataset.id;
  run(async()=>{
    if(op.startsWith('tab')||op==='all'||op==='pending') {
      tab=op.startsWith('tab')?Number(op.at(-1)):1;
      filter=op==='pending'?2:0;
      visibleCount=24;
      await load();
      scrollTo(0,0);
      return;
    }
    if(op==='more') {visibleCount+=24;return render();}
    if(op.startsWith('filter')) {filter=Number(op.at(-1));visibleCount=24;return render();}
    if(op==='seed-sub') {
      const btn=e.target.closest('[data-op="seed-sub"]');
      await api('subscriptions',{uid:btn.dataset.uid,name:btn.dataset.name,deviceId,action:'add'});
      await load();
      return notify(`已订阅 ${btn.dataset.name}`);
    }
    if(op.startsWith('reward:')) {
      const label=op.slice('reward:'.length);
      await api('growth/reward',{deviceId,label});
      await load();
      return notify(`已奖励「${label}」+2 颗探索星`);
    }
    if(op==='lookup') {
      author=await api('subscriptions',{action:'lookup',uid:$('#uid').value.trim()});
      return render();
    }
    if(['subscribe','unsubscribe','stop','resume','sync'].includes(op)) {
      if(op==='unsubscribe'&&!confirm('取消订阅并保留已入库节目？')) return;
      const uid=op==='subscribe'?author.uid:e.target.closest('[data-uid]').dataset.uid;
      await api('subscriptions',{uid,name:author?.name,deviceId,action:({subscribe:'add',unsubscribe:'remove',stop:'pause'})[op]||op});
      author=null;
      return load();
    }
    if(op==='logout') {
      if (window.familyTvLogout) return window.familyTvLogout();
      localStorage.removeItem('familytv_admin_token');
      await api('auth/logout', {}).catch(() => {});
      return location.reload();
    }
    if(op==='preview') {
      const item=library.items.find(i=>i.id===id);
      const [{url},{text}]=await Promise.all([api('preview',{id}),api('subtitle/'+encodeURIComponent(id))]);
      $('dialog b').textContent=item.title;
      $('pre').textContent=text||'暂无字幕';
      $('video').src=withPrefix(url);
      $('dialog').showModal();
      return;
    }
    if(op==='strict') {
      if(!library.pairing.required&&!confirm('启用后所有未配对设备将暂停观看，旧版客户端需更新。')) return;
      await api('pairing',{required:!library.pairing.required});
    } else if(op.startsWith('pair')) {
      const {id,code}=library.pairing.pending[Number(op.slice(4))];
      if(!confirm(`电视显示的配对码是 ${code} 吗？`)) return;
      await api('pairing',{id,code});
    } else if(op.startsWith('remove')) {
      await api('pairing',{id:library.pairing.ids[Number(op.slice(6))],remove:true});
    } else if(op==='unlock') await api('schedule/unlock',{minutes:10});
    else if(op==='clear') {
      if(!confirm('清除该档案所有设备的观看统计明细？保留今日用时、续播位置和孩子反馈。')) return;
      await api('weekly'+query(),undefined,'DELETE');
      await load();
      return notify('观看明细已清除');
    } else if(op==='pause') await api('command',{deviceId,action:'pause'});
    else await api('catalog',{id,action:op,deviceId,reviewKey:library.items.find(i=>i.id===id)?.reviewKey});
    await load();
    notify(op==='pause'?'暂停指令已发送':'已更新');
  });
};
function scheduleLiveRefresh() {
  clearTimeout(sseTimer);
  sseTimer = setTimeout(() => {
    if (!busy && tab !== 2 && !document.hidden && !$('dialog').open) {
      load().catch(() => {});
    }
  }, 300);
}
if (typeof EventSource === 'function') {
  try {
    const es = new EventSource('/api/events');
    es.addEventListener('playlist', scheduleLiveRefresh);
    es.addEventListener('tv-state', () => {
      if (tab === 0) scheduleLiveRefresh();
    });
  } catch {}
}
document.addEventListener('visibilitychange', () => {
  if (!document.hidden && !busy && tab !== 2 && !$('dialog').open) {
    load().catch(() => {});
  }
});
run(load);
setInterval(()=>{if(!busy&&!tab&&!document.hidden&&!$('dialog').open) load().catch(e=>notify(e.message));},20000);

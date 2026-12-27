paths.add='M12 4v16M4 12h16'
paths.date='M4 5h16q1 0 1 2v12q0 2-2 2H5q-2 0-2-2V7q0-2 1-2ZM7 3v4m10-4v4M3 10h18M7 14h.2m4.7 0h.2m4.7 0h.2M7 17h.2m4.7 0h.2'
const houseStates=['全部','已上架','审核中','已下架']
const visitStates=['全部','待确认','已确认','已拒绝','已取消']
homes.forEach((h,i)=>Object.assign(h,{state:[1,1,2,3][i],owner:'林女士'}))
const visits=[
  ['陈小宇',0,0,'14:00',1,'我和朋友一起过来，方便吗？'],
  ['周悦',1,0,'16:30',2,'到小区南门后联系您。'],
  ['许一帆',0,1,'10:30',1,'想看一下次卧的采光。'],
  ['唐宁',1,3,'15:00',2,'我会提前十分钟到。']
].map(([name,house,day,time,state,note],id)=>({
  name,house,day,time,state,note,id,unread:id<2,
  messages:[['您好，'+homes[house].name+'这套还在租吗？',false],['在的，您想什么时候看房？',true],[note,false]]
}))
const contracts=[]
const screens=Array.from(document.querySelectorAll('.phone'),(el,i)=>({
  el,page:['portfolio','visits','chat'][i],filter:0,day:0,person:0,history:[],draft:''
}))
const dateAt=offset=>{
  const d=new Date()
  d.setDate(d.getDate()+offset)
  return d
}
const dateLabel=offset=>{
  const d=dateAt(offset)
  return (d.getMonth()+1)+'月'+d.getDate()+'日'
}
const shortDay=i=>['今天','明天','后天'][i]||'周'+'日一二三四五六'[dateAt(i).getDay()]
const tag=v=>`<span class="tag state ${['','waiting','tint'][v.state]||''}">${visitStates[v.state]}</span>`
const empty=text=>`<p class="empty">${text}</p>`
const heading=(name,right='')=>`<div class="heading between"><h1>${name}</h1>${right}</div>`
function tabs(s){
  const count=[0,visits.filter(v=>v.state==1).length,visits.filter(v=>v.unread).length,0]
  return '<nav class="tabs">'+['portfolio','visits','messages','account'].map((key,i)=>
    btn(icon(['home','date','chat','user'][i])+['房源','预约','消息','我的'][i]+
      (count[i]?`<span class="badge">${count[i]}</span>`:''),'tab:'+key,'tab '+(key==s.page?'active':''))
  ).join('')+'</nav>'
}
function segmented(s,labels){
  return '<div class="segment">'+labels.map((t,i)=>btn(t,'filter:'+i,i==s.filter?'chosen':'')).join('')+'</div>'
}
function summary(h){
  return `<div class="row summary">${photo(h)}<div class="grow"><b>${title(h)}</b><small>${h.price} 元/月 · ${houseStates[h.state]}</small></div></div>`
}
function property(h){
  const statusTag=`<span class="tag ${['','tint','waiting'][h.state]||''}">${houseStates[h.state]}</span>`
  const label=`<div class="cover">${photo(h)}${statusTag}</div>
    <div class="between"><h3>${title(h)}</h3>${money(h)}</div>
    <div class="details">${h.type} · ${info(h)}</div>`
  return `<section class="card">${btn(label,'preview:'+h.id,'property')}
    <div class="actions">${round('more','manage:'+h.id,'房源管理')}
    ${btn('编辑房源','edit:'+h.id,'btn plain')}
    ${h.state==1?btn('发起签约','contract:'+h.id,'btn secondary'):h.state==3?btn('重新上架','online:'+h.id,'btn'):''}</div></section>`
}
function portfolio(s){
  const list=homes.filter(h=>!h.removed)
  const labels=houseStates.map((name,i)=>name+' '+list.filter(h=>!i||h.state==i).length)
  return heading('我的房源',btn(icon('add')+'发布房源','publish','btn'))+segmented(s,labels)+
    `<div class="stack scroll">${list.filter(h=>!s.filter||h.state==s.filter).map(property).join('')||empty('暂无此类房源')}</div>`+tabs(s)
}
function portrait(v){
  return v.id===0?avatar(true):`<span class="avatar center" style="background:${['','#ede7ff','#ffebdc','#dceaff'][v.id]};color:#48485d;font-size:16px">${v.name[0]}</span>`
}
function decisions(v,inside=false){
  const contact=inside?'':btn(icon('chat')+'联系租客','talk:'+v.id,'link')
  const actions=v.state==1?
    btn('拒绝','reject:'+v.id,'btn '+(inside?'secondary grow':'plain'))+btn('确认预约','confirm:'+v.id,'btn '+(inside?'grow':'')):
    v.state==2?btn('取消预约','cancel:'+v.id,'btn '+(inside?'secondary grow':'plain')):''
  return (contact||actions)?`<div class="actions">${contact+actions}</div>`:''
}
function appointment(v){
  const h=homes[v.house]
  return `<div class="card">
    <div class="between"><div class="slot">${v.time}<small>${h.name}</small></div>${tag(v)}</div>
    ${btn(portrait(v)+`<div class="grow"><b>${v.name}</b><small>${h.type} · ${h.title} · ${h.size}㎡</small></div>`+icon('next'),'talk:'+v.id,'row tenant wide')}
    <p>${v.reason?'拒绝原因 · '+v.reason:v.note}</p>${decisions(v)}</div>`
}
function agenda(s){
  const filtered=visits.filter(v=>s.filter==0||v.state==s.filter)
  const days=Array.from({length:7},(_,i)=>btn(`<small>${shortDay(i)}</small><b>${dateAt(i).getDate()}</b>`,'day:'+i,
    (s.day==i?'selected ':'')+(filtered.some(v=>v.day==i)?'dot':''))).join('')
  const items=filtered.filter(v=>v.day==s.day)
  return heading('看房预约',round('date','allVisits','全部预约'))+segmented(s,visitStates)+
    `<div class="between days">${days}</div><div class="stack scroll">
      <div class="dayTitle"><h3>${dateLabel(s.day)} · ${shortDay(s.day)}</h3><small>${items.length} 条预约</small></div>
      ${items.map(appointment).join('')||empty('当天没有符合条件的预约')}</div>`+tabs(s)
}
function messages(s){
  return heading('消息')+`<div class="stack scroll"><div class="card">${visits.map(v=>btn(
    portrait(v)+`<div class="grow"><b>${v.name} · ${homes[v.house].name}</b><small>${esc(v.messages.at(-1)[0])}</small></div>`+
    (v.unread?'<span class="tag tint">未读</span>':icon('next')),'talk:'+v.id,'tenant line')).join('')}</div></div>`+tabs(s)
}
function thread(s){
  const v=visits[s.person],h=homes[v.house]
  const bubble=([text,out])=>`<div class="bubbleRow ${out?'out':''}">${out?avatar():portrait(v)}<div class="bubble">${esc(text)}</div></div>`
  return bar(`<h3>${v.name}</h3><small class="accent">租客</small>`,round('more','conversation:'+v.id,'会话信息'))+
    btn(photo(h)+`<div class="grow"><b>${title(h)}</b><small>${h.price} 元/月 · ${h.type} · ${h.layout}</small></div>`+icon('next'),'preview:'+h.id,'row threadTop')+
    `<div class="thread scroll"><div class="timestamp">今天 09:32</div>
      ${v.messages.slice(0,2).map(bubble).join('')}
      <section class="invitation">
        <div class="between"><h3 class="row">${icon('date')}看房预约</h3>${tag(v)}</div>
        <div class="time">${shortDay(v.day)} ${v.time}</div><p>${h.area}区 · ${h.road} · ${h.name}</p>
        ${v.reason?'<p>拒绝原因 · '+v.reason+'</p>':''}${decisions(v,true)}
      </section>${v.messages.slice(2).map(bubble).join('')}</div>
      <div class="tools">${h.state==1?btn('发起签约','contract:'+h.id+':'+v.id,'book'):''}${btn('发送地址','address')+btn('快捷回复','replies')}</div>
      <form class="row composer">${round('smile','smile','表情')}<input class="grow" aria-label="消息" placeholder="输入消息…" maxlength="500" value="${esc(s.draft)}" autocomplete="off">${round('send','send','发送','send')}</form>`
}
function account(s){
  return heading('我的')+`<div class="stack scroll"><div class="card row">${avatar()}<h3>林女士</h3><span class="tag tint">${icon('verified')}认证房东</span></div>
    <div class="card">${menu('我的合同（'+contracts.length+'）','contracts')+menu('全部预约','allVisits')+menu('我的房源','tab:portfolio')}</div>
    <div class="card">${menu('切换至租客端','tenant')+menu('重置演示','reset')}</div></div>`+tabs(s)
}
function render(s,keep=false){
  const top=keep?s.el.querySelector('.scroll')?.scrollTop:0
  s.el.className='phone '+s.page
  s.el.innerHTML=status+({portfolio,visits:agenda,messages,account,chat:thread})[s.page](s)
  s.el.querySelector('.scroll').scrollTop=top||0
}
function update(s,message){
  for(const screen of screens){
    if(screen!==s&&screen.el.querySelector('.overlay'))continue
    render(screen,true)
  }
  if(message)toast(s,message)
}
function edit(s,h){
  sheet(s,h?'编辑房源':'发布房源',`<form data-kind="house" data-index="${h?.id??''}">
    <div class="summary row">${photo(h||homes[0])}<div class="grow">${h?title(h):'示例封面'}<small>原型使用示例照片及配套信息</small></div></div>
    <label>小区名称<input name="community" maxlength="16" required value="${h?.name||''}" placeholder="例如 春江花月"></label>
    <label>房源标题<input name="subject" maxlength="24" required value="${h?.title||''}" placeholder="例如 南向阳光两居"></label>
    <div class="split"><label>月租金（元）<input name="price" type="number" min="1" max="999999" required value="${h?.price||''}"></label>
    <label>面积（㎡）<input name="area" type="number" min="1" max="9999" required value="${h?.size||78}"></label></div>
    <label>出租方式<select name="type">${['整租','合租'].map(t=>`<option ${h?.type==t?'selected':''}>${t}</option>`).join('')}</select></label>
    <small>演示提交后进入审核中，审核通过前不展示给租客。</small>
    <button class="btn wide">${h?'保存并重新提交审核':'提交审核'}</button></form>`)
}
function contract(s,h,person){
  if(h.state!==1)return toast(s,'请先上架房源')
  const people=visits.filter(v=>v.house===h.id)
  if(!people.length)return sheet(s,'发起签约',summary(h)+'<p>暂时没有咨询或预约过此房源的租客。</p>')
  if(contracts.some(c=>c.house===h.id))return sheet(s,'已有待签合同',summary(h)+menu('查看我的合同','contracts'))
  const options=people.map(v=>`<option value="${v.id}" ${v.id==person?'selected':''}>${v.name}</option>`).join('')
  const date=i=>localDate(dateAt(i)).slice(0,10)
  sheet(s,'发起签约',summary(h)+`<form data-kind="sign" data-index="${h.id}">
    <label>选择租客<select name="person" required><option value="">选择咨询或预约过的租客</option>${options}</select></label>
    <div class="split"><label>月租金（元）<input type="number" name="price" min="1" required value="${h.price}"></label>
    <label>押金（元）<input type="number" name="deposit" min="0" required value="${h.price}"></label></div>
    <label>付款方式<input name="pay" maxlength="32" value="${h.pay}" required></label>
    <div class="split"><label>起租日期<input name="start" type="date" min="${date(0)}" required value="${date(1)}"></label>
    <label>到期日期<input name="end" type="date" required value="${date(365)}"></label></div>
    <p>仅演示合同邀请，不采集真实签名。</p><button class="btn wide">模拟发起签约</button></form>`)
}
function send(s,message){
  if(!message.trim())return toast(s,'请先输入消息')
  const v=visits[s.person]
  v.messages.push([message.trim(),true])
  v.unread=false
  s.draft=''
  update(s)
  screens.filter(w=>w.page=='chat'&&w.person===v.id).forEach(w=>w.el.querySelector('.scroll').scrollTop=1e6)
}
function changeVisit(s,v,from,to,reason=''){
  if(v.state!==from)return update(s,'预约状态已变化')
  v.state=to
  v.reason=reason
  update(s,'预约'+visitStates[to])
}
function action(s,command){
  const [key,arg,extra]=command.split(':')
  const id=Number(arg),h=homes[id],v=visits[id],current=visits[s.person]
  switch(key){
    case 'tab':
      Object.assign(s,{page:arg,filter:0,day:0,history:[],draft:''})
      return render(s)
    case 'tenant':return location.href='anyujia.html'
    case 'reset':return location.reload()
    case 'close':close(s);return render(s,true)
    case 'filter':
      s.filter=id
      if(s.page=='visits'&&id&&!visits.some(v=>v.state===id&&v.day===s.day))s.day=visits.find(v=>v.state===id)?.day??s.day
      return render(s)
    case 'day':s.day=id;return render(s)
    case 'allVisits':return sheet(s,'全部预约',visits.map(v=>menu(`${dateLabel(v.day)} ${v.time} · ${v.name} · ${visitStates[v.state]}`,'jump:'+v.id)).join(''))
    case 'jump':s.day=v.day;s.filter=0;s.page='visits';return render(s)
    case 'talk':
      s.history.push({page:s.page,top:s.el.querySelector('.scroll').scrollTop})
      Object.assign(s,{page:'chat',person:id,draft:''});v.unread=false
      render(s);update(s)
      if(v.messages.length>3)s.el.querySelector('.scroll').scrollTop=1e6
      return
    case 'back':{
      const previous=s.history.pop()||{page:'messages',top:0}
      s.page=previous.page;render(s);s.el.querySelector('.scroll').scrollTop=previous.top;return
    }
    case 'preview':return sheet(s,'房源信息',`<div class="cover">${photo(h)}</div><h3>${title(h)}</h3><p>${info(h)} · ${h.price} 元/月</p><p>${h.desc}</p>`+
      (h.removed?'<p>该房源已删除</p>':menu('管理房源','manage:'+id)))
    case 'manage':return sheet(s,'管理房源',summary(h)+menu('编辑房源','edit:'+id)+
      (h.state===1?menu('下架房源','offline:'+id):h.state===3?menu('重新上架','online:'+id):'')+btn('删除房源','remove:'+id,'line danger'))
    case 'remove':case 'offline':{
      const verb=key=='remove'?'删除':'下架'
      return sheet(s,'确认'+verb+'房源？',summary(h)+'<p>只影响当前演示。已有的预约可在预约列表中单独处理。</p>'+btn('确认'+verb,'apply:'+id+':'+key,'btn wide'))
    }
    case 'apply':
      if(extra==='remove')h.removed=true
      h.state=3
      return update(s,h.removed?'已删除示例房源':'房源已下架')
    case 'online':h.state=1;return update(s,'房源已上架')
    case 'edit':return edit(s,h)
    case 'publish':return edit(s)
    case 'contract':return contract(s,h,extra)
    case 'contracts':return sheet(s,'我的合同',contracts.map(c=>`<div class="card">
      <div class="between"><b>${c.title}</b><span class="tag tint">待租客签署</span></div>
      <p>${visits[c.person].name} · ${c.price} 元/月 · ${c.pay}<br>押金 ${c.deposit} 元<br>${c.start} 至 ${c.end}</p></div>`).join('')||empty('暂无合同'))
    case 'confirm':case 'cancel':{
      const verb=key=='confirm'?'确认':'取消'
      return sheet(s,verb+'看房预约？',summary(homes[v.house])+`<p>${v.name} · ${dateLabel(v.day)} ${v.time}</p>`+btn(verb+'预约','decide:'+id+':'+key,'btn wide'))
    }
    case 'decide':return extra=='confirm'?changeVisit(s,v,1,2):changeVisit(s,v,2,4)
    case 'reject':return sheet(s,'拒绝预约',summary(homes[v.house])+`<form data-kind="reject" data-index="${id}"><label>拒绝原因<input name="reason" maxlength="100" required placeholder="例如 当天不方便带看"></label><button class="btn wide">确认拒绝</button></form>`)
    case 'conversation':return sheet(s,v.name,summary(homes[v.house])+menu('查看预约','jump:'+id)+menu('查看房源','preview:'+v.house))
    case 'send':return send(s,s.el.querySelector('.composer input').value)
    case 'address':{
      const house=homes[current.house]
      return send(s,'看房地址在杭州市'+house.area+'区'+house.road+'，'+house.name+'。')
    }
    case 'smile':case 'replies':return sheet(s,key==='smile'?'表情':'快捷回复',(key==='smile'?['😊','👍','👌']:['可以，欢迎一起过来看房。','您到小区门口联系我就好。','这个时间不方便，我们再约个时间吧。']).map(t=>btn(t,'reply:'+t,'line')).join(''))
    case 'reply':s.draft+=arg;close(s);render(s,true);return s.el.querySelector('.composer input').focus()
  }
}
function submit(s,form){
  if(form.matches('.composer'))return action(s,'send')
  const index=form.dataset.index
  const data=Object.fromEntries(new FormData(form))
  if(Object.values(data).some(v=>!v.trim()))return toast(s,'请填写完整信息')
  if(form.dataset.kind=='reject')return changeVisit(s,visits[index],1,3,esc(data.reason))
  const h=homes[index]
  if(form.dataset.kind=='sign'){
    if(data.end<=data.start)return toast(s,'到期日期须晚于起租日期')
    if(h.removed||h.state!=1||contracts.some(c=>c.house==h.id))return update(s,'请重新核对房源和合同状态')
    contracts.push({...data,pay:esc(data.pay),title:h.name,house:h.id})
    update(s)
    return action(s,'contracts')
  }
  if(h?.removed)return update(s,'房源已删除')
  const record=h||{...homes[0],removed:false,id:homes.length}
  Object.assign(record,{name:esc(data.community),title:esc(data.subject),price:+data.price,size:+data.area,type:data.type,state:2})
  if(!h)homes.push(record)
  if(s.page=='portfolio')s.filter=2
  update(s,'已模拟提交审核')
}
for(const s of screens){
  render(s)
  s.el.addEventListener('click',e=>{
    if(e.target.matches('.overlay'))return action(s,'close')
    const b=e.target.closest('[data-act]')
    if(b)action(s,b.dataset.act)
  })
  s.el.addEventListener('input',e=>{if(e.target.matches('.composer input'))s.draft=e.target.value})
  s.el.addEventListener('submit',e=>{e.preventDefault();submit(s,e.target)})
}
document.addEventListener('keydown',e=>{
  if(e.key==='Escape')screens.filter(s=>s.el.querySelector('.overlay')).forEach(s=>action(s,'close'))
})

const paths={
home:'M3 10 12 3l9 7v9q0 2-2 2h-5v-7h-4v7H5q-2 0-2-2Z',
heart:'M12 21C9 18 2 14 2 8.5 2 2.5 9 1.5 12 6c3-4.5 10-3.5 10 2.5C22 14 15 18 12 21Z',
chat:'M5 19 3 22l1-6A9.5 8.7 0 1 1 8 20Z M8 11h.2m3.7 0h.2m3.7 0h.2',
user:'M17 7a5 5 0 1 1-10 0 5 5 0 1 1 10 0M3.5 21a8.8 7 0 0 1 17 0Z',
map:'M2 6l7-3 6 3 7-3v15l-7 3-6-3-7 3ZM9 3v15m6 3V6',
loc:'M12 22S4 15 4 10a8 8 0 0 1 16 0c0 5-8 12-8 12ZM15 10a3 3 0 1 1-6 0 3 3 0 0 1 6 0',
search:'M18 10.5a7.5 7.5 0 1 1-15 0 7.5 7.5 0 1 1 15 0ZM16 16l5 5',
down:'M6 9l6 6 6-6',back:'M15 5l-7 7 7 7',next:'M9 5l7 7-7 7',close:'M6 6l12 12M18 6 6 18',
more:'M5 12h.5m6.4 0h.5m6.4 0h.5',tick:'M4 12l5 5L20 6',verified:'M12 2l8 3v6q0 7-8 11-8-4-8-11V5ZM8 11l3 3 5-5',
calendar:'M4 5h16q1 0 1 2v12q0 2-2 2H5q-2 0-2-2V7q0-2 1-2ZM7 3v4m10-4v4M3 10h18m-13 5 3 3 5-5',
send:'M12 20V4M5 11l7-7 7 7',
smile:'M22 12a10 10 0 1 1-20 0 10 10 0 1 1 20 0M8 14q4 5 8 0M9 9h.1m5.9 0h.1',
wifi:'M2 8q10-9 20 0M5 12q7-7 14 0M9 16q3-3 6 0M12 20h.1',
ac:'M4 4h16q2 0 2 2v7H2V6q0-2 2-2Zm2 6h12M8 16q0 4-4 4m8-4v5m4-5q0 4 4 4',
washer:'M4 2h16v20H4ZM4 7h16M7 4.5h.1M17 14a5 5 0 1 1-10 0 5 5 0 1 1 10 0M7 14q3-2 5 0t5 0',
fridge:'M5 2h14v19H5ZM5 10h14M8 6v1m0 6v3M7 22v-1m10 0v1',
bed:'M2 20V7m0 10h20v-5q0-3-3-3H11v8M2 13h9m-3-3a2 2 0 1 1-4 0 2 2 0 0 1 4 0Zm14 7v3',
reset:'M3 4v6h6M3 10a9 9 0 1 1 1 7'
}
const icon=n=>`<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="${n=='more'?3.6:1.8}" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="${paths[n]}"/></svg>`
const logo=`<svg viewBox="0 0 32 32"><path fill="#007AFF" d="M2 14Q2 12 4 10L13 3Q16 .8 19 3L29 11Q30 12 30 15V25Q30 30 25 30H7Q2 30 2 25Z"/><path fill="white" d="M8 17Q8 10 16 15Q24 10 24 17Q24 21 16 25Q8 21 8 17"/></svg>`
document.querySelector('.logo').innerHTML=logo+'<b>安寓家</b><span>'+document.title.split(' · ')[1]+'</span>'
document.querySelector('header .center').insertAdjacentHTML('afterbegin',icon('reset'))
const status=`<div class="status">9:41<svg viewBox="0 0 66 16" fill="currentColor"><rect x="0" y="9" width="3" height="4" rx="1"/><rect x="4.5" y="7" width="3" height="6" rx="1"/><rect x="9" y="4" width="3" height="9" rx="1"/><rect x="13.5" y="2" width="3" height="11" rx="1"/><path d="M21 6Q29-2 37 6L35 8Q29 2 23 8ZM24 9Q29 4 34 9L32 11Q29 8 26 11ZM27 12Q29 10 31 12L29 14Z"/><rect x="42" y="3" width="21" height="10" rx="3" stroke="currentColor" fill="none"/><rect x="44" y="5" width="17" height="6" rx="1.5"/><rect x="64" y="6" width="2" height="4" rx="1"/></svg></div>`
function avatar(me=false){
return `<svg class="avatar" viewBox="0 0 48 48"><rect width="48" height="48" fill="${me?'#cddfef':'#f6d6ac'}"/><path fill="#3b302c" d="${me?'M10 22Q5 4 24 5T37 22Z':'M7 35Q6 4 24 4T41 35Q27 45 7 35'}"/><path fill="${me?'#305677':'#f9f4e7'}" d="M6 51Q7 34 24 34T42 51"/><path stroke="#edb58c" stroke-width="7" stroke-linecap="round" d="M24 30v6"/><path fill="#ffd1a9" d="M12 20Q12 10 24 10T36 20Q36 34 24 34T12 20"/><path fill="#3b302c" d="M10 23Q9 7 24 7T38 23Q32 21 29 13Q21 20 10 20"/><path stroke="#342b26" stroke-width="2" stroke-linecap="round" d="M19 23v1m10-1v1"/><path d="M21 28q3 3 6 0" fill="none" stroke="#b7573c" stroke-width="1.5"/>${me?'<path stroke="#2b3033" fill="none" d="M14 21h8v5h-8zm8 2h4m0-2h8v5h-8z"/>':''}</svg>`
}
const homes=[
['春江花月','南向阳光两居','上城','钱江路',4200,2,78,'南','中楼层',0,'林女士','客厅朝南，午后阳光能照到沙发。阳台可晾晒，两个卧室都有独立衣柜。','押一付三'],
['万家花城','奶油风一居','拱墅','丰潭路',2800,1,46,'东南','高楼层',3,'徐女士','餐厨一体，卧室独立，适合一到两人入住。','押一付一'],
['白马公寓','带阳台主卧','西湖','文三路',1800,1,21,'南','低楼层',8,'许女士','主卧带阳台，厨房和洗衣机与室友共用。','押一付一'],
['滨江新苑','通透三居','滨江','江南大道',5600,3,108,'南北','中楼层',2,'李女士','客厅带落地窗，三个房间都能独立使用。','押一付三']
].map(([name,title,area,road,price,rooms,size,face,floor,photo,owner,desc,pay],id)=>({id,name,title,area,road,price,rooms,size,face,floor,photo,owner,desc,pay,type:id==2?'合租':'整租',layout:id==2?'主卧':rooms+'室1厅',images:[photo,6,1]}))
const money=h=>`<span class="price"><b>${h.price}</b> 元/月</span>`
const info=h=>`${h.layout} · ${h.size}㎡ · ${h.face}向 · ${h.area}区`
const title=h=>h.name+' · '+h.title
const photo=(h,i=0)=>`<img src="rooms/${h.images[i]}.jpg" alt="${h.name}室内示意图">`
const esc=v=>v.replaceAll('&','&amp;').replaceAll('<','&lt;').replaceAll('>','&gt;').replaceAll('"','&quot;')
const btn=(label,act,cls='',aria='')=>`<button type="button" class="${cls}" data-act="${act}" ${aria?'aria-label="'+aria+'"':''}>${label}</button>`
const round=(name,act,aria,cls='')=>btn(icon(name),act,'round '+cls,aria)
const bar=(label,right='')=>`<div class="bar">${round('back','back','返回')}<div>${label}</div>${right||'<div class="round"></div>'}</div>`
function close(s){s.el.querySelector('.overlay')?.remove()}
function sheet(s,name,body){
close(s)
s.el.insertAdjacentHTML('beforeend',`<div class="overlay"><div class="sheet"><div class="between"><h2>${name}</h2>${round('close','close','关闭')}</div>${body}</div></div>`)
}
function toast(s,t){
s.el.querySelector('.toast')?.remove()
const el=document.createElement('div');el.className='toast';el.textContent=t;s.el.append(el);setTimeout(()=>el.remove(),1850)
}
const localDate=d=>new Date(d.getTime()-d.getTimezoneOffset()*60000).toISOString().slice(0,16)
function menu(name,act){return btn(name+icon('next'),act,'line')}

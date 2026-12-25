const C=['3','4','5-1','5-2','6-1','6-2','6-3','7-1','7-2','8-1','8-2','9-1','9-2','10-1','10-2','11-1','11-2'], $=x=>document.getElementById(x);
let lessons=[],switchAt='14:15',clockTimer=null,selectedClass='6-3',dateTarget='';
const parts=()=>Object.fromEntries(new Intl.DateTimeFormat('en-CA',{timeZone:'Europe/Saratov',year:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',second:'2-digit',hourCycle:'h23'}).formatToParts(new Date()).map(x=>[x.type,x.value]));
const m=x=>{let a=String(x||'0:0').split(':');return +a[0]*60 + +a[1]},add=(s,n)=>{let d=new Date(s+'T12:00:00Z');d.setUTCDate(d.getUTCDate()+n);return d.toISOString().slice(0,10)};
const esc=x=>String(x??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
async function api(path){const r=await fetch(path,{credentials:'same-origin',cache:'no-store',headers:{Accept:'application/json'}});let d;try{d=await r.json()}catch{throw Error('Сервер J5 вернул некорректный ответ ('+r.status+').')}if(!r.ok||d.ok===false)throw Error(d.error||('Ошибка сервера J5: '+r.status));return d}
async function cloud(){
 const p=parts(),today=p.year+'-'+p.month+'-'+p.day,now=+p.hour*60 + +p.minute;
 const first=await api('/api/v2/public/schedule/current?class_name='+encodeURIComponent(selectedClass)+'&date='+today);
 const current=first.current||{};switchAt=String(current.schedule_switch_time||switchAt).slice(0,5);
 dateTarget=now<m(switchAt)?today:add(today,1);
 const d=dateTarget===today?first:await api('/api/v2/public/schedule/current?class_name='+encodeURIComponent(selectedClass)+'&date='+dateTarget);
 const cur=d.current||{},data=cur.schedule_data||{},entry=(data.classes||{})[selectedClass]||(data.class===selectedClass?data:null),archive=d.archive;
 const source=now<m(switchAt)&&archive&&Array.isArray(archive.lessons)?archive.lessons:(entry&&entry.lessons)||[];
 lessons=source.slice().sort((a,b)=>m(a.start)-m(b.start));
 $('dayLabel').textContent=dateTarget===today?'РАСПИСАНИЕ НА СЕГОДНЯ':'РАСПИСАНИЕ НА СЛЕДУЮЩИЙ ДЕНЬ';
 $('dateTitle').textContent=new Intl.DateTimeFormat('ru-RU',{day:'numeric',month:'long',weekday:'long',timeZone:'Europe/Saratov'}).format(new Date(dateTarget+'T12:00:00+04:00'));
 $('status').textContent='Саратов · данные J5 · '+(cur.updated_at?new Intl.DateTimeFormat('ru-RU',{hour:'2-digit',minute:'2-digit',timeZone:'Europe/Saratov'}).format(new Date(cur.updated_at)):'сервер доступен');
 $('classSelect').value=selectedClass;render();
 const payload={class_name:selectedClass,date:dateTarget,lessons};
 if(window.AndroidBridge?.updateScheduleWidget)window.AndroidBridge.updateScheduleWidget(JSON.stringify(payload));
}
function render(){
 let p=parts(),n=+p.hour*60 + +p.minute,cur=lessons.find(x=>n>=m(x.start)&&n<m(x.end)),next=lessons.find(x=>m(x.start)>n),focus=cur||next;
 $('lessonCount').textContent=lessons.length+' уроков';
 $('heroLabel').textContent=cur?'ИДЁТ СЕЙЧАС':next?'СЛЕДУЮЩИЙ УРОК':'НА СЕГОДНЯ ВСЁ';
 $('heroTitle').textContent=focus?focus.subject:'Уроки закончились';
 $('heroMeta').textContent=focus?focus.start+'–'+focus.end+(focus.room?' · Кабинет '+focus.room:''):'Можно выдохнуть. Расписание выполнено.';
 let left=focus?m(cur?cur.end:next.start)-n-1:0;
 $('timer').textContent=focus?String(Math.max(0,Math.floor(left/60))).padStart(2,'0')+':'+String(Math.max(0,left%60)).padStart(2,'0'):'✓';
 $('lessons').innerHTML=lessons.length?lessons.map((x,i)=>{let done=m(x.end)<=n,active=x===cur,up=x===next;return '<article class="lesson '+(active?'current':done?'done':'')+'"><div><div class="num">УРОК '+esc(x.number||i+1)+'</div><div class="times">'+esc(x.start)+'<br>'+esc(x.end)+'</div></div><div><div class="subject">'+esc(x.subject)+'</div><div class="room">'+(x.room?'Кабинет '+esc(x.room):'Кабинет не указан')+'</div></div>'+(active?'<span class="tag now">ИДЁТ</span>':up?'<span class="tag next">ДАЛЕЕ</span>':done?'<span class="tag">ПРОШЁЛ</span>':'')+'</article>'}).join(''):'<div class="notice">Для этого класса расписание пока не опубликовано.</div>';
}
$('classSelect').innerHTML=C.map(c=>'<option value="'+c+'">'+c+' класс</option>').join('');
selectedClass=C.includes(localStorage.getItem('ms-class'))?localStorage.getItem('ms-class'):'6-3';$('classSelect').value=selectedClass;
$('refresh').onclick=()=>cloud().catch(e=>$('status').textContent=e.message);
$('classSelect').onchange=()=>{selectedClass=$('classSelect').value;localStorage.setItem('ms-class',selectedClass);cloud().catch(e=>$('status').textContent=e.message)};
$('themeToggle').onclick=()=>{document.body.classList.toggle('light-theme');$('themeToggle').textContent=document.body.classList.contains('light-theme')?'◑':'◐'};
let promptEvent;window.addEventListener('beforeinstallprompt',e=>{e.preventDefault();promptEvent=e;$('install').classList.remove('hidden')});
$('install').onclick=()=>{if(promptEvent)promptEvent.prompt();else alert('В Safari нажми «Поделиться» → «На экран Домой».')};
cloud().then(()=>{if(clockTimer)clearInterval(clockTimer);clockTimer=setInterval(render,1000)}).catch(e=>{$('status').textContent=e.message});

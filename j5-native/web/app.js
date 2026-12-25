const C=['3','4','5-1','5-2','6-1','6-2','6-3','7-1','7-2','8-1','8-2','9-1','9-2','10-1','10-2','11-1','11-2'], $=x=>document.getElementById(x);
let lessons=[],switchAt='14:15',clockTimer=null,healthTimer=null,selectedClass='6-3',dateTarget='',scheduleUpdatedAt='',lastServerSyncAt=0,refreshTask=null,renderedLessonsKey='';
const CACHE_KEY='myschedule.schedule.cache.v2';
const parts=()=>Object.fromEntries(new Intl.DateTimeFormat('en-CA',{timeZone:'Europe/Saratov',year:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',second:'2-digit',hourCycle:'h23'}).formatToParts(new Date()).map(x=>[x.type,x.value]));
const m=x=>{let a=String(x||'0:0').split(':');return +a[0]*60 + +a[1]},add=(s,n)=>{let d=new Date(s+'T12:00:00Z');d.setUTCDate(d.getUTCDate()+n);return d.toISOString().slice(0,10)};
const esc=x=>String(x??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const timeLabel=stamp=>stamp?new Intl.DateTimeFormat('ru-RU',{hour:'2-digit',minute:'2-digit',timeZone:'Europe/Saratov'}).format(new Date(stamp)):'—';
const dateTimeLabel=stamp=>stamp?new Intl.DateTimeFormat('ru-RU',{day:'2-digit',month:'2-digit',hour:'2-digit',minute:'2-digit',timeZone:'Europe/Saratov'}).format(new Date(stamp)):'время неизвестно';
function setServer(ok){const el=$('serverState');if(!el)return;el.classList.toggle('is-online',ok);el.classList.toggle('is-offline',!ok);el.querySelector('.state-label').textContent=ok?'J5 ОНЛАЙН':'J5 НЕДОСТУПЕН';}
function setSync(label,kind='idle'){const el=$('syncState');if(!el)return;el.className='sync-state '+kind;el.textContent=label;}
async function api(path){const r=await fetch(path,{credentials:'omit',cache:'no-store',headers:{Accept:'application/json'}});let d;try{d=await r.json()}catch{throw Error('Некорректный ответ сервера ('+r.status+').')}if(!r.ok||d.ok===false)throw Error(d.error||('Ошибка сервера: '+r.status));return d;}
function cacheKey(){return CACHE_KEY+'.'+selectedClass;}
function restoreCache(){try{const x=JSON.parse(localStorage.getItem(cacheKey())||'null');if(!x||!Array.isArray(x.lessons))return false;lessons=x.lessons;dateTarget=x.date||'';scheduleUpdatedAt=x.scheduleUpdatedAt||'';lastServerSyncAt=Number(x.lastServerSyncAt||x.lastSyncAt)||0;renderedLessonsKey='';$('classSelect').value=selectedClass;if(dateTarget){$('dayLabel').textContent='СОХРАНЁННОЕ РАСПИСАНИЕ';$('dateTitle').textContent=new Intl.DateTimeFormat('ru-RU',{day:'numeric',month:'long',weekday:'long',timeZone:'Europe/Saratov'}).format(new Date(dateTarget+'T12:00:00+04:00'));}render();$('lastSync').textContent='Последняя синхронизация с сервером: '+dateTimeLabel(lastServerSyncAt);setSync(lastServerSyncAt?'СОХРАНЕНА ПОСЛЕДНЯЯ СИНХРОНИЗАЦИЯ':'ОЖИДАЕТ СИНХРОНИЗАЦИИ','cached');return true;}catch{return false;}}
function saveCache(){try{localStorage.setItem(cacheKey(),JSON.stringify({lessons,date:dateTarget,scheduleUpdatedAt,lastServerSyncAt}));}catch{}}
async function pingServer(){const checkedAt=Date.now();try{await api('/health');setServer(true);$('serverChecked').textContent='Сервер проверен: '+dateTimeLabel(checkedAt);return true;}catch{setServer(false);$('serverChecked').textContent='Нет ответа от J5 · проверено '+timeLabel(checkedAt);return false;}}
async function cloud(){
 if(refreshTask)return refreshTask;
 refreshTask=(async()=>{
  setSync('СИНХРОНИЗАЦИЯ…','syncing');
  const alive=await pingServer();
  if(!alive){setSync('НЕТ СВЯЗИ С СЕРВЕРОМ','offline');$('status').textContent='Показаны последние сохранённые данные';return false;}
  try{
   const p=parts(),today=p.year+'-'+p.month+'-'+p.day,now=+p.hour*60 + +p.minute;
   const first=await api('/api/v2/public/schedule/current?class_name='+encodeURIComponent(selectedClass)+'&date='+today);
   const current=first.current||{};const nextSwitch=String(current.schedule_switch_time||switchAt).slice(0,5);
   const target=now<m(nextSwitch)?today:add(today,1);
   const data=target===today?first:await api('/api/v2/public/schedule/current?class_name='+encodeURIComponent(selectedClass)+'&date='+target);
   const cur=data.current||{},schedule=cur.schedule_data||{},entry=(schedule.classes||{})[selectedClass]||(schedule.class===selectedClass?schedule:null),archive=data.archive;
   const source=now<m(nextSwitch)&&archive&&Array.isArray(archive.lessons)?archive.lessons:(entry&&entry.lessons)||[];
   const fresh=source.slice().sort((a,b)=>m(a.start)-m(b.start));
   const signature=JSON.stringify(fresh);
   const changed=signature!==JSON.stringify(lessons)||target!==dateTarget;
   lessons=fresh;dateTarget=target;scheduleUpdatedAt=cur.updated_at||'';lastServerSyncAt=Date.now();switchAt=nextSwitch;
   saveCache();
   $('dayLabel').textContent=target===today?'РАСПИСАНИЕ НА СЕГОДНЯ':'РАСПИСАНИЕ НА СЛЕДУЮЩИЙ ДЕНЬ';
   $('dateTitle').textContent=new Intl.DateTimeFormat('ru-RU',{day:'numeric',month:'long',weekday:'long',timeZone:'Europe/Saratov'}).format(new Date(target+'T12:00:00+04:00'));
   $('status').textContent='Саратов · база J5';
   $('lastSync').textContent='Последняя синхронизация с сервером: '+dateTimeLabel(lastServerSyncAt);
   $('scheduleChanged').textContent='Расписание изменено: '+(scheduleUpdatedAt?dateTimeLabel(scheduleUpdatedAt):'время неизвестно');
   setSync('СИНХРОНИЗИРОВАНО','online');
   $('classSelect').value=selectedClass;
   if(changed)renderedLessonsKey='';
   render();
   const payload={class_name:selectedClass,date:dateTarget,lessons};
   if(window.AndroidBridge?.updateScheduleWidget)window.AndroidBridge.updateScheduleWidget(JSON.stringify(payload));
   return true;
  }catch(e){
   setSync('ОШИБКА СИНХРОНИЗАЦИИ','offline');
   $('status').textContent='Сервер отвечает, но расписание не обновлено';
   return false;
  }
 })().finally(()=>{refreshTask=null;});
 return refreshTask;
}
function render(){
 const p=parts(),n=+p.hour*60 + +p.minute,cur=lessons.find(x=>n>=m(x.start)&&n<m(x.end)),next=lessons.find(x=>m(x.start)>n),focus=cur||next;
 $('lessonCount').textContent=lessons.length+' уроков';
 $('heroLabel').textContent=cur?'ИДЁТ СЕЙЧАС':next?'СЛЕДУЮЩИЙ УРОК':'НА СЕГОДНЯ ВСЁ';
 $('heroTitle').textContent=focus?focus.subject:'Уроки закончились';
 $('heroMeta').textContent=focus?focus.start+'–'+focus.end+(focus.room?' · Кабинет '+focus.room:''):'Можно выдохнуть. Расписание выполнено.';
 const left=focus?m(cur?cur.end:next.start)-n-1:0;
 $('timer').textContent=focus?String(Math.max(0,Math.floor(left/60))).padStart(2,'0')+':'+String(Math.max(0,left%60)).padStart(2,'0'):'✓';
 const key=JSON.stringify(lessons.map(x=>[x.number,x.subject,x.start,x.end,x.room]));
 if(key!==renderedLessonsKey){
  renderedLessonsKey=key;
  $('lessons').innerHTML=lessons.length?lessons.map((x,i)=>'<article class="lesson" data-lesson-index="'+i+'"><div><div class="num">УРОК '+esc(x.number||i+1)+'</div><div class="times">'+esc(x.start)+'<br>'+esc(x.end)+'</div></div><div><div class="subject">'+esc(x.subject)+'</div><div class="room">'+(x.room?'Кабинет '+esc(x.room):'Кабинет не указан')+'</div></div><span class="tag state-tag" hidden></span></article>').join(''):'<div class="notice">Для этого класса расписание пока не опубликовано.</div>';
 }
 Array.from($('lessons').querySelectorAll('[data-lesson-index]')).forEach((card,i)=>{
  const lesson=lessons[i];if(!lesson)return;
  const done=m(lesson.end)<=n,active=n>=m(lesson.start)&&n<m(lesson.end),up=!active&&!done&&!lessons.slice(0,i).some(x=>m(x.end)>n);
  card.classList.toggle('current',active);card.classList.toggle('done',done);
  const tag=card.querySelector('.state-tag');
  tag.hidden=!(active||up||done);tag.textContent=active?'ИДЁТ':up?'ДАЛЕЕ':'ПРОШЁЛ';
  tag.className='tag state-tag'+(active?' now':up?' next':'');
 });
}
$('classSelect').innerHTML=C.map(c=>'<option value="'+c+'">'+c+' класс</option>').join('');
selectedClass=C.includes(localStorage.getItem('ms-class'))?localStorage.getItem('ms-class'):'6-3';$('classSelect').value=selectedClass;
$('refresh').onclick=()=>cloud();
$('classSelect').onchange=()=>{selectedClass=$('classSelect').value;localStorage.setItem('ms-class',selectedClass);renderedLessonsKey='';restoreCache();cloud();};
$('themeToggle').onclick=()=>{document.body.classList.toggle('light-theme');$('themeToggle').textContent=document.body.classList.contains('light-theme')?'◑':'◐'};
let promptEvent;window.addEventListener('beforeinstallprompt',e=>{e.preventDefault();promptEvent=e;$('install').classList.remove('hidden')});
$('install').onclick=()=>{if(promptEvent)promptEvent.prompt();else alert('В Safari нажми «Поделиться» → «На экран Домой».')};
restoreCache();
cloud();
if(clockTimer)clearInterval(clockTimer);clockTimer=setInterval(render,1000);
if(healthTimer)clearInterval(healthTimer);healthTimer=setInterval(pingServer,30000);
setInterval(()=>{if(!document.hidden)cloud();},60*60*1000);

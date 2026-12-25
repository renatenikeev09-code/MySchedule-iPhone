const C=['3','4','5-1','5-2','6-1','6-2','6-3','7-1','7-2','8-1','8-2','9-1','9-2','10-1','10-2','11-1','11-2'],$=x=>document.getElementById(x);
let profile=null,raw=null,lessons=[],switchAt='14:15',teacherRows=[],tab='home',clockTimer=null;
const parts=()=>Object.fromEntries(new Intl.DateTimeFormat('en-CA',{timeZone:'Europe/Saratov',year:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',second:'2-digit',hourCycle:'h23'}).formatToParts(new Date()).map(x=>[x.type,x.value]));
const m=x=>{let a=String(x||'0:0').split(':');return +a[0]*60 + +a[1]},add=(s,n)=>{let d=new Date(s+'T12:00:00Z');d.setUTCDate(d.getUTCDate()+n);return d.toISOString().slice(0,10)};
const esc=x=>String(x??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
async function api(path,options={}){const r=await fetch(path,{credentials:'same-origin',cache:'no-store',...options,headers:{'Accept':'application/json',...(options.headers||{})}});let d;try{d=await r.json()}catch{throw Error('Сервер J5 вернул некорректный ответ ('+r.status+').')}if(!r.ok||d.ok===false)throw Error(d.error||('Ошибка сервера J5: '+r.status));return d}
function login(msg){$('login').classList.remove('hidden');$('app').classList.add('hidden');if(msg){$('loginError').textContent=msg;$('loginError').classList.remove('hidden')}else $('loginError').classList.add('hidden')}
async function profileLoad(){const d=await api('/api/v2/me');profile=d.profile;if(!profile)throw Error('Сервер J5 не вернул профиль пользователя.')}
async function cloud(){const p=parts(),today=p.year+'-'+p.month+'-'+p.day,now=+p.hour*60 + +p.minute,target=now<m(switchAt)?today:add(today,1),cls=profile.role==='student'?(profile.class_name||'6-3'):$('classSelect').value;
const d=await api('/api/v2/schedule/current?class_name='+encodeURIComponent(cls)+'&date='+encodeURIComponent(target));
const current=d.current||{},data=current.schedule_data||{},entry=(data.classes||{})[cls]||(data.class===cls?data:null),archive=d.archive;
raw=data;switchAt=String(current.schedule_switch_time||switchAt).slice(0,5);
const source=now<m(switchAt)&&archive&&Array.isArray(archive.lessons)?archive.lessons:(entry&&entry.lessons)||[];
lessons=source.slice().sort((a,b)=>m(a.start)-m(b.start));
if(window.AndroidBridge&&typeof window.AndroidBridge.updateScheduleWidget==='function'){try{window.AndroidBridge.updateScheduleWidget(JSON.stringify({date:target,className:cls,lessons:lessons,updatedAt:current.updated_at||''}));}catch(e){}}
$('dateTitle').textContent=new Intl.DateTimeFormat('ru-RU',{weekday:'long',day:'numeric',month:'long',timeZone:'Europe/Saratov'}).format(new Date(target+'T12:00:00+04:00'));
$('dayLabel').textContent=target===today?'РАСПИСАНИЕ НА СЕГОДНЯ':'РАСПИСАНИЕ НА СЛЕДУЮЩИЙ ДЕНЬ';
$('status').textContent='Саратов · обновлено '+(current.updated_at?new Intl.DateTimeFormat('ru-RU',{hour:'2-digit',minute:'2-digit',timeZone:'Europe/Saratov'}).format(new Date(current.updated_at)):'с сервера J5');
$('classSelect').value=cls;render();if(profile.role==='teacher')await teacherLoad(target)}
function render(){let p=parts(),n=+p.hour*60 + +p.minute,cur=lessons.find(x=>n>=m(x.start)&&n<m(x.end)),next=lessons.find(x=>m(x.start)>n),focus=cur||next;
$('lessonCount').textContent=lessons.length+' уроков';$('heroLabel').textContent=cur?'ИДЁТ СЕЙЧАС':next?'СЛЕДУЮЩИЙ УРОК':'НА СЕГОДНЯ ВСЁ';$('heroTitle').textContent=focus?focus.subject:'Уроки закончились';$('heroMeta').textContent=focus?focus.start+'–'+focus.end+(focus.room?' · Кабинет '+focus.room:''):'Можно выдохнуть. Расписание выполнено.';
let left=focus?m(cur?cur.end:next.start)-n-1:0;$('timer').textContent=focus?String(Math.max(0,Math.floor(left/60))).padStart(2,'0')+':'+String(Math.max(0,left%60)).padStart(2,'0'):'✓';
$('lessons').innerHTML=lessons.length?lessons.map((x,i)=>{let done=m(x.end)<=n,active=x===cur,up=x===next;return '<article class="lesson '+(active?'current':done?'done':'')+'"><div><div class="num">УРОК '+esc(x.number||i+1)+'</div><div class="times">'+esc(x.start)+'<br>'+esc(x.end)+'</div></div><div><div class="subject">'+esc(x.subject)+'</div><div class="room">'+(x.room?'Кабинет '+esc(x.room):'Кабинет не указан')+'</div></div>'+(active?'<span class="tag now">ИДЁТ</span>':up?'<span class="tag next">ДАЛЕЕ</span>':done?'<span class="tag">ПРОШЁЛ</span>':'')+'</article>'}).join(''):'<div class="notice">Для этого класса расписание пока не опубликовано.</div>'}
async function teacherLoad(date){const d=await api('/api/v2/teacher/archive?date='+encodeURIComponent(date));teacherRows=[];(d.items||[]).forEach(row=>(row.lessons||[]).forEach((x,i)=>teacherRows.push({...x,class_name:row.class_name,number:x.number||i+1})));$('teacherClass').innerHTML='<option value="">Все классы</option>'+C.map(c=>'<option value="'+c+'">'+c+'</option>').join('');teacherRender()}
function teacherRender(){let f=$('teacherClass').value,arr=teacherRows.filter(x=>(!f||x.class_name===f)&&(!profile.teacher_subject||String(x.subject||'').toLowerCase().includes(profile.teacher_subject.toLowerCase()))).sort((a,b)=>m(a.start)-m(b.start));$('teacherSub').textContent=arr.length+' уроков · '+(profile.teacher_subject||'все предметы');$('teacherLessons').innerHTML=arr.map(x=>'<article class="lesson"><div><div class="num">'+esc(x.class_name)+'</div><div class="times">'+esc(x.start)+'–'+esc(x.end)+'</div></div><div><div class="subject">'+esc(x.subject)+'</div><div class="room">'+esc(x.room)+'</div></div><span class="tag">'+esc(x.number)+'</span></article>').join('')||'<p class="muted">Расписание учителя не найдено.</p>'}
function showTab(t){tab=t;['home','teacher','profile'].forEach(x=>{$(x+'View').classList.toggle('hidden',x!==t);document.querySelector('[data-tab='+x+']')?.classList.toggle('active',x===t)})}
const appLoginMode=new URLSearchParams(location.search).get('app_login')==='1';
async function handoffExistingBrowserSession(){
 if(!appLoginMode)return false;
 try{
  await profileLoad();
  const d=await api('/api/v2/auth/handoff/create',{method:'POST',headers:{'Content-Type':'application/json'},body:'{}'});
  if(!d.handoff_ticket)throw Error('J5 не выдал билет возврата в приложение.');
  location.replace('myschedule://auth-callback?ticket='+encodeURIComponent(d.handoff_ticket));
  return true;
 }catch(e){if(String(e.message).includes('unauthorized')){profile=null;return false;}throw e;}
}
async function init(){try{
 if(await handoffExistingBrowserSession())return;
 await profileLoad();
 $('login').classList.add('hidden');$('app').classList.remove('hidden');
 $('profileName').textContent=profile.display_name||'Ученик';$('profileEmail').textContent=profile.email||'';$('profileClass').textContent=profile.class_name||'—';$('profileRole').textContent=profile.role==='teacher'?'Учитель':'Ученик';
 $('classSelect').innerHTML=C.map(c=>'<option value="'+c+'">'+c+' класс</option>').join('');$('classSelect').disabled=profile.role==='student';$('classSelect').value=profile.class_name||localStorage.getItem('ms-class')||'6-3';$('rolePill').textContent=profile.role==='teacher'?'УЧИТЕЛЬ':'УЧЕНИК';
 if(profile.role==='teacher')$('teacherTab').classList.remove('hidden');await cloud();
 if(clockTimer)clearInterval(clockTimer);clockTimer=setInterval(()=>{if(tab==='home')render()},1000);
 }catch(e){if(String(e.message).includes('unauthorized'))login();else login(e.message)}
}
async function googleCredential(response){try{const appLogin=new URLSearchParams(location.search).get('app_login')==='1';const d=await api('/api/v2/auth/google',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({credential:response.credential,handoff:appLogin})});if(appLogin){if(!d.handoff_ticket)throw Error('J5 не выдал билет возврата в приложение.');location.href='myschedule://auth-callback?ticket='+encodeURIComponent(d.handoff_ticket);return}await init()}catch(e){login(e.message||'Не удалось войти через Google.')}}
window.handleAppAuthTicket=async ticket=>{try{await api('/api/v2/auth/handoff',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({ticket})});await init()}catch(e){login('Не удалось завершить вход: '+e.message)}};
async function setupGoogle(){const button=$('google');if(window.AndroidBridge&&typeof window.AndroidBridge.openBrowserLogin==='function'){button.onclick=()=>window.AndroidBridge.openBrowserLogin();return}
try{const cfg=await api('/api/v2/config');if(!cfg.google_client_id)throw Error('На J5 не настроен Google Sign-In.');const started=Date.now();while(!window.google?.accounts?.id&&Date.now()-started<12000)await new Promise(r=>setTimeout(r,100));if(!window.google?.accounts?.id)throw Error('Не удалось загрузить Google Sign-In.');google.accounts.id.initialize({client_id:cfg.google_client_id,callback:googleCredential,auto_select:false});button.onclick=()=>google.accounts.id.prompt(n=>{if(n.isNotDisplayed?.()||n.isSkippedMoment?.())login('Google не открыл окно входа. Попробуй ещё раз.')})}catch(e){button.onclick=()=>login(e.message)}}
$('refresh').onclick=()=>cloud().catch(e=>$('status').textContent=e.message);$('classSelect').onchange=()=>{localStorage.setItem('ms-class',$('classSelect').value);cloud().catch(e=>$('status').textContent=e.message)};$('teacherClass').onchange=teacherRender;$('logout').onclick=async()=>{try{await api('/api/v2/auth/logout',{method:'POST'})}finally{profile=null;login();location.reload()}};
document.querySelectorAll('[data-tab]').forEach(b=>b.onclick=()=>showTab(b.dataset.tab));
const themeToggle=$('themeToggle');if(themeToggle)themeToggle.onclick=()=>{document.body.classList.toggle('light-theme');themeToggle.textContent=document.body.classList.contains('light-theme')?'◑':'◐'};
const heroTilt=$('heroCard');if(heroTilt){heroTilt.addEventListener('pointermove',e=>{if(window.matchMedia('(prefers-reduced-motion: reduce)').matches)return;const r=heroTilt.getBoundingClientRect(),x=(e.clientX-r.left)/r.width-.5,y=(e.clientY-r.top)/r.height-.5;heroTilt.style.setProperty('--tilt-x',(-y*3.2).toFixed(2)+'deg');heroTilt.style.setProperty('--tilt-y',(x*3.2).toFixed(2)+'deg')});heroTilt.addEventListener('pointerleave',()=>{heroTilt.style.setProperty('--tilt-x','0deg');heroTilt.style.setProperty('--tilt-y','0deg')})}
let promptEvent;window.addEventListener('beforeinstallprompt',e=>{e.preventDefault();promptEvent=e;$('install').classList.remove('hidden')});$('install').onclick=()=>{if(promptEvent)promptEvent.prompt();else alert('В Safari нажми «Поделиться» → «На экран Домой».')};
if('serviceWorker'in navigator)navigator.serviceWorker.register('./sw.js').catch(()=>{});
setupGoogle();init();

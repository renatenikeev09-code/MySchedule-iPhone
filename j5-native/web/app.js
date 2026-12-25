import {createClient} from 'https://cdn.jsdelivr.net/npm/@supabase/supabase-js@2/+esm';
const URL='https://hpxjnzdhybdqjqwmmcmn.supabase.co',KEY='eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJpc3MiOiJzdXBhYmFzZSIsInJlZiI6ImhweGpuemRoeWJkcWpxd21tY21uIiwicm9sZSI6ImFub24iLCJpYXQiOjE3OTU4OTU0MTAsImV4cCI6MjExMTQ3MTQxMH0.Uv1epJLCM3b_JHPg_f1G_5CWAFtw6C6L65mPmPuyXGM';
const db=createClient(URL,KEY,{auth:{flowType:'pkce',persistSession:true,autoRefreshToken:true,detectSessionInUrl:true}});
const C=['3','4','5-1','5-2','6-1','6-2','6-3','7-1','7-2','8-1','8-2','9-1','9-2','10-1','10-2','11-1','11-2'],$=x=>document.getElementById(x);
let user,profile,raw,lessons=[],switchAt='14:15',teacherRows=[],tab='home';
const parts=()=>Object.fromEntries(new Intl.DateTimeFormat('en-CA',{timeZone:'Europe/Saratov',year:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',second:'2-digit',hourCycle:'h23'}).formatToParts(new Date()).map(x=>[x.type,x.value]));
const m=x=>{let a=String(x||'0:0').split(':');return +a[0]*60 + +a[1]},add=(s,n)=>{let d=new Date(s+'T12:00:00Z');d.setUTCDate(d.getUTCDate()+n);return d.toISOString().slice(0,10)};
const esc=x=>String(x||'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
function login(msg){$('login').classList.remove('hidden');$('app').classList.add('hidden');if(msg){$('loginError').textContent=msg;$('loginError').classList.remove('hidden')}}
async function profileLoad(){let r=await db.from('profiles').select('id,display_name,role,requested_role,account_status,class_name,teacher_subject').eq('id',user.id).maybeSingle();if(r.error)throw r.error;if(!r.data)throw Error('Профиль MySchedule не найден.');profile=r.data}
async function cloud(){let r=await db.from('school_schedule_current').select('schedule_data,schedule_switch_time,updated_at').eq('id',1).maybeSingle();if(r.error)throw r.error;if(!r.data)throw Error('Нет опубликованного расписания');raw=r.data.schedule_data;switchAt=String(r.data.schedule_switch_time||'14:15').slice(0,5);
let p=parts(),today=p.year+'-'+p.month+'-'+p.day,now=+p.hour*60 + +p.minute,target=now<m(switchAt)?today:add(today,1),cls=profile.role==='student'?(profile.class_name||'6-3'):$('classSelect').value;
let ar=await db.from('school_schedule_archive').select('lessons').eq('schedule_date',target).eq('class_name',cls).maybeSingle(),entry=(raw.classes||{})[cls]||(raw.class===cls?raw:null);
let source=now<m(switchAt)&&ar.data&&ar.data.lessons?ar.data.lessons:(entry&&entry.lessons)||[];
lessons=source.slice().sort((a,b)=>m(a.start)-m(b.start));
$('dateTitle').textContent=new Intl.DateTimeFormat('ru-RU',{weekday:'long',day:'numeric',month:'long',timeZone:'Europe/Saratov'}).format(new Date(target+'T12:00:00+04:00'));
$('dayLabel').textContent=target===today?'РАСПИСАНИЕ НА СЕГОДНЯ':'РАСПИСАНИЕ НА СЛЕДУЮЩИЙ ДЕНЬ';
$('status').textContent='Саратов · обновлено '+new Intl.DateTimeFormat('ru-RU',{hour:'2-digit',minute:'2-digit',timeZone:'Europe/Saratov'}).format(new Date(r.data.updated_at));
$('classSelect').value=cls;render();if(profile.role==='teacher')await teacherLoad(target)}
function render(){let p=parts(),n=+p.hour*60 + +p.minute,cur=lessons.find(x=>n>=m(x.start)&&n<m(x.end)),next=lessons.find(x=>m(x.start)>n),focus=cur||next;
$('lessonCount').textContent=lessons.length+' уроков';
$('heroLabel').textContent=cur?'ИДЁТ СЕЙЧАС':next?'СЛЕДУЮЩИЙ УРОК':'НА СЕГОДНЯ ВСЁ';
$('heroTitle').textContent=focus?focus.subject:'Уроки закончились';
$('heroMeta').textContent=focus?focus.start+'–'+focus.end+(focus.room?' · Кабинет '+focus.room:''):'Можно выдохнуть. Расписание выполнено.';
let left=focus?m(cur?cur.end:next.start)-n-1:0;$('timer').textContent=focus?String(Math.max(0,Math.floor(left/60))).padStart(2,'0')+':'+String(Math.max(0,left%60)).padStart(2,'0'):'✓';
$('lessons').innerHTML=lessons.length?lessons.map((x,i)=>{let done=m(x.end)<=n,active=x===cur,up=x===next;return '<article class="lesson '+(active?'current':done?'done':'')+'"><div><div class="num">УРОК '+esc(x.number||i+1)+'</div><div class="times">'+esc(x.start)+'<br>'+esc(x.end)+'</div></div><div><div class="subject">'+esc(x.subject)+'</div><div class="room">'+(x.room?'Кабинет '+esc(x.room):'Кабинет не указан')+'</div></div>'+(active?'<span class="tag now">ИДЁТ</span>':up?'<span class="tag next">ДАЛЕЕ</span>':done?'<span class="tag">ПРОШЁЛ</span>':'')+'</article>'}).join(''):'<div class="notice">Для этого класса расписание пока не опубликовано.</div>'}
async function teacherLoad(date){let r=await db.from('school_schedule_archive').select('class_name,lessons').eq('schedule_date',date).order('class_name');teacherRows=[];(r.data||[]).forEach(row=>(row.lessons||[]).forEach((x,i)=>teacherRows.push({...x,class_name:row.class_name,number:x.number||i+1})));if(!teacherRows.length)Object.entries(raw.classes||{}).forEach(([c,v])=>{if(v.date===date)(v.lessons||[]).forEach((x,i)=>teacherRows.push({...x,class_name:c,number:x.number||i+1}))});$('teacherClass').innerHTML='<option value="">Все классы</option>'+C.map(c=>'<option>'+c+'</option>').join('');teacherRender()}
function teacherRender(){let f=$('teacherClass').value,arr=teacherRows.filter(x=>(!f||x.class_name===f)&&(!profile.teacher_subject||x.subject.toLowerCase().includes(profile.teacher_subject.toLowerCase()))).sort((a,b)=>m(a.start)-m(b.start));$('teacherSub').textContent=arr.length+' уроков · '+(profile.teacher_subject||'все предметы');$('teacherLessons').innerHTML=arr.map(x=>'<article class="lesson"><div><div class="num">'+esc(x.class_name)+'</div><div class="times">'+esc(x.start)+'–'+esc(x.end)+'</div></div><div><div class="subject">'+esc(x.subject)+'</div><div class="room">'+esc(x.room)+'</div></div><span class="tag">'+esc(x.number)+'</span></article>').join('')||'<p class="muted">Расписание учителя не найдено.</p>'}
function showTab(t){tab=t;['home','teacher','profile'].forEach(x=>{$(x+'View').classList.toggle('hidden',x!==t);document.querySelector('[data-tab='+x+']')?.classList.toggle('active',x===t)})}
async function init(){let s=await db.auth.getSession();user=s.data.session&&s.data.session.user;if(!user){login();return}try{await profileLoad();$('login').classList.add('hidden');$('app').classList.remove('hidden');$('profileName').textContent=profile.display_name||'Ученик';$('profileEmail').textContent=user.email||'';$('profileClass').textContent=profile.class_name||'—';$('profileRole').textContent=profile.role==='teacher'?'Учитель':'Ученик';$('classSelect').innerHTML=C.map(c=>'<option value="'+c+'">'+c+' класс</option>').join('');$('classSelect').disabled=profile.role==='student';$('classSelect').value=profile.class_name||localStorage.getItem('ms-class')||'6-3';$('rolePill').textContent=profile.role==='teacher'?'УЧИТЕЛЬ':'УЧЕНИК';if(profile.role==='teacher')$('teacherTab').classList.remove('hidden');await cloud();setInterval(()=>{if(tab==='home')render()},1000)}catch(e){login(e.message)}}
async function setupGoogleLogin(){
  const button=$('google');
  if(window.AndroidBridge&&typeof window.AndroidBridge.openBrowserLogin==='function'){
    button.onclick=()=>window.AndroidBridge.openBrowserLogin();
    return;
  }
  try{
    const cfg=await fetch('/api/v2/config',{cache:'no-store'}).then(r=>r.json());
    if(!cfg.google_client_id)throw Error('На сервере не настроен Google Sign-In.');
    const started=Date.now();
    while(!window.google?.accounts?.id&&Date.now()-started<10000)await new Promise(r=>setTimeout(r,100));
    if(!window.google?.accounts?.id)throw Error('Не удалось загрузить Google Sign-In.');
    google.accounts.id.initialize({client_id:cfg.google_client_id,callback:window.handleGoogleCredential,auto_select:false});
    button.onclick=()=>{
      google.accounts.id.prompt(n=>{
        if(n.isNotDisplayed?.()||n.isSkippedMoment?.())login('Google не показал окно входа. Проверь блокировку всплывающих окон и повтори попытку.');
      });
    };
  }catch(e){button.onclick=()=>login(e.message)}
}
window.handleGoogleCredential=async response=>{
  try{
    const result=await db.auth.signInWithIdToken({provider:'google',token:response.credential});
    if(result.error)throw result.error;
    if(new URLSearchParams(location.search).get('app_login')==='1'){
      const current=await db.auth.getSession();
      const session=current.data.session;
      if(!session)throw Error('Supabase не создал сессию после входа.');
      const handoff=await fetch('/api/v2/auth/handoff/create',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({access_token:session.access_token,refresh_token:session.refresh_token,expires_at:session.expires_at})}).then(async r=>{const d=await r.json();if(!r.ok)throw Error(d.error||'Не удалось подготовить возврат в приложение.');return d});
      location.href='myschedule://auth-callback?ticket='+encodeURIComponent(handoff.ticket);
    }
  }catch(e){login(e.message||'Не удалось выполнить вход через Google.')}
};
window.handleAppAuthTicket=async ticket=>{
  try{
    const d=await fetch('/api/v2/auth/handoff',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({ticket})}).then(async r=>{const x=await r.json();if(!r.ok)throw Error(x.error||'Ссылка возврата устарела.');return x});
    if(!d.session?.access_token||!d.session?.refresh_token)throw Error('Сервер не вернул сессию Supabase.');
    const result=await db.auth.setSession({access_token:d.session.access_token,refresh_token:d.session.refresh_token});
    if(result.error)throw result.error;
  }catch(e){login('Не удалось вернуть вход в приложение: '+e.message)}
};
$('refresh').onclick=()=>cloud().catch(e=>$('status').textContent=e.message);$('classSelect').onchange=()=>{localStorage.setItem('ms-class',$('classSelect').value);cloud().catch(e=>$('status').textContent=e.message)};$('teacherClass').onchange=teacherRender;$('logout').onclick=async()=>{await db.auth.signOut();location.reload()};document.querySelectorAll('[data-tab]').forEach(b=>b.onclick=()=>showTab(b.dataset.tab));
db.auth.onAuthStateChange((e,s)=>{if(s&&s.user&&!user){user=s.user;setTimeout(init,0)}else if(!s){user=null;login()}});
let promptEvent;window.addEventListener('beforeinstallprompt',e=>{e.preventDefault();promptEvent=e;$('install').classList.remove('hidden')});$('install').onclick=()=>{if(promptEvent)promptEvent.prompt();else alert('В Safari нажми «Поделиться» → «На экран Домой».')};
if('serviceWorker'in navigator)navigator.serviceWorker.register('./sw.js').catch(()=>{});setupGoogleLogin().finally(init);
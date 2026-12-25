package ru.derevnya.myschedule.wear

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.lifecycle.lifecycleScope
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

private const val SERVER = "https://myschedule-j5.duckdns.org:18445"
private val SARATOV = ZoneId.of("Europe/Saratov")
private fun mins(s: String): Int { val p=s.split(":"); return (p.getOrNull(0)?.toIntOrNull()?:0)*60+(p.getOrNull(1)?.take(2)?.toIntOrNull()?:0) }

data class WatchProfile(val name:String,val email:String,val role:String,val className:String,val subject:String)
data class WatchLesson(val number:Int,val subject:String,val start:String,val end:String,val room:String)

class MainActivity : ComponentActivity() {
 private lateinit var credentialManager: CredentialManager
 private lateinit var prefs: android.content.SharedPreferences
 private var profile by mutableStateOf<WatchProfile?>(null)
 private var lessons by mutableStateOf<List<WatchLesson>>(emptyList())
 private var teacherRows by mutableStateOf<List<Pair<String,WatchLesson>>>(emptyList())
 private var loading by mutableStateOf(false)
 private var error by mutableStateOf("")
 private var tab by mutableStateOf("home")
 private var dateLabel by mutableStateOf("")
 private var resumed by mutableStateOf(false)
 private var tick by mutableLongStateOf(System.currentTimeMillis())

 override fun onCreate(savedInstanceState:Bundle?) {
  super.onCreate(savedInstanceState)
  credentialManager=CredentialManager.create(this)
  val key=MasterKey.Builder(this).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
  prefs=EncryptedSharedPreferences.create(this,"myschedule_watch",key,EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)
  val constraints=Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()\n  val hourly=PeriodicWorkRequestBuilder<HourlyScheduleWorker>(1,java.util.concurrent.TimeUnit.HOURS).setConstraints(constraints).build()\n  WorkManager.getInstance(this).enqueueUniquePeriodicWork("myschedule_hourly_schedule",ExistingPeriodicWorkPolicy.UPDATE,hourly)\n  setContent {
   MaterialTheme {
    Surface(Modifier.fillMaxSize(),color=Color(0xFF090A0D),contentColor=Color(0xFFF2F3F5)) {
     WatchScreen(profile,lessons,teacherRows,loading,error,tab,dateLabel,tick,
      {tab=it},{signIn()},{refresh()},{logout()})
    }
   }
  }
  lifecycleScope.launch {
   val token=prefs.getString("token",null)
   if(!token.isNullOrBlank()) try { loadProfile(token); refresh() } catch(e:Exception) {
    prefs.edit().remove("token").apply(); profile=null; error=e.message?: "Сессия истекла"
   }
  }
 }
 override fun onResume(){super.onResume();resumed=true}
 override fun onPause(){resumed=false;super.onPause()}

 private fun signIn(){ lifecycleScope.launch {
  loading=true; error=""
  try {
   val cfg=Api.call("/api/v2/config")
   val clientId=cfg.optString("google_client_id")
   check(clientId.endsWith(".apps.googleusercontent.com")){"Google Sign-In не настроен на J5."}
   val option=GetGoogleIdOption.Builder().setServerClientId(clientId).setFilterByAuthorizedAccounts(false).setAutoSelectEnabled(false).build()
   val result=credentialManager.getCredential(this@MainActivity,GetCredentialRequest.Builder().addCredentialOption(option).build())
   val c=result.credential
   check(c is CustomCredential && c.type==GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL){"Google не вернул ID-токен."}
   val google=GoogleIdTokenCredential.createFrom(c.data)
   val auth=Api.call("/api/v2/auth/google","POST",JSONObject().put("credential",google.idToken))
   val token=auth.optString("_session")
   check(token.isNotBlank()){"J5 не выдал сессию. Повтори вход."}
   prefs.edit().putString("token",token).apply()
   loadProfile(token); refresh()
  } catch(e:Exception){error=e.message?: "Ошибка авторизации"} finally{loading=false}
 } }

 private suspend fun loadProfile(token:String){
  val p=Api.call("/api/v2/me",token=token).getJSONObject("profile")
  profile=WatchProfile(p.optString("display_name","Пользователь"),p.optString("email"),p.optString("role","student"),p.optString("class_name","6-3"),p.optString("teacher_subject"))
 }

 private fun refresh(){
  val token=prefs.getString("token",null)?:run{error="Войди через Google.";return}
  lifecycleScope.launch {
   loading=true; error=""
   try {
    val now=ZonedDateTime.now(SARATOV); val today=now.toLocalDate()
    val cls=profile?.className?: "6-3"
    fun url(date:LocalDate)="/api/v2/schedule/current?class_name="+java.net.URLEncoder.encode(cls,"UTF-8")+"&date="+date
    val first=Api.call(url(today),token=token)
    val switch=mins(first.optJSONObject("current")?.optString("schedule_switch_time","14:15")?:"14:15")
    val target=if(now.hour*60+now.minute<switch) today else today.plusDays(1)
    val data=if(target==today) first else Api.call(url(target),token=token)
    val current=data.optJSONObject("current")
    val archive=data.optJSONObject("archive")
    val clsData=current?.optJSONObject("schedule_data")?.optJSONObject("classes")?.optJSONObject(cls)
    val source=if(now.hour*60+now.minute<switch && archive!=null) archive.optJSONArray("lessons") else clsData?.optJSONArray("lessons")
    lessons=parse(source); dateLabel=target.toString()
    if(profile?.role=="teacher"){
     val teacher=Api.call("/api/v2/teacher/archive?date="+target,token=token)
     val rows=mutableListOf<Pair<String,WatchLesson>>()
     val items=teacher.optJSONArray("items")
     if(items!=null) for(i in 0 until items.length()){
      val row=items.optJSONObject(i)?:continue; val name=row.optString("class_name")
      parse(row.optJSONArray("lessons")).forEach{rows.add(name to it)}
     }
     teacherRows=rows.sortedBy{mins(it.second.start)}
    }
    updateTileSnapshot()
   }catch(e:Exception){error=e.message?: "Не удалось связаться с J5"}finally{loading=false}
  }
 }
 private fun parse(a:org.json.JSONArray?):List<WatchLesson>{
  if(a==null)return emptyList()
  return (0 until a.length()).mapNotNull{i->val x=a.optJSONObject(i)?:return@mapNotNull null
   WatchLesson(x.optInt("number",i+1),x.optString("subject","Урок"),x.optString("start"),x.optString("end"),x.optString("room"))
  }.sortedBy{mins(it.start)}
 }
 private fun updateTileSnapshot(){
  val payload=JSONObject().put("date",dateLabel).put("class_name",profile?.className.orEmpty())
  val array=org.json.JSONArray()
  lessons.forEach{lesson->array.put(JSONObject().put("number",lesson.number).put("subject",lesson.subject).put("start",lesson.start).put("end",lesson.end).put("room",lesson.room))}
  payload.put("lessons",array)
  prefs.edit().putString("tile_payload",payload.toString()).putString("class_name",profile?.className.orEmpty()).apply()
  runCatching { androidx.wear.tiles.TileService.getUpdater(this).requestUpdate(ScheduleTileService::class.java) }
 }
 private fun logout(){val t=prefs.getString("token",null);lifecycleScope.launch{
  try{if(!t.isNullOrBlank())Api.call("/api/v2/auth/logout","POST",token=t)}catch(_:Exception){}
  prefs.edit().remove("token").remove("tile_payload").apply();profile=null;lessons=emptyList();teacherRows=emptyList();tab="home";error=""
  runCatching { androidx.wear.tiles.TileService.getUpdater(this@MainActivity).requestUpdate(ScheduleTileService::class.java) }
 }}

 @Composable private fun WatchScreen(p:WatchProfile?,ls:List<WatchLesson>,teacher:List<Pair<String,WatchLesson>>,busy:Boolean,err:String,currentTab:String,date:String,clock:Long,onTab:(String)->Unit,onLogin:()->Unit,onRefresh:()->Unit,onLogout:()->Unit){
  LaunchedEffect(resumed){while(resumed){tick=System.currentTimeMillis();delay(1000)}}
  val now=ZonedDateTime.now(SARATOV);val m=now.hour*60+now.minute
  val active=ls.firstOrNull{m>=mins(it.start)&&m<mins(it.end)}
  val next=ls.firstOrNull{mins(it.start)>m};val focus=active?:next
  val left=focus?.let{(mins(if(active!=null)it.end else it.start)-m).coerceAtLeast(0)}?:0
  Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal=17.dp,vertical=12.dp),horizontalAlignment=Alignment.CenterHorizontally){
   Text(when(currentTab){"schedule"->"РАСПИСАНИЕ";"teacher"->"АРХИВ";"profile"->"ПРОФИЛЬ";else->"MYSCHEDULE"},fontSize=11.sp,color=Color(0xFF9EA3AC),fontWeight=FontWeight.SemiBold)
   Spacer(Modifier.height(7.dp))
   if(p==null){
    Text("MySchedule",fontSize=25.sp,fontWeight=FontWeight.Bold)
    Text("Прямое подключение к серверу J5",fontSize=11.sp,color=Color(0xFFB8BBC2),textAlign=TextAlign.Center)
    Spacer(Modifier.height(12.dp));if(busy)CircularProgressIndicator(color=Color.LightGray)
    Button(onClick=onLogin,enabled=!busy){Text("Войти через Google")}
   }else when(currentTab){
    "schedule"->{Text(date,color=Color(0xFFB8BBC2),fontSize=11.sp);ls.forEach{LessonRow(it,m)}}
    "teacher"->{Text(teacher.size.toString()+" уроков",fontSize=11.sp,color=Color(0xFFB8BBC2));teacher.forEach{(c,l)->Card(Modifier.fillMaxWidth().padding(vertical=3.dp)){Column(Modifier.padding(9.dp)){Text("Класс "+c+" · "+l.start+"–"+l.end,fontSize=10.sp,color=Color.LightGray);Text(l.subject,fontSize=13.sp,fontWeight=FontWeight.SemiBold);if(l.room.isNotBlank())Text("Кабинет "+l.room,fontSize=10.sp)}}}}
    "profile"->{Text(p.name,fontSize=20.sp,fontWeight=FontWeight.Bold,textAlign=TextAlign.Center);Text(p.email,fontSize=10.sp,color=Color.LightGray,textAlign=TextAlign.Center);Text(if(p.role=="teacher")"Учитель" else "Ученик · "+p.className+" класс",fontSize=12.sp);if(p.subject.isNotBlank())Text(p.subject,fontSize=11.sp);OutlinedButton(onClick=onLogout){Text("Выйти")}}
    else->{
     Card(Modifier.fillMaxWidth()){
      Column(Modifier.fillMaxWidth().padding(12.dp),horizontalAlignment=Alignment.CenterHorizontally){
       Text(if(active!=null)"ИДЁТ СЕЙЧАС" else if(next!=null)"СЛЕДУЮЩИЙ УРОК" else "НА СЕГОДНЯ ВСЁ",fontSize=10.sp,color=Color.LightGray)
       Spacer(Modifier.height(5.dp));Text(focus?.subject?:"Уроки закончились",fontSize=18.sp,fontWeight=FontWeight.Bold,textAlign=TextAlign.Center)
       if(focus!=null){Text(focus.start+"–"+focus.end+(if(focus.room.isNotBlank())" · "+focus.room else ""),fontSize=10.sp,color=Color.LightGray);Text("%02d:%02d".format(left/60,left%60),fontSize=29.sp,fontWeight=FontWeight.Light);Text(if(active!=null)"до конца урока" else "до начала урока",fontSize=9.sp,color=Color.Gray)}
      }
     }
     Spacer(Modifier.height(7.dp));Text(ls.size.toString()+" уроков · "+p.className,fontSize=10.sp,color=Color.LightGray);ls.take(3).forEach{LessonRow(it,m)}
    }
   }
   if(err.isNotBlank()){Spacer(Modifier.height(5.dp));Text(err,fontSize=10.sp,color=Color(0xFFFF9999),textAlign=TextAlign.Center)}
   if(p!=null){
    Spacer(Modifier.height(7.dp));if(busy)CircularProgressIndicator(Modifier.size(17.dp),strokeWidth=2.dp,color=Color.LightGray)
    Row(horizontalArrangement=Arrangement.spacedBy(4.dp)){NavButton("Главная",currentTab=="home"){onTab("home")};NavButton("День",currentTab=="schedule"){onTab("schedule")}}
    Row(horizontalArrangement=Arrangement.spacedBy(4.dp)){if(p.role=="teacher")NavButton("Архив",currentTab=="teacher"){onTab("teacher")};NavButton("Профиль",currentTab=="profile"){onTab("profile")};OutlinedButton(onClick=onRefresh,enabled=!busy,contentPadding=PaddingValues(horizontal=10.dp,vertical=3.dp)){Text("↻")}}
   }
   Spacer(Modifier.height(12.dp))
  }
 }
 @Composable private fun NavButton(label:String,selected:Boolean,onClick:()->Unit){if(selected)Button(onClick=onClick,contentPadding=PaddingValues(horizontal=9.dp,vertical=4.dp)){Text(label,fontSize=10.sp)}else OutlinedButton(onClick=onClick,contentPadding=PaddingValues(horizontal=9.dp,vertical=4.dp)){Text(label,fontSize=10.sp)}}
 @Composable private fun LessonRow(l:WatchLesson,now:Int){
  val active=now>=mins(l.start)&&now<mins(l.end);val passed=now>=mins(l.end)
  Card(Modifier.fillMaxWidth().padding(vertical=3.dp)){Row(Modifier.fillMaxWidth().padding(8.dp),verticalAlignment=Alignment.CenterVertically){
   Column(Modifier.width(43.dp)){Text(l.start,fontSize=11.sp,fontWeight=FontWeight.Bold);Text(l.end,fontSize=9.sp,color=Color.Gray)}
   Column(Modifier.weight(1f)){Text(l.subject,fontSize=12.sp,fontWeight=FontWeight.SemiBold);if(l.room.isNotBlank())Text("Кабинет "+l.room,fontSize=9.sp,color=Color.LightGray)}
   Text(if(active)"СЕЙЧАС" else if(passed)"✓" else "#"+l.number,fontSize=8.sp,color=Color.LightGray)
  }}
 }
}

private object Api {
 suspend fun call(path:String,method:String="GET",body:JSONObject?=null,token:String?=null):JSONObject=withContext(Dispatchers.IO){
  val c=(URL(SERVER+path).openConnection() as HttpURLConnection).apply{
   requestMethod=method;connectTimeout=12000;readTimeout=15000
   setRequestProperty("Accept","application/json")
   if(!token.isNullOrBlank())setRequestProperty("Authorization","Bearer "+token)
   if(body!=null){doOutput=true;setRequestProperty("Content-Type","application/json; charset=utf-8")}
  }
  try{
   if(body!=null)c.outputStream.use{it.write(body.toString().toByteArray(Charsets.UTF_8))}
   val status=c.responseCode;val stream=if(status in 200..299)c.inputStream else c.errorStream
   val raw=stream?.bufferedReader(Charsets.UTF_8)?.use{it.readText()}.orEmpty()
   val json=if(raw.isBlank())JSONObject() else JSONObject(raw)
   if(status !in 200..299||!json.optBoolean("ok",true))throw IllegalStateException(json.optString("error").ifBlank{"Ошибка J5: HTTP "+status})
   val cookie=c.getHeaderField("Set-Cookie").orEmpty()
   val session=Regex("(?:^|;\\s*)ms_session=([^;]+)").find(cookie)?.groupValues?.get(1)
   if(!session.isNullOrBlank())json.put("_session",session)
   json
  }finally{c.disconnect()}
 }
}

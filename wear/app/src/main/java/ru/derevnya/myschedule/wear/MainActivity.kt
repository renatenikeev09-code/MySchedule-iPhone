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
import androidx.lifecycle.lifecycleScope
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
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
private val CLASSES = listOf("3","4","5-1","5-2","6-1","6-2","6-3","7-1","7-2","8-1","8-2","9-1","9-2","10-1","10-2","11-1","11-2")
private fun mins(s: String): Int { val p=s.split(":"); return (p.getOrNull(0)?.toIntOrNull()?:0)*60+(p.getOrNull(1)?.take(2)?.toIntOrNull()?:0) }

data class WatchLesson(val number:Int,val subject:String,val start:String,val end:String,val room:String)

class MainActivity : ComponentActivity() {
 private lateinit var prefs: android.content.SharedPreferences
 private var selectedClass by mutableStateOf("6-3")
 private var lessons by mutableStateOf<List<WatchLesson>>(emptyList())
 private var loading by mutableStateOf(false)
 private var error by mutableStateOf("")
 private var tab by mutableStateOf("home")
 private var dateLabel by mutableStateOf("")
 private var serverUpdatedAt by mutableStateOf("")
 private var resumed by mutableStateOf(false)
 private var tick by mutableLongStateOf(System.currentTimeMillis())

 override fun onCreate(savedInstanceState:Bundle?) {
  super.onCreate(savedInstanceState)
  val key=MasterKey.Builder(this).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
  prefs=EncryptedSharedPreferences.create(this,"myschedule_watch",key,EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)
  selectedClass=prefs.getString("selected_class","6-3")?.takeIf{it in CLASSES} ?: "6-3"
  val constraints=Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
  val hourly=PeriodicWorkRequestBuilder<HourlyScheduleWorker>(1,java.util.concurrent.TimeUnit.HOURS).setConstraints(constraints).build()
  WorkManager.getInstance(this).enqueueUniquePeriodicWork("myschedule_hourly_schedule",ExistingPeriodicWorkPolicy.UPDATE,hourly)
  setContent {
   MaterialTheme {
    Surface(Modifier.fillMaxSize(),color=Color(0xFF090A0D),contentColor=Color(0xFFF2F3F5)) {
     WatchScreen(selectedClass,lessons,loading,error,tab,dateLabel,serverUpdatedAt,tick,
      {tab=it},{changeClass(it)},{refresh()})
    }
   }
  }
  refresh()
 }
 override fun onResume(){super.onResume();resumed=true}
 override fun onPause(){resumed=false;super.onPause()}

 private fun changeClass(value:String){
  if(value !in CLASSES || value==selectedClass)return
  selectedClass=value
  prefs.edit().putString("selected_class",value).putString("class_name",value).apply()
  refresh()
 }
 private fun refresh(){
  lifecycleScope.launch {
   loading=true;error=""
   try {
    val now=ZonedDateTime.now(SARATOV);val today=now.toLocalDate()
    fun path(date:LocalDate)="/api/v2/public/schedule/current?class_name="+java.net.URLEncoder.encode(selectedClass,"UTF-8")+"&date="+date
    val first=Api.call(path(today))
    val switch=mins(first.optJSONObject("current")?.optString("schedule_switch_time","14:15")?:"14:15")
    val target=if(now.hour*60+now.minute<switch)today else today.plusDays(1)
    val data=if(target==today)first else Api.call(path(target))
    val current=data.optJSONObject("current")
    val archive=data.optJSONObject("archive")
    val clsData=current?.optJSONObject("schedule_data")?.optJSONObject("classes")?.optJSONObject(selectedClass)
    val source=if(now.hour*60+now.minute<switch && archive!=null)archive.optJSONArray("lessons") else clsData?.optJSONArray("lessons")
    lessons=parse(source);dateLabel=target.toString();serverUpdatedAt=current?.optString("updated_at").orEmpty()
    prefs.edit().putString("tile_payload",makePayload().toString()).putString("class_name",selectedClass).putLong("last_schedule_refresh",System.currentTimeMillis()).apply()
    runCatching { androidx.wear.tiles.TileService.getUpdater(this@MainActivity).requestUpdate(ScheduleTileService::class.java) }
   }catch(e:Exception){error=if((e.message?: "").contains("closed",true)||e is java.io.IOException) "Связь с сервером прервалась. Показаны последние загруженные данные." else (e.message?: "Не удалось связаться с J5")}
   finally{loading=false}
  }
 }
 private fun makePayload():JSONObject{
  val payload=JSONObject().put("date",dateLabel).put("class_name",selectedClass)
  val array=org.json.JSONArray()
  lessons.forEach{array.put(JSONObject().put("number",it.number).put("subject",it.subject).put("start",it.start).put("end",it.end).put("room",it.room))}
  return payload.put("lessons",array)
 }
 private fun parse(a:org.json.JSONArray?):List<WatchLesson>{
  if(a==null)return emptyList()
  return (0 until a.length()).mapNotNull{i->val x=a.optJSONObject(i)?:return@mapNotNull null
   WatchLesson(x.optInt("number",i+1),x.optString("subject","Урок"),x.optString("start"),x.optString("end"),x.optString("room"))
  }.sortedBy{mins(it.start)}
 }

 @Composable private fun WatchScreen(cls:String,ls:List<WatchLesson>,busy:Boolean,err:String,currentTab:String,date:String,updated:String,clock:Long,onTab:(String)->Unit,onClass:(String)->Unit,onRefresh:()->Unit){
  LaunchedEffect(resumed){while(resumed){tick=System.currentTimeMillis();delay(1000)}}
  val now=ZonedDateTime.now(SARATOV);val m=now.hour*60+now.minute
  val active=ls.firstOrNull{m>=mins(it.start)&&m<mins(it.end)}
  val next=ls.firstOrNull{mins(it.start)>m};val focus=active?:next
  val left=focus?.let{(mins(if(active!=null)it.end else it.start)-m).coerceAtLeast(0)}?:0
  var menu by remember{mutableStateOf(false)}
  Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal=17.dp,vertical=12.dp),horizontalAlignment=Alignment.CenterHorizontally){
   Text(if(currentTab=="schedule")"РАСПИСАНИЕ" else "MYSCHEDULE",fontSize=11.sp,color=Color(0xFF9EA3AC),fontWeight=FontWeight.SemiBold)
   Spacer(Modifier.height(7.dp))
   Box {
    OutlinedButton(onClick={menu=true},enabled=!busy){Text("КЛАСС $cls  ▾",fontSize=13.sp)}
    DropdownMenu(expanded=menu,onDismissRequest={menu=false}){CLASSES.forEach{c->DropdownMenuItem(text={Text("$c класс")},onClick={menu=false;onClass(c)})}}
   }
   Spacer(Modifier.height(10.dp))
   if(busy && ls.isEmpty())CircularProgressIndicator(color=Color.LightGray)
   if(currentTab=="schedule"){
    Text(date,color=Color(0xFFB8BBC2),fontSize=11.sp)
    if(ls.isEmpty()&&!busy)Text("На эту дату расписание не опубликовано.",fontSize=11.sp,color=Color.LightGray)
    ls.forEach{LessonRow(it,m)}
   }else{
    Card(Modifier.fillMaxWidth()){
     Column(Modifier.fillMaxWidth().padding(12.dp),horizontalAlignment=Alignment.CenterHorizontally){
      Text(if(active!=null)"ИДЁТ СЕЙЧАС" else if(next!=null)"СЛЕДУЮЩИЙ УРОК" else "НА СЕГОДНЯ ВСЁ",fontSize=10.sp,color=Color.LightGray)
      Spacer(Modifier.height(5.dp));Text(focus?.subject?:"Уроки закончились",fontSize=18.sp,fontWeight=FontWeight.Bold,textAlign=TextAlign.Center)
      if(focus!=null){Text(focus.start+"–"+focus.end+(if(focus.room.isNotBlank())" · "+focus.room else ""),fontSize=10.sp,color=Color.LightGray);Text("%02d:%02d".format(left/60,left%60),fontSize=29.sp,fontWeight=FontWeight.Light);Text(if(active!=null)"до конца урока" else "до начала урока",fontSize=9.sp,color=Color.Gray)}
     }
    }
    Spacer(Modifier.height(7.dp));Text(ls.size.toString()+" уроков · класс "+cls,fontSize=10.sp,color=Color.LightGray);ls.take(3).forEach{LessonRow(it,m)}
   }
   if(updated.isNotBlank()){Spacer(Modifier.height(5.dp));Text("Данные сервера: "+updated.take(16),fontSize=9.sp,color=Color.Gray)}
   if(err.isNotBlank()){Spacer(Modifier.height(5.dp));Text(err,fontSize=10.sp,color=Color(0xFFFF9999),textAlign=TextAlign.Center)}
   Spacer(Modifier.height(7.dp))
   if(busy)CircularProgressIndicator(Modifier.size(17.dp),strokeWidth=2.dp,color=Color.LightGray)
   Row(horizontalArrangement=Arrangement.spacedBy(5.dp)){
    NavButton("Главная",currentTab=="home"){onTab("home")}
    NavButton("Расписание",currentTab=="schedule"){onTab("schedule")}
    OutlinedButton(onClick=onRefresh,enabled=!busy,contentPadding=PaddingValues(horizontal=10.dp,vertical=3.dp)){Text("↻")}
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
 suspend fun call(path:String):JSONObject=withContext(Dispatchers.IO){
  var last:Exception?=null
  for(attempt in 0..2){
   val c=(URL(SERVER+path).openConnection() as HttpURLConnection).apply{
    requestMethod="GET";connectTimeout=15000;readTimeout=20000
    instanceFollowRedirects=true
    setRequestProperty("Accept","application/json")
    setRequestProperty("Connection","close")
    setRequestProperty("Cache-Control","no-cache")
   }
   try{
    val status=c.responseCode;val stream=if(status in 200..299)c.inputStream else c.errorStream
    val raw=stream?.bufferedReader(Charsets.UTF_8)?.use{it.readText()}.orEmpty()
    val json=if(raw.isBlank())JSONObject() else JSONObject(raw)
    if(status !in 200..299||!json.optBoolean("ok",true))throw IllegalStateException(json.optString("error").ifBlank{"Ошибка J5: HTTP "+status})
    return@withContext json
   }catch(e:java.io.IOException){
    last=e
    if(attempt<2) kotlinx.coroutines.delay(600L*(attempt+1))
   }finally{c.disconnect()}
  }
  throw last?:IllegalStateException("Не удалось связаться с J5")
 }
}

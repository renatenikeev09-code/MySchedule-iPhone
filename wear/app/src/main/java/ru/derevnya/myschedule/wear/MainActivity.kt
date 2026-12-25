package ru.derevnya.myschedule.wear

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

private const val SERVER = "https://myschedule-j5.duckdns.org:18445"
private val SARATOV = ZoneId.of("Europe/Saratov")
private val BG = Color(0xFF080A0F)
private val GLASS = Color(0xFF171B25)
private val EDGE = Color(0xFF3A4050)
private val INK = Color(0xFFF4F5FA)
private val MUTED = Color(0xFFA8AFBF)
private val ACCENT = Color(0xFFB8A2FF)
private val GREEN = Color(0xFF9DE4BE)
private val RED = Color(0xFFFF9DAA)
private val CLASSES = listOf("3","4","5-1","5-2","6-1","6-2","6-3","7-1","7-2","8-1","8-2","9-1","9-2","10-1","10-2","11-1","11-2")
private fun mins(s: String): Int { val p=s.split(":"); return (p.getOrNull(0)?.toIntOrNull()?:0)*60+(p.getOrNull(1)?.take(2)?.toIntOrNull()?:0) }
private fun timeText(stamp:Long):String = if(stamp<=0) "—" else java.time.Instant.ofEpochMilli(stamp).atZone(SARATOV).format(DateTimeFormatter.ofPattern("HH:mm"))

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
 private var serverOnline by mutableStateOf<Boolean?>(null)
 private var lastServerCheck by mutableLongStateOf(0L)
 private var lastSyncAt by mutableLongStateOf(0L)
 private var resumed by mutableStateOf(false)
 private var tick by mutableLongStateOf(System.currentTimeMillis())
 private var refreshJob:Job?=null

 override fun onCreate(savedInstanceState:Bundle?) {
  super.onCreate(savedInstanceState)
  val key=MasterKey.Builder(this).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
  prefs=EncryptedSharedPreferences.create(this,"myschedule_watch",key,EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)
  selectedClass=prefs.getString("selected_class","6-3")?.takeIf{it in CLASSES} ?: "6-3"
  restoreCachedSchedule()
  val constraints=Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
  val hourly=PeriodicWorkRequestBuilder<HourlyScheduleWorker>(1,TimeUnit.HOURS).setConstraints(constraints).build()
  WorkManager.getInstance(this).enqueueUniquePeriodicWork("myschedule_hourly_schedule",ExistingPeriodicWorkPolicy.UPDATE,hourly)
  setContent {
   MaterialTheme {
    Surface(Modifier.fillMaxSize(),color=BG,contentColor=INK) {
     WatchScreen(selectedClass,lessons,loading,error,tab,dateLabel,serverUpdatedAt,serverOnline,lastServerCheck,lastSyncAt,tick,
      {tab=it},{changeClass(it)},{refresh()})
    }
   }
  }
  refresh()
 }
 override fun onResume(){super.onResume();resumed=true}
 override fun onPause(){resumed=false;super.onPause()}

 private fun restoreCachedSchedule(){
  runCatching {
   val raw=prefs.getString("tile_payload",null)?:return
   val data=JSONObject(raw)
   selectedClass=data.optString("class_name",selectedClass).takeIf{it in CLASSES}?:selectedClass
   lessons=parse(data.optJSONArray("lessons"))
   dateLabel=data.optString("date","")
   lastSyncAt=data.optLong("last_sync_at",prefs.getLong("last_schedule_refresh",0L))
   lastServerCheck=data.optLong("last_server_check",lastSyncAt)
   serverUpdatedAt=data.optString("schedule_updated_at","")
   serverOnline=if(data.has("server_online"))data.optBoolean("server_online") else null
  }
 }
 private fun changeClass(value:String){
  if(value !in CLASSES || value==selectedClass)return
  selectedClass=value
  prefs.edit().putString("selected_class",value).putString("class_name",value).apply()
  lessons=emptyList();dateLabel="";serverUpdatedAt="";lastSyncAt=0L;error=""
  refresh()
 }
 private fun refresh(){
  if(refreshJob?.isActive==true)return
  refreshJob=lifecycleScope.launch {
   loading=true
   try {
    val health=runCatching { Api.call("/health") }
    serverOnline=health.isSuccess
    lastServerCheck=System.currentTimeMillis()
    if(health.isFailure)throw IllegalStateException("J5 не отвечает. Показаны последние сохранённые данные.")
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
    val fresh=parse(source)
    lessons=fresh;dateLabel=target.toString();serverUpdatedAt=current?.optString("updated_at").orEmpty()
    lastSyncAt=System.currentTimeMillis();serverOnline=true;error=""
    prefs.edit().putString("tile_payload",makePayload().toString()).putString("class_name",selectedClass)
     .putLong("last_schedule_refresh",lastSyncAt).putLong("last_server_check",lastServerCheck).apply()
    runCatching { androidx.wear.tiles.TileService.getUpdater(this@MainActivity).requestUpdate(ScheduleTileService::class.java) }
   }catch(e:Exception){
    error=if(serverOnline==true)"Сервер отвечает, но синхронизация не завершилась." else (e.message?:"Нет связи с J5")
   }finally{loading=false}
  }
 }
 private fun makePayload():JSONObject{
  val payload=JSONObject().put("date",dateLabel).put("class_name",selectedClass)
   .put("last_sync_at",lastSyncAt).put("last_server_check",lastServerCheck)
   .put("server_online",serverOnline==true).put("schedule_updated_at",serverUpdatedAt)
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

 @Composable private fun WatchScreen(cls:String,ls:List<WatchLesson>,busy:Boolean,err:String,currentTab:String,date:String,updated:String,online:Boolean?,checked:Long,synced:Long,clock:Long,onTab:(String)->Unit,onClass:(String)->Unit,onRefresh:()->Unit){
  LaunchedEffect(resumed){while(resumed){tick=System.currentTimeMillis();delay(1000)}}
  val now=ZonedDateTime.now(SARATOV);val m=now.hour*60+now.minute
  val active=ls.firstOrNull{m>=mins(it.start)&&m<mins(it.end)}
  val next=ls.firstOrNull{mins(it.start)>m};val focus=active?:next
  val left=focus?.let{(mins(if(active!=null)it.end else it.start)-m).coerceAtLeast(0)}?:0
  var menu by remember{mutableStateOf(false)}
  val motion=rememberInfiniteTransition(label="glass-motion")
  val drift by motion.animateFloat(initialValue=0f,targetValue=1f,animationSpec=infiniteRepeatable(animation=tween(5200),repeatMode=RepeatMode.Reverse),label="glass-drift")
  Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal=22.dp,vertical=10.dp),horizontalAlignment=Alignment.CenterHorizontally){
   Text("MYSCHEDULE",fontSize=10.sp,color=MUTED,fontWeight=FontWeight.Bold,letterSpacing=2.sp)
   Spacer(Modifier.height(9.dp))
   Box(contentAlignment=Alignment.Center){
    OutlinedButton(onClick={menu=true},contentPadding=PaddingValues(horizontal=15.dp,vertical=5.dp),border=BorderStroke(1.dp,EDGE),colors=ButtonDefaults.outlinedButtonColors(contentColor=ACCENT)){
     Text("КЛАСС $cls  ▾",fontSize=12.sp,fontWeight=FontWeight.Bold)
    }
    DropdownMenu(expanded=menu,onDismissRequest={menu=false}){CLASSES.forEach{c->DropdownMenuItem(text={Text("$c класс")},onClick={menu=false;onClass(c)})}}
   }
   Spacer(Modifier.height(10.dp))
   Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically){
    StatusPill(if(online==true)"J5 ОНЛАЙН" else if(online==false)"J5 ОФЛАЙН" else "J5 ПРОВЕРКА",if(online==true)GREEN else if(online==false)RED else MUTED,Modifier.weight(1f))
    StatusPill(if(busy)"СИНХРОНИЗАЦИЯ" else if(synced>0)"СИНХРОНИЗИРОВАНО" else "НЕТ ДАННЫХ",if(busy)ACCENT else if(synced>0)GREEN else MUTED,Modifier.weight(1f))
   }
   Text("Проверка: ${timeText(checked)}  ·  Синхронизация: ${timeText(synced)}",fontSize=8.sp,color=MUTED,textAlign=TextAlign.Center,modifier=Modifier.padding(top=5.dp))
   Spacer(Modifier.height(10.dp))
   Card(Modifier.fillMaxWidth().graphicsLayer { rotationX=(drift-.5f)*2.2f; rotationY=(drift-.5f)*3.0f; translationY=(drift-.5f)*3.dp.toPx() }.border(1.dp,Brush.linearGradient(listOf(Color(0xFF77708F),Color(0x334D5362),Color(0x667B719A))),RoundedCornerShape(22.dp)),shape=RoundedCornerShape(22.dp),colors=CardDefaults.cardColors(containerColor=GLASS)){
    Column(Modifier.fillMaxWidth().background(Brush.linearGradient(listOf(Color(0x337F78A5),Color(0x00171B25)))).padding(horizontal=13.dp,vertical=14.dp),horizontalAlignment=Alignment.CenterHorizontally){
     Text(if(active!=null)"ИДЁТ СЕЙЧАС" else if(next!=null)"СЛЕДУЮЩИЙ УРОК" else "НА СЕГОДНЯ ВСЁ",fontSize=9.sp,color=ACCENT,fontWeight=FontWeight.Bold,letterSpacing=1.sp)
     Spacer(Modifier.height(5.dp))
     Text(focus?.subject?:"Уроки закончились",fontSize=17.sp,fontWeight=FontWeight.Bold,textAlign=TextAlign.Center,lineHeight=20.sp)
     if(focus!=null){
      Text(focus.start+"–"+focus.end+(if(focus.room.isNotBlank())" · "+focus.room else ""),fontSize=9.sp,color=MUTED)
      Text("%02d:%02d".format(left/60,left%60),fontSize=26.sp,fontWeight=FontWeight.Light,color=INK)
      Text(if(active!=null)"до конца урока" else "до начала урока",fontSize=8.sp,color=MUTED)
     }else Text(date,fontSize=9.sp,color=MUTED)
    }
   }
   Spacer(Modifier.height(11.dp))
   Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically){
    Text(if(currentTab=="schedule")"РАСПИСАНИЕ" else "ТВОЙ ДЕНЬ",fontSize=9.sp,color=MUTED,fontWeight=FontWeight.Bold,letterSpacing=1.sp)
    Text("${ls.size} уроков",fontSize=9.sp,color=ACCENT)
   }
   Spacer(Modifier.height(5.dp))
   if(ls.isEmpty())Text(if(busy)"Загружаю расписание…" else "Расписание пока не опубликовано",fontSize=10.sp,color=MUTED,textAlign=TextAlign.Center,modifier=Modifier.padding(vertical=12.dp))
   (if(currentTab=="schedule")ls else ls.take(3)).forEach{LessonRow(it,m)}
   if(updated.isNotBlank())Text("Расписание изменено: "+updated.take(16),fontSize=8.sp,color=MUTED,modifier=Modifier.padding(top=6.dp))
   if(err.isNotBlank())Text(err,fontSize=9.sp,color=RED,textAlign=TextAlign.Center,modifier=Modifier.padding(top=7.dp))
   Spacer(Modifier.height(10.dp))
   Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(5.dp),verticalAlignment=Alignment.CenterVertically){
    NavButton("⌂","Домой",currentTab=="home",Modifier.weight(1f)){onTab("home")}
    NavButton("▤","Уроки",currentTab=="schedule",Modifier.weight(1f)){onTab("schedule")}
    Button(onClick=onRefresh,enabled=!busy,modifier=Modifier.size(42.dp),shape=RoundedCornerShape(15.dp),contentPadding=PaddingValues(0.dp),colors=ButtonDefaults.buttonColors(containerColor=ACCENT,contentColor=BG)){Text(if(busy)"…" else "↻",fontSize=18.sp)}
   }
   Spacer(Modifier.height(16.dp))
  }
 }
 @Composable private fun StatusPill(label:String,tint:Color,modifier:Modifier=Modifier){
  Row(modifier.heightIn(min=27.dp).border(1.dp,tint.copy(alpha=.35f),RoundedCornerShape(20.dp)).background(tint.copy(alpha=.09f),RoundedCornerShape(20.dp)).padding(horizontal=7.dp,vertical=5.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.Center){
   Box(Modifier.size(5.dp).background(tint,RoundedCornerShape(50)))
   Spacer(Modifier.width(4.dp))
   Text(label,fontSize=7.sp,color=tint,fontWeight=FontWeight.Bold,maxLines=1)
  }
 }
 @Composable private fun NavButton(icon:String,label:String,selected:Boolean,modifier:Modifier=Modifier,onClick:()->Unit){
  Button(onClick=onClick,modifier=modifier.height(42.dp),shape=RoundedCornerShape(15.dp),contentPadding=PaddingValues(horizontal=4.dp,vertical=3.dp),colors=ButtonDefaults.buttonColors(containerColor=if(selected)ACCENT.copy(alpha=.25f) else GLASS,contentColor=if(selected)ACCENT else MUTED)){
   Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.Center){Text(icon,fontSize=14.sp);Spacer(Modifier.width(3.dp));Text(label,fontSize=9.sp,fontWeight=FontWeight.SemiBold)}
  }
 }
 @Composable private fun LessonRow(l:WatchLesson,now:Int){
  val active=now>=mins(l.start)&&now<mins(l.end);val passed=now>=mins(l.end)
  Card(Modifier.fillMaxWidth().padding(vertical=3.dp).border(1.dp,if(active)ACCENT.copy(alpha=.6f) else EDGE.copy(alpha=.55f),RoundedCornerShape(15.dp)),shape=RoundedCornerShape(15.dp),colors=CardDefaults.cardColors(containerColor=if(active)Color(0xFF242338) else GLASS)){
   Row(Modifier.fillMaxWidth().padding(horizontal=9.dp,vertical=8.dp),verticalAlignment=Alignment.CenterVertically){
    Column(Modifier.width(38.dp)){Text(l.start,fontSize=10.sp,fontWeight=FontWeight.Bold);Text(l.end,fontSize=8.sp,color=MUTED)}
    Column(Modifier.weight(1f)){Text(l.subject,fontSize=11.sp,fontWeight=FontWeight.SemiBold,maxLines=2);if(l.room.isNotBlank())Text("Кабинет "+l.room,fontSize=8.sp,color=MUTED)}
    Text(if(active)"СЕЙЧАС" else if(passed)"✓" else "#"+l.number,fontSize=7.sp,color=if(active)ACCENT else MUTED)
   }
  }
 }
}
private object Api {
 suspend fun call(path:String):JSONObject=withContext(Dispatchers.IO){
  var last:Exception?=null
  for(attempt in 0..2){
   val c=(URL(SERVER+path).openConnection() as HttpURLConnection).apply{
    requestMethod="GET";connectTimeout=12000;readTimeout=16000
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
   }catch(e:java.io.IOException){last=e;if(attempt<2)kotlinx.coroutines.delay(500L*(attempt+1))}
   finally{c.disconnect()}
  }
  throw last?:IllegalStateException("Не удалось связаться с J5")
 }
}

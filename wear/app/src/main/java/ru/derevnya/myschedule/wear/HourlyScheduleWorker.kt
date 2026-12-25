package ru.derevnya.myschedule.wear

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.wear.tiles.TileService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

class HourlyScheduleWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val key = MasterKey.Builder(applicationContext).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
            val prefs = EncryptedSharedPreferences.create(
                applicationContext, "myschedule_watch", key,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
            val cls = prefs.getString("selected_class", prefs.getString("class_name", "6-3")) ?: "6-3"
            val zone = ZoneId.of("Europe/Saratov")
            val now = ZonedDateTime.now(zone)
            val today = now.toLocalDate()
            fun fetch(date: LocalDate): JSONObject {
                val query = URLEncoder.encode(cls, "UTF-8")
                val c = (URL("https://myschedule-j5.duckdns.org:18445/api/v2/public/schedule/current?class_name=$query&date=$date").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 12000; readTimeout = 15000
                    setRequestProperty("Accept", "application/json")
                }
                try {
                    val status = c.responseCode
                    val raw = (if (status in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
                    val json = if (raw.isBlank()) JSONObject() else JSONObject(raw)
                    if (status !in 200..299 || !json.optBoolean("ok", true)) error("J5 HTTP $status")
                    return json
                } finally { c.disconnect() }
            }
            val first = fetch(today)
            val switch = first.optJSONObject("current")?.optString("schedule_switch_time", "14:15") ?: "14:15"
            val parts = switch.split(":")
            val switchMinutes = (parts.getOrNull(0)?.toIntOrNull() ?: 14) * 60 + (parts.getOrNull(1)?.toIntOrNull() ?: 15)
            val target = if (now.hour * 60 + now.minute < switchMinutes) today else today.plusDays(1)
            val data = if (target == today) first else fetch(target)
            val current = data.optJSONObject("current")
            val archive = data.optJSONObject("archive")
            val classData = current?.optJSONObject("schedule_data")?.optJSONObject("classes")?.optJSONObject(cls)
            val source = if (now.hour * 60 + now.minute < switchMinutes && archive != null) archive.optJSONArray("lessons") else classData?.optJSONArray("lessons")
            val syncedAt = System.currentTimeMillis()
            val payload = JSONObject().put("date", target.toString()).put("class_name", cls).put("lessons", source ?: JSONArray())
                .put("last_sync_at", syncedAt).put("last_server_check", syncedAt).put("server_online", true)
                .put("schedule_updated_at", current?.optString("updated_at").orEmpty())
            prefs.edit().putString("tile_payload", payload.toString()).putString("class_name", cls)
                .putLong("last_schedule_refresh", syncedAt).putLong("last_server_check", syncedAt).apply()
            runCatching { TileService.getUpdater(applicationContext).requestUpdate(ScheduleTileService::class.java) }
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }
}

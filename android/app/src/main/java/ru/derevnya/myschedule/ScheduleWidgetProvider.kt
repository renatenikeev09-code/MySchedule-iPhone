package ru.derevnya.myschedule

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class ScheduleWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        ids.forEach { id -> manager.updateAppWidget(id, buildViews(context, id)) }
    }
    companion object {
        fun refresh(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, ScheduleWidgetProvider::class.java))
            if (ids.isNotEmpty()) ScheduleWidgetProvider().onUpdate(context, manager, ids)
        }
        private fun minutes(value: String): Int {
            val p = value.split(":")
            if (p.size != 2) return -1
            return (p[0].toIntOrNull() ?: -1) * 60 + (p[1].toIntOrNull() ?: -1)
        }
        private fun buildViews(context: Context, widgetId: Int): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_schedule)
            val raw = context.getSharedPreferences("myschedule_widget", Context.MODE_PRIVATE).getString("snapshot", null)
            var date = "Открой приложение для синхронизации"
            var cls = "MySchedule · J5"
            var title = "Расписание не загружено"
            var meta = "Данные появятся после входа"
            var second = "Источник: база данных J5"
            try {
                if (!raw.isNullOrBlank()) {
                    val data = JSONObject(raw)
                    val tz = TimeZone.getTimeZone("Europe/Saratov")
                    val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = tz }.format(Calendar.getInstance(tz).time)
                    val scheduleDate = data.optString("date", today)
                    val parsedDate = try { SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = tz }.parse(scheduleDate) } catch (_: Exception) { null }
                    if (parsedDate != null) date = SimpleDateFormat("EEE, d MMM", Locale("ru")).apply { timeZone = tz }.format(parsedDate)
                    cls = "КЛАСС " + data.optString("className", "—") + " · J5"
                    val now = Calendar.getInstance(tz)
                    val minute = if (scheduleDate == today) now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE) else 0
                    val lessons = data.optJSONArray("lessons")
                    var active: String? = null
                    var activeMeta: String? = null
                    var next: String? = null
                    var nextMeta: String? = null
                    var later: String? = null
                    var laterMeta: String? = null
                    if (lessons != null) for (i in 0 until lessons.length()) {
                        val item = lessons.optJSONObject(i) ?: continue
                        val start = item.optString("start")
                        val end = item.optString("end")
                        val s = minutes(start)
                        val e = minutes(end)
                        val subject = item.optString("subject", "Урок")
                        val room = item.optString("room")
                        val detail = start + "–" + end + if (room.isNotBlank()) " · Каб. " + room else ""
                        if (s >= 0 && e > s && minute >= s && minute < e) {
                            active = subject
                            activeMeta = "Сейчас · " + detail
                        } else if (s > minute) {
                            if (next == null) { next = subject; nextMeta = "Далее · " + detail }
                            else if (later == null) { later = subject; laterMeta = detail }
                        }
                    }
                    if (active != null) { title = active; meta = activeMeta ?: "" }
                    else if (next != null) { title = next; meta = nextMeta ?: "" }
                    else { title = "Уроки закончились"; meta = "На сегодня больше нет занятий" }
                    second = if (later != null) "ПОТОМ · " + later + " · " + (laterMeta ?: "")
                        else "Синхронизация: " + data.optString("updatedAt", "сейчас").take(16)
                }
            } catch (_: Exception) {
                title = "Не удалось прочитать расписание"
                meta = "Открой приложение и обнови данные"
            }
            views.setTextViewText(R.id.widget_date, date)
            views.setTextViewText(R.id.widget_class, cls)
            views.setTextViewText(R.id.widget_title, title)
            views.setTextViewText(R.id.widget_meta, meta)
            views.setTextViewText(R.id.widget_second, second)
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pending = PendingIntent.getActivity(context, widgetId, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            views.setOnClickPendingIntent(R.id.widget_root, pending)
            return views
        }
    }
}
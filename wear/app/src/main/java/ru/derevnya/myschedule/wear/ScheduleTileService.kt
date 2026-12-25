package ru.derevnya.myschedule.wear

import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.DimensionBuilders
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import androidx.wear.protolayout.TimelineBuilders
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import org.json.JSONObject
import java.time.ZoneId
import java.time.ZonedDateTime

class ScheduleTileService : TileService() {
    override fun onTileRequest(requestParams: RequestBuilders.TileRequest): ListenableFuture<TileBuilders.Tile> {
        val payload = readPayload()
        val now = ZonedDateTime.now(ZoneId.of("Europe/Saratov"))
        val minute = now.hour * 60 + now.minute
        val lessons = payload?.optJSONArray("lessons")
        var current: JSONObject? = null
        var next: JSONObject? = null

        if (lessons != null) {
            for (i in 0 until lessons.length()) {
                val lesson = lessons.optJSONObject(i) ?: continue
                val start = toMinutes(lesson.optString("start"))
                val end = toMinutes(lesson.optString("end"))
                if (minute in start until end) {
                    current = lesson
                    break
                }
                if (start > minute && (next == null || start < toMinutes(next.optString("start")))) {
                    next = lesson
                }
            }
        }

        val focus = current ?: next
        val state = when {
            payload == null -> "ОТКРОЙТЕ ПРИЛОЖЕНИЕ"
            current != null -> "ИДЁТ СЕЙЧАС"
            next != null -> "СЛЕДУЮЩИЙ УРОК"
            else -> "НА СЕГОДНЯ ВСЁ"
        }
        val subject = focus?.optString("subject").orEmpty().ifBlank {
            if (payload == null) "Войдите и обновите расписание" else "Уроки закончились"
        }
        val time = focus?.let { it.optString("start") + "–" + it.optString("end") }.orEmpty()
        val room = focus?.optString("room").orEmpty()
        val className = payload?.optString("class_name").orEmpty()
        val date = payload?.optString("date").orEmpty()
        val checkedAt = payload?.optLong("last_server_check", 0L) ?: 0L
        val syncedAt = payload?.optLong("last_sync_at", 0L) ?: 0L
        val status = if (payload == null) "НЕТ ДАННЫХ" else if (checkedAt > 0L) "J5 ПРОВЕРЕН · " + java.time.Instant.ofEpochMilli(checkedAt).atZone(ZoneId.of("Europe/Saratov")).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm")) else "СТАТУС НЕ ПРОВЕРЕН"
        val sync = if (syncedAt > 0L) "СИНХР. " + java.time.Instant.ofEpochMilli(syncedAt).atZone(ZoneId.of("Europe/Saratov")).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm")) else "НЕТ СИНХРОНИЗАЦИИ"

        val content = LayoutElementBuilders.Column.Builder()
            .addContent(text("MYSCHEDULE", 10f))
            .addContent(text(status, 9f))
            .addContent(text(sync, 9f))
            .addContent(text(state, 11f))
            .addContent(text(subject, 18f))
            .addContent(text(time + if (room.isNotBlank()) " · $room" else "", 11f))
            .addContent(text(listOf(className, date).filter { it.isNotBlank() }.joinToString(" · "), 9f))
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setWidth(DimensionBuilders.expand())
            .setHeight(DimensionBuilders.expand())
            .build()

        val launch = ActionBuilders.LaunchAction.Builder()
            .setAndroidActivity(
                ActionBuilders.AndroidActivity.Builder()
                    .setPackageName(packageName)
                    .setClassName(MainActivity::class.java.name)
                    .build()
            )
            .build()
        val clickable = ModifiersBuilders.Clickable.Builder()
            .setId("open_myschedule")
            .setOnClick(launch)
            .build()
        val root = LayoutElementBuilders.Box.Builder()
            .addContent(content)
            .setModifiers(ModifiersBuilders.Modifiers.Builder().setClickable(clickable).build())
            .setWidth(DimensionBuilders.expand())
            .setHeight(DimensionBuilders.expand())
            .build()

        val layout = LayoutElementBuilders.Layout.Builder().setRoot(root).build()
        val timeline = TimelineBuilders.Timeline.Builder()
            .addTimelineEntry(
                TimelineBuilders.TimelineEntry.Builder()
                    .setLayout(layout)
                    .build()
            )
            .build()
        val tile = TileBuilders.Tile.Builder()
            .setResourcesVersion("myschedule-watch-tile-v1")
            .setTileTimeline(timeline)
            .setFreshnessIntervalMillis(60_000L)
            .build()
        return Futures.immediateFuture(tile)
    }

    override fun onTileResourcesRequest(requestParams: RequestBuilders.ResourcesRequest): ListenableFuture<ResourceBuilders.Resources> {
        return Futures.immediateFuture(
            ResourceBuilders.Resources.Builder()
                .setVersion("myschedule-watch-tile-v1")
                .build()
        )
    }

    private fun readPayload(): JSONObject? = runCatching {
        val key = MasterKey.Builder(this).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        val prefs = EncryptedSharedPreferences.create(
            this,
            "myschedule_watch",
            key,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
        prefs.getString("tile_payload", null)?.let(::JSONObject)
    }.getOrNull()

    private fun text(value: String, size: Float): LayoutElementBuilders.Text {
        return LayoutElementBuilders.Text.Builder()
            .setText(value)
            .setFontStyle(
                LayoutElementBuilders.FontStyle.Builder()
                    .setSize(DimensionBuilders.sp(size))
                    .build()
            )
            .build()
    }

    private fun toMinutes(value: String): Int {
        val parts = value.split(":")
        return (parts.getOrNull(0)?.toIntOrNull() ?: 0) * 60 +
            (parts.getOrNull(1)?.take(2)?.toIntOrNull() ?: 0)
    }
}

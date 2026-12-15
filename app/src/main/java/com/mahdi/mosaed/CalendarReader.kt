package com.mahdi.mosaed

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.provider.CalendarContract
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

object CalendarReader {
    fun events(ctx: Context, fromMs: Long, toMs: Long, max: Int = 30): List<String> {
        if (!Util.has(ctx, Manifest.permission.READ_CALENDAR)) return emptyList()
        val b = CalendarContract.Instances.CONTENT_URI.buildUpon()
        ContentUris.appendId(b, fromMs)
        ContentUris.appendId(b, toMs)
        val out = mutableListOf<String>()
        val fmt = SimpleDateFormat("EEE yyyy-MM-dd HH:mm", Locale.US)
        val dayFmt = SimpleDateFormat("EEE yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        try {
            ctx.contentResolver.query(
                b.build(),
                arrayOf(CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN, CalendarContract.Instances.ALL_DAY),
                null, null, "${CalendarContract.Instances.BEGIN} ASC"
            )?.use { c ->
                while (c.moveToNext() && out.size < max) {
                    val title = c.getString(0) ?: "(بدون عنوان)"
                    val begin = c.getLong(1)
                    val allDay = c.getInt(2) == 1
                    out.add(if (allDay) "${dayFmt.format(Date(begin))} (all day) — $title" else "${fmt.format(Date(begin))} — $title")
                }
            }
        } catch (e: Exception) { }
        return out
    }

    /** From the start of today for [days] days. */
    fun upcoming(ctx: Context, days: Int): List<String> {
        val cal = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
        }
        val from = cal.timeInMillis
        return events(ctx, from, from + days * 86_400_000L)
    }

    fun asPrompt(ctx: Context, days: Int): String {
        if (!Util.has(ctx, Manifest.permission.READ_CALENDAR)) return "(no calendar permission)"
        val e = upcoming(ctx, days)
        return if (e.isEmpty()) "(no events)" else e.joinToString("\n") { "- $it" }
    }
}

package com.mahdi.mosaed

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Schedules the morning / evening check-ins and the follow-ups. */
object Scheduler {
    const val ACTION = "com.mahdi.mosaed.PROACTIVE"

    private fun pi(ctx: Context, type: String, id: Long, rc: Int): PendingIntent {
        val i = Intent(ctx, ProactiveReceiver::class.java).setAction(ACTION)
            .putExtra("type", type).putExtra("id", id)
        return PendingIntent.getBroadcast(ctx, rc, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun setAlarm(ctx: Context, at: Long, p: PendingIntent) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        try {
            val exact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
            if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, p)
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, p)
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, p)
        }
    }

    fun parseTime(s: String, def: LocalTime): LocalTime = try {
        LocalTime.parse(s.trim().let { if (it.length == 4) "0$it" else it }, DateTimeFormatter.ofPattern("HH:mm"))
    } catch (e: Exception) { def }

    private fun next(t: LocalTime): Long {
        val zone = ZoneId.systemDefault()
        var dt = LocalDateTime.now().toLocalDate().atTime(t)
        if (!dt.isAfter(LocalDateTime.now().plusSeconds(30))) dt = dt.plusDays(1)
        return dt.atZone(zone).toInstant().toEpochMilli()
    }

    fun followupRc(id: Long) = 10_000 + (id % 1_000_000L).toInt()

    fun scheduleAll(ctx: Context) {
        val p = Prefs(ctx)
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val morning = pi(ctx, "morning", 0, 1001)
        val evening = pi(ctx, "evening", 0, 1002)
        am.cancel(morning); am.cancel(evening)
        if (p.proactive) {
            setAlarm(ctx, next(parseTime(p.morningTime, LocalTime.of(8, 30))), morning)
            setAlarm(ctx, next(parseTime(p.eveningTime, LocalTime.of(21, 0))), evening)
        }
        val now = System.currentTimeMillis()
        for (f in Followups.all(ctx)) {
            setAlarm(ctx, maxOf(f.time, now + 15_000), pi(ctx, "followup", f.id, followupRc(f.id)))
        }
    }

    fun cancelFollowup(ctx: Context, id: Long) {
        ctx.getSystemService(AlarmManager::class.java)?.cancel(pi(ctx, "followup", id, followupRc(id)))
    }
}

/** Writes the proactive message with Gemini and posts it as a notification. */
object Proactive {
    private const val CHANNEL = "proactive"

    fun compose(ctx: Context, type: String, topic: String?): String {
        val prefs = Prefs(ctx)
        val fallback = when (type) {
            "morning" -> "صباح الخير! شنو خطتك اليوم؟ تريد أرتبلك شي؟"
            "evening" -> "مساء الخير! شلون كان يومك؟ أكو شي تريدني أذكرك بيه باچر؟"
            else -> "تذكير: ${topic ?: ""}"
        }
        if (prefs.apiKey.isBlank()) return fallback
        val now = ZonedDateTime.now()
        val task = when (type) {
            "morning" -> "MORNING CHECK-IN: greet the user, mention today's important events or reminders if any, and ask about their plan for today."
            "evening" -> "EVENING CHECK-IN: ask how their day went, refer to what was planned today if you know it, and ask if there is anything to remember or schedule for tomorrow."
            else -> "FOLLOW-UP you scheduled earlier about: \"$topic\". Remind the user or ask them about it now, in a caring personal way."
        }
        val sys = """
You are "مساعدي", the user's personal AI assistant and companion on their phone. You remember their life, work and schedule, and you check in on them proactively.
Write ONE short notification message (maximum 2 short sentences) in natural Iraqi Arabic, unless the memory says the user prefers English. Personal, warm, specific to what you know. End with a question when it fits. No markdown, no emojis overload (one emoji max).

Now: ${now.format(DateTimeFormatter.ofPattern("EEEE yyyy-MM-dd HH:mm", Locale.US))}

WHAT YOU KNOW ABOUT THE USER:
${Memory.asPrompt(ctx)}

CALENDAR (today and tomorrow):
${CalendarReader.asPrompt(ctx, 2)}

RECENT CONVERSATION:
${Journal.asPrompt(ctx, 12)}
""".trimIndent()
        return try {
            val contents = JSONArray().put(JSONObject().put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", task))))
            val resp = GeminiClient(prefs.apiKey, prefs.model).generate(sys, contents, null)
            val parts = resp.optJSONArray("candidates")?.optJSONObject(0)
                ?.optJSONObject("content")?.optJSONArray("parts") ?: return fallback
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val p = parts.getJSONObject(i)
                if (p.has("text") && !p.optBoolean("thought", false)) sb.append(p.getString("text"))
            }
            sb.toString().replace("*", "").trim().ifEmpty { fallback }
        } catch (e: Exception) { fallback }
    }

    @SuppressLint("MissingPermission")
    fun notify(ctx: Context, text: String, type: String) {
        if (Build.VERSION.SDK_INT >= 33 && !Util.has(ctx, Manifest.permission.POST_NOTIFICATIONS)) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(NotificationChannel(CHANNEL, "متابعة وتذكيرات المساعد", NotificationManager.IMPORTANCE_HIGH))
        val open = Intent(ctx, AssistActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(AssistActivity.EXTRA_PROACTIVE, text)
        val rc = (System.currentTimeMillis() % 100_000).toInt()
        val pi = PendingIntent.getActivity(ctx, rc, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setColor(ctx.getColor(R.color.primary))
            .setContentTitle(when (type) { "morning" -> "مساعدي ☀️"; "evening" -> "مساعدي 🌙"; else -> "مساعدي 🔔" })
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        NotificationManagerCompat.from(ctx).notify(rc, n)
        Journal.add(ctx, "model", text)
    }
}

class ProactiveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Scheduler.ACTION) return
        val type = intent.getStringExtra("type") ?: return
        val id = intent.getLongExtra("id", 0L)
        val app = context.applicationContext
        val pending = goAsync()
        Thread {
            try {
                var topic: String? = null
                var go = true
                if (type == "followup") {
                    val f = Followups.get(app, id)
                    if (f == null) go = false else { topic = f.topic; Followups.remove(app, id) }
                }
                if (go) Proactive.notify(app, Proactive.compose(app, type, topic), type)
            } catch (e: Exception) {
            } finally {
                try { Scheduler.scheduleAll(app) } catch (e: Exception) {}
                pending.finish()
            }
        }.start()
    }
}

/** Re-creates the alarms after a reboot or an app update. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON" -> Scheduler.scheduleAll(context.applicationContext)
        }
    }
}

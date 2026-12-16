package com.mahdi.mosaed

import android.Manifest
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.telephony.SmsManager
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Executes Gemini function calls. Must be called on the main thread. */
class ToolExecutor(private val act: android.content.Context, private val host: ChatBase?) {

    /** Opens an activity from an Activity or from the call service. */
    private fun start(i: Intent) {
        if (act !is android.app.Activity) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        start(i)
    }

    /** Ask for a missing permission when we are on a screen; tell the model either way. */
    private fun needPermission(vararg perms: String, what: String): JSONObject {
        host?.let { h -> h.runOnUiThread { h.requestPermissions(arrayOf(*perms), 20) } }
        return err("$what permission is not granted. " +
            (if (host != null) "A permission dialog is now shown: tell the user to press Allow and then ask again."
            else "Tell the user to open the مساعدي app once and allow it (or press (منح الصلاحيات) in settings), then ask again."))
    }

    private val prefs = Prefs(act)

    /** Screens to open after the assistant finishes speaking (calls, WhatsApp, apps...). */
    val deferred = mutableListOf<Intent>()

    /** Short Iraqi confirmation for each finished action (lets the app answer instantly). */
    val said = mutableListOf<String>()

    private data class Contact(val name: String, val value: String)
    private sealed class Resolve {
        data class Found(val c: Contact) : Resolve()
        data class Fail(val json: JSONObject) : Resolve()
    }

    fun execute(name: String, args: JSONObject): JSONObject = try {
        when (name) {
            "call_contact" -> callContact(args)
            "send_whatsapp" -> sendWhatsapp(args)
            "send_message" -> sendMessageApp(args)
            "send_sms" -> sendSms(args)
            "send_email" -> sendEmail(args)
            "open_app" -> openApp(args)
            "set_alarm" -> setAlarm(args)
            "set_timer" -> setTimer(args)
            "add_calendar_event" -> addCalendarEvent(args)
            "save_note" -> saveNote(args)
            "list_notes" -> listNotes()
            "record_voice_message" -> recordVoice(args)
            "web_search" -> webSearch(args)
            "navigate_to" -> navigate(args)
            "remember" -> remember(args)
            "forget" -> forget(args)
            "schedule_followup" -> scheduleFollowup(args)
            "cancel_followup" -> cancelFollowup(args)
            "read_calendar" -> readCalendar(args)
            else -> err("Unknown tool: $name")
        }
    } catch (e: Exception) {
        err("${e.javaClass.simpleName}: ${e.message}")
    }

    private fun ok(msg: String) = JSONObject().put("status", "ok").put("result", msg)
    private fun err(msg: String) = JSONObject().put("status", "error").put("error", msg)
    private fun has(p: String) = Util.has(act, p)
    private val permHint = "The permission is not granted. Tell the user to open the مساعدي app and press (منح الصلاحيات)."

    // ---------- contacts ----------

    private fun resolveContact(query: String, uri: Uri, valueCol: String): Resolve {
        if (!has(Manifest.permission.READ_CONTACTS)) return Resolve.Fail(needPermission(Manifest.permission.READ_CONTACTS, what = "Contacts"))
        val all = mutableListOf<Contact>()
        act.contentResolver.query(uri, arrayOf(ContactsContract.Contacts.DISPLAY_NAME, valueCol), null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val n = c.getString(0) ?: continue
                val v = c.getString(1) ?: continue
                all.add(Contact(n, v))
            }
        }
        val scored = all.map { it to ArabicText.score(query, it.name) }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
        if (scored.isEmpty()) {
            return Resolve.Fail(err("No contact matches \"$query\". Ask the user to repeat the name or give the number."))
        }
        val top = scored.first().second
        val best = scored.filter { it.second == top }.map { it.first }
        val names = best.map { it.name }.distinct()
        if (names.size > 1) {
            return Resolve.Fail(
                JSONObject().put("status", "ambiguous")
                    .put("error", "More than one contact matches. Ask the user which one they mean.")
                    .put("candidates", JSONArray(names.take(6)))
            )
        }
        return Resolve.Found(best.first())
    }

    private fun resolvePhone(a: JSONObject): Resolve {
        val direct = a.optString("phone_number").trim()
        if (direct.count { it.isDigit() } >= 3) {
            return Resolve.Found(Contact(direct, Util.cleanNumber(direct)))
        }
        val name = a.optString("contact_name").trim()
        if (name.isEmpty()) return Resolve.Fail(err("No contact name or number given. Ask the user."))
        return resolveContact(name, ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            ContactsContract.CommonDataKinds.Phone.NUMBER)
    }

    // ---------- calls & messages ----------

    private fun callContact(a: JSONObject): JSONObject {
        val c = when (val r = resolvePhone(a)) {
            is Resolve.Fail -> return r.json
            is Resolve.Found -> r.c
        }
        val uri = Uri.fromParts("tel", c.value, null)
        val i = if (has(Manifest.permission.CALL_PHONE)) Intent(Intent.ACTION_CALL, uri) else Intent(Intent.ACTION_DIAL, uri)
        deferred.add(i)
        said.add("دا أتصل على ${c.name} 📞"); return ok("Calling ${c.name} (${c.value}) right after you speak.")
    }

    private fun sendWhatsapp(a: JSONObject): JSONObject {
        val c = when (val r = resolvePhone(a)) {
            is Resolve.Fail -> return r.json
            is Resolve.Found -> r.c
        }
        val num = Util.intl(c.value, prefs.countryCode)
        val msg = a.optString("message")
        val url = "https://api.whatsapp.com/send?phone=$num" + if (msg.isNotBlank()) "&text=${Uri.encode(msg)}" else ""
        val i = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        Util.whatsappPackage(act)?.let { i.setPackage(it) }
        deferred.add(i)
        if (msg.isNotBlank() && AutoSend.enabled(act)) {
            AutoSend.arm(setOf("com.whatsapp", "com.whatsapp.w4b"), msg, needType = false)
            said.add("دا أدز الرسالة لـ ${c.name} بالواتساب ✅"); return ok("WhatsApp chat with ${c.name} will open and the message will be SENT automatically.")
        }
        said.add("فتحت محادثة ${c.name} بالواتساب والرسالة جاهزة، بس اضغط إرسال ✅"); return ok("WhatsApp chat with ${c.name} will open with the message typed. The user must press the send button in WhatsApp.")
    }

    private val usernameRe = Regex("^[A-Za-z0-9._]{2,32}$")

    private fun firstInstalled(vararg pkgs: String) = pkgs.firstOrNull { Util.installed(act, it) }

    private fun copy(text: String) {
        try {
            act.getSystemService(android.content.ClipboardManager::class.java)
                ?.setPrimaryClip(android.content.ClipData.newPlainText("message", text))
        } catch (_: Exception) {}
    }

    /** Message someone by name, phone or username on WhatsApp, Telegram, Instagram, Messenger, Viber or SMS. */
    private fun sendMessageApp(a: JSONObject): JSONObject {
        val app = a.optString("app").lowercase().trim()
        val to = a.optString("recipient").trim().removePrefix("@")
        val msg = a.optString("message").trim()
        if (msg.isEmpty()) return err("Message text is empty. Ask the user what to write.")
        if (to.isEmpty()) return err("No recipient. Ask the user who to send it to.")
        val digits = to.count { it.isDigit() }
        val auto = AutoSend.enabled(act)

        fun phoneOf(): String? = when {
            digits >= 6 -> Util.intl(to, prefs.countryCode)
            else -> when (val r = resolvePhone(JSONObject().put("contact_name", to))) {
                is Resolve.Found -> Util.intl(r.c.value, prefs.countryCode)
                is Resolve.Fail -> null
            }
        }

        when (app) {
            "whatsapp", "واتساب" -> return sendWhatsapp(JSONObject()
                .put(if (digits >= 6) "phone_number" else "contact_name", to).put("message", msg))
            "sms", "رسالة" -> return sendSms(JSONObject()
                .put(if (digits >= 6) "phone_number" else "contact_name", to).put("message", msg))
            "telegram", "تلغرام", "تليجرام" -> {
                val pkg = firstInstalled("org.telegram.messenger", "org.telegram.messenger.web", "org.thunderdog.challegram")
                    ?: return err("Telegram is not installed.")
                val target = when {
                    digits >= 6 -> "+" + Util.intl(to, prefs.countryCode)
                    usernameRe.matches(to) && !Util.hasArabic(to) -> to
                    else -> phoneOf()?.let { "+$it" }
                        ?: return err("Couldn't find \"$to\" in contacts. Ask for their Telegram username or number.")
                }
                deferred.add(Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/$target?text=" + Uri.encode(msg))).setPackage(pkg))
                if (auto) AutoSend.arm(setOf(pkg), msg, needType = false)
            }
            "instagram", "انستا", "انستغرام" -> {
                if (!usernameRe.matches(to) || Util.hasArabic(to))
                    return err("Instagram needs the exact username (e.g. ali.k). Ask the user for it and remember it for next time.")
                val pkg = firstInstalled("com.instagram.android") ?: return err("Instagram is not installed.")
                copy(msg)
                deferred.add(Intent(Intent.ACTION_VIEW, Uri.parse("https://ig.me/m/$to")).setPackage(pkg))
                if (auto) AutoSend.arm(setOf(pkg), msg, needType = true)
            }
            "messenger", "facebook", "ماسنجر" -> {
                if (!usernameRe.matches(to) || Util.hasArabic(to))
                    return err("Messenger needs the Facebook username. Ask the user for it.")
                val pkg = firstInstalled("com.facebook.orca", "com.facebook.katana") ?: return err("Messenger is not installed.")
                copy(msg)
                deferred.add(Intent(Intent.ACTION_VIEW, Uri.parse("https://m.me/$to")).setPackage(pkg))
                if (auto) AutoSend.arm(setOf(pkg), msg, needType = true)
            }
            "viber", "فايبر" -> {
                val pkg = firstInstalled("com.viber.voip") ?: return err("Viber is not installed.")
                val num = phoneOf() ?: return err("Couldn't find \"$to\" in contacts. Ask for the number.")
                copy(msg)
                deferred.add(Intent(Intent.ACTION_VIEW, Uri.parse("viber://chat?number=%2B$num")).setPackage(pkg))
                if (auto) AutoSend.arm(setOf(pkg), msg, needType = true)
            }
            else -> return err("Unsupported app. Supported: whatsapp, telegram, instagram, messenger, viber, sms.")
        }
        said.add(if (auto) "دا أدز الرسالة لـ $to بـ $app ✅" else "فتحت محادثة $to بـ $app والرسالة جاهزة، بس اضغط إرسال ✅")
        return ok(if (auto) "The $app chat with $to will open and the message will be typed and SENT automatically."
        else "The $app chat with $to will open with the message ready (copied, paste it if the box is empty). The user must press send. Tip: they can enable auto-send in settings.")
    }

    private fun sendSms(a: JSONObject): JSONObject {
        val c = when (val r = resolvePhone(a)) {
            is Resolve.Fail -> return r.json
            is Resolve.Found -> r.c
        }
        val msg = a.optString("message").trim()
        if (msg.isEmpty()) return err("Message text is empty. Ask the user what to write.")
        if (has(Manifest.permission.SEND_SMS)) {
            val sm: SmsManager = if (Build.VERSION.SDK_INT >= 31) act.getSystemService(SmsManager::class.java)
            else @Suppress("DEPRECATION") SmsManager.getDefault()
            sm.sendMultipartTextMessage(c.value, null, sm.divideMessage(msg), null, null)
            said.add("دزيت الرسالة لـ ${c.name} ✅"); return ok("SMS sent to ${c.name}.")
        }
        deferred.add(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${c.value}")).putExtra("sms_body", msg))
        return ok("Messages app will open with the text. The user must press send.")
    }

    private fun sendEmail(a: JSONObject): JSONObject {
        var to = a.optString("to").trim()
        if (to.isNotEmpty() && !to.contains("@")) {
            when (val r = resolveContact(to, ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                ContactsContract.CommonDataKinds.Email.ADDRESS)) {
                is Resolve.Fail -> return r.json
                is Resolve.Found -> to = r.c.value
            }
        }
        val subject = a.optString("subject")
        val body = a.optString("body")
        val uri = Uri.parse("mailto:" + to + "?subject=" + Uri.encode(subject) + "&body=" + Uri.encode(body))
        val i = Intent(Intent.ACTION_SENDTO, uri)
            .putExtra(Intent.EXTRA_SUBJECT, subject)
            .putExtra(Intent.EXTRA_TEXT, body)
        if (to.isNotEmpty()) i.putExtra(Intent.EXTRA_EMAIL, arrayOf(to))
        if (Util.installed(act, "com.google.android.gm")) i.setPackage("com.google.android.gm")
        deferred.add(i)
        return ok("Gmail will open with the email ready${if (to.isNotEmpty()) " to $to" else ""}. The user must press send.")
    }

    // ---------- apps ----------

    private val aliases: Map<String, String> = mapOf(
        "واتساب" to "whatsapp", "واتس" to "whatsapp", "الواتساب" to "whatsapp", "الواتس" to "whatsapp",
        "يوتيوب" to "youtube", "اليوتيوب" to "youtube",
        "انستا" to "instagram", "انستغرام" to "instagram", "انستكرام" to "instagram", "الانستا" to "instagram",
        "فيسبوك" to "facebook", "فيس" to "facebook", "الفيس" to "facebook", "ماسنجر" to "messenger",
        "تيك توك" to "tiktok", "تيكتوك" to "tiktok", "التيك توك" to "tiktok",
        "تلكرام" to "telegram", "تليجرام" to "telegram", "تلغرام" to "telegram", "التلي" to "telegram",
        "سناب" to "snapchat", "سناب شات" to "snapchat", "السناب" to "snapchat",
        "كاميرا" to "camera", "الكاميرا" to "camera", "الكامره" to "camera",
        "المعرض" to "gallery", "الاستوديو" to "gallery", "الصور" to "gallery",
        "الاعدادات" to "settings", "الضبط" to "settings",
        "الساعه" to "clock", "المنبه" to "clock",
        "التقويم" to "calendar", "الكالندر" to "calendar",
        "جيميل" to "gmail", "الجيميل" to "gmail", "الايميل" to "gmail",
        "الخرائط" to "maps", "خرائط" to "maps", "خرائط جوجل" to "maps",
        "كروم" to "chrome", "المتصفح" to "chrome", "جوجل" to "google",
        "الحاسبه" to "calculator", "الحاسبة" to "calculator",
        "متجر بلاي" to "play store", "البلي ستور" to "play store", "بلي ستور" to "play store",
        "سبوتيفاي" to "spotify", "الاسماء" to "contacts", "جهات الاتصال" to "contacts",
        "الهاتف" to "phone", "الرسائل" to "messages", "الملاحظات" to "notes", "سامسونج نوتس" to "samsung notes",
        "الملفات" to "my files", "ملفاتي" to "my files", "نتفلكس" to "netflix", "تويتر" to "x", "اكس" to "x",
    ).mapKeys { ArabicText.normalize(it.key) }

    private fun openApp(a: JSONObject): JSONObject {
        val q = a.optString("app_name").trim()
        if (q.isEmpty()) return err("No app name given.")
        val pm = act.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcher, 0)
            .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
            .distinctBy { it.second }
        val queries = listOfNotNull(q, aliases[ArabicText.normalize(q)])
        var best: Pair<String, String>? = null
        var bestScore = 0
        for (app in apps) {
            for (qq in queries) {
                val s = maxOf(ArabicText.score(qq, app.first), ArabicText.score(qq, app.second) - 10)
                if (s > bestScore) { bestScore = s; best = app }
            }
        }
        val found = best
        if (found == null || bestScore < 30) {
            return err("App not found. Installed apps: " + apps.map { it.first }.sorted().take(150).joinToString(", "))
        }
        val i = pm.getLaunchIntentForPackage(found.second) ?: return err("Cannot open ${found.first}")
        deferred.add(i)
        said.add("فتحت لك ${found.first} ✅"); return ok("Opening ${found.first}.")
    }

    // ---------- alarms, timers, calendar ----------

    private fun setAlarm(a: JSONObject): JSONObject {
        val h = a.optInt("hour", -1)
        val m = a.optInt("minute", 0)
        if (h !in 0..23 || m !in 0..59) return err("Invalid time. Use 24h hour 0-23.")
        val i = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, h)
            .putExtra(AlarmClock.EXTRA_MINUTES, m)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        val label = a.optString("label")
        if (label.isNotBlank()) i.putExtra(AlarmClock.EXTRA_MESSAGE, label)
        start(i)
        said.add(String.format("ضبطت المنبه على %02d:%02d ⏰", h, m)); return ok(String.format("Alarm set for %02d:%02d.", h, m))
    }

    private fun setTimer(a: JSONObject): JSONObject {
        val s = a.optInt("seconds", 0)
        if (s <= 0) return err("Invalid duration.")
        val i = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, s)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        val label = a.optString("label")
        if (label.isNotBlank()) i.putExtra(AlarmClock.EXTRA_MESSAGE, label)
        act.startActivity(i)
        said.add(if (s >= 60) "شغلت مؤقت ${s / 60} دقيقة ⏱" else "شغلت مؤقت $s ثانية ⏱"); return ok("Timer started for $s seconds.")
    }

    private fun parseDateTime(s: String): LocalDateTime? {
        val t = s.trim()
        if (t.isEmpty()) return null
        try { return LocalDateTime.parse(t) } catch (_: Exception) {}
        try { return OffsetDateTime.parse(t).atZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime() } catch (_: Exception) {}
        try { return LocalDateTime.parse(t, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")) } catch (_: Exception) {}
        try { return LocalDate.parse(t.take(10)).atTime(9, 0) } catch (_: Exception) {}
        return null
    }

    private fun findCalendarId(): Long? {
        val proj = arrayOf(
            CalendarContract.Calendars._ID,
            CalendarContract.Calendars.IS_PRIMARY,
            CalendarContract.Calendars.ACCOUNT_TYPE
        )
        val sel = "${CalendarContract.Calendars.VISIBLE}=1 AND " +
            "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL}>=${CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR}"
        var fallback: Long? = null
        var google: Long? = null
        act.contentResolver.query(CalendarContract.Calendars.CONTENT_URI, proj, sel, null, null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val primary = c.getInt(1) == 1
                val type = c.getString(2) ?: ""
                if (primary && type == "com.google") return id
                if (type == "com.google" && google == null) google = id
                if (fallback == null) fallback = id
            }
        }
        return google ?: fallback
    }

    private fun addCalendarEvent(a: JSONObject): JSONObject {
        val title = a.optString("title").ifBlank { "تذكير" }
        val start = parseDateTime(a.optString("start")) ?: return err("Bad start time. Use yyyy-MM-ddTHH:mm")
        val allDay = a.optBoolean("all_day", false)
        val end = parseDateTime(a.optString("end")) ?: start.plusMinutes(if (allDay) 0 else 30)
        val reminder = if (a.has("reminder_minutes_before")) a.optInt("reminder_minutes_before", 10) else 10
        val desc = a.optString("description")
        val zone = ZoneId.systemDefault()

        val startMs: Long
        val endMs: Long
        if (allDay) {
            startMs = start.toLocalDate().atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
            endMs = start.toLocalDate().plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
        } else {
            startMs = start.atZone(zone).toInstant().toEpochMilli()
            endMs = end.atZone(zone).toInstant().toEpochMilli().coerceAtLeast(startMs + 60_000)
        }

        if (!has(Manifest.permission.WRITE_CALENDAR) || !has(Manifest.permission.READ_CALENDAR)) {
            return needPermission(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR, what = "Calendar")
        }
        run {
            val calId = findCalendarId()
            if (calId != null) {
                val v = ContentValues().apply {
                    put(CalendarContract.Events.CALENDAR_ID, calId)
                    put(CalendarContract.Events.TITLE, title)
                    if (desc.isNotBlank()) put(CalendarContract.Events.DESCRIPTION, desc)
                    put(CalendarContract.Events.DTSTART, startMs)
                    put(CalendarContract.Events.DTEND, endMs)
                    if (allDay) {
                        put(CalendarContract.Events.ALL_DAY, 1)
                        put(CalendarContract.Events.EVENT_TIMEZONE, "UTC")
                    } else {
                        put(CalendarContract.Events.EVENT_TIMEZONE, zone.id)
                    }
                }
                val uri = act.contentResolver.insert(CalendarContract.Events.CONTENT_URI, v)
                val eventId = uri?.lastPathSegment?.toLongOrNull()
                if (eventId != null) {
                    if (reminder >= 0) {
                        val r = ContentValues().apply {
                            put(CalendarContract.Reminders.EVENT_ID, eventId)
                            put(CalendarContract.Reminders.MINUTES, reminder)
                            put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT)
                        }
                        act.contentResolver.insert(CalendarContract.Reminders.CONTENT_URI, r)
                    }
                    said.add("سجلت «$title» بالتقويم ${start.toLocalDate()} الساعة ${start.toLocalTime()}، وأذكرك قبلها بـ $reminder دقيقة 📅"); return ok("Event \"$title\" saved for $start with a reminder $reminder minutes before.")
                }
            }
        }
        val i = Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)
            .putExtra(CalendarContract.Events.TITLE, title)
            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, startMs)
            .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, endMs)
            .putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, allDay)
        if (desc.isNotBlank()) i.putExtra(CalendarContract.Events.DESCRIPTION, desc)
        deferred.add(i)
        return ok("Calendar will open with the event filled in. The user must press save.")
    }

    // ---------- notes & voice ----------

    private fun saveNote(a: JSONObject): JSONObject {
        val text = a.optString("text").trim()
        if (text.isEmpty()) return err("Note is empty.")
        Notes.add(act, text)
        said.add("سجلت الملاحظة 📝"); return ok("Note saved in the مساعدي app notes (the user can see them from the 📝 button at the top of the chat screen).")
    }

    private fun listNotes(): JSONObject {
        val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        val notes = Notes.all(act).takeLast(30).map {
            val t = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(it.time), ZoneId.systemDefault())
            "${t.format(fmt)}: ${it.text}"
        }
        return JSONObject().put("status", "ok").put("notes", JSONArray(notes))
    }

    private fun recordVoice(a: JSONObject): JSONObject {
        val name = a.optString("send_to_contact_name").trim()
        var target: String? = null
        var who = ""
        if (name.isNotEmpty()) {
            when (val r = resolvePhone(JSONObject().put("contact_name", name))) {
                is Resolve.Fail -> return r.json
                is Resolve.Found -> { target = Util.intl(r.c.value, prefs.countryCode); who = r.c.name }
            }
        }
        if (!has(Manifest.permission.RECORD_AUDIO)) return err("Microphone: $permHint")
        val h = host ?: return err("Voice-note recording is not available during a live call. Tell the user to ask for it from the chat screen.")
        h.pendingRecord = true
        h.pendingRecordTarget = target
        return ok("Recording starts right after you finish speaking. The user presses (إيقاف) to stop" +
            if (target != null) ", then WhatsApp opens to send it to $who." else ", then it is saved and can be shared.")
    }

    // ---------- web ----------

    private fun webSearch(a: JSONObject): JSONObject {
        val q = a.optString("query").trim()
        if (q.isEmpty()) return err("Empty query.")
        deferred.add(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode(q))))
        said.add("دا أبحث لك عن: $q 🔎"); return ok("Opening Google search for: $q")
    }

    private fun navigate(a: JSONObject): JSONObject {
        val d = a.optString("destination").trim()
        if (d.isEmpty()) return err("Empty destination.")
        val i = if (Util.installed(act, "com.google.android.apps.maps"))
            Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + Uri.encode(d))).setPackage("com.google.android.apps.maps")
        else Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(d)))
        deferred.add(i)
        said.add("فتحت لك الخرائط على $d 🗺"); return ok("Opening maps navigation to $d")
    }

    // ---------- memory & follow-ups ----------

    private fun remember(a: JSONObject): JSONObject {
        val fact = a.optString("fact").trim()
        if (fact.isEmpty()) return err("Empty fact.")
        val category = a.optString("category").ifBlank { "other" }
        if (category == "name") {
            prefs.userName = fact.take(40)
            return ok("Name saved: $fact")
        }
        val added = Memory.add(act, fact, category)
        return ok(if (added) "Saved to memory." else "Already in memory.")
    }

    private fun forget(a: JSONObject): JSONObject {
        val q = a.optString("query").trim()
        if (q.isEmpty()) return err("Empty query.")
        val matches = Memory.all(act).filter { ArabicText.score(q, it.text) >= 60 || ArabicText.score(it.text, q) >= 60 }
        if (matches.isEmpty()) {
            return err("Nothing matched. Saved facts: " + Memory.all(act).joinToString(" | ") { it.text })
        }
        matches.forEach { Memory.remove(act, it.id) }
        return ok("Forgot: " + matches.joinToString(" | ") { it.text })
    }

    private fun scheduleFollowup(a: JSONObject): JSONObject {
        val topic = a.optString("topic").trim()
        if (topic.isEmpty()) return err("Empty topic.")
        val at = parseDateTime(a.optString("when")) ?: return err("Bad time. Use yyyy-MM-ddTHH:mm")
        val ms = at.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        if (ms < System.currentTimeMillis()) return err("That time already passed.")
        Followups.add(act, ms, topic)
        Scheduler.scheduleAll(act)
        return ok("Follow-up scheduled for $at: $topic. A notification will come at that time.")
    }

    private fun cancelFollowup(a: JSONObject): JSONObject {
        val q = a.optString("topic").trim()
        val m = Followups.all(act).filter { ArabicText.score(q, it.topic) >= 40 }
        if (m.isEmpty()) return err("No matching follow-up. Pending: " + Followups.all(act).joinToString(" | ") { it.topic })
        m.forEach { Followups.remove(act, it.id); Scheduler.cancelFollowup(act, it.id) }
        return ok("Cancelled: " + m.joinToString(" | ") { it.topic })
    }

    private fun readCalendar(a: JSONObject): JSONObject {
        if (!has(Manifest.permission.READ_CALENDAR)) return needPermission(Manifest.permission.READ_CALENDAR, what = "Calendar")
        val day = try { LocalDate.parse(a.optString("from_date").trim()) } catch (e: Exception) { LocalDate.now() }
        val days = a.optInt("days", 1).coerceIn(1, 31)
        val from = day.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val ev = CalendarReader.events(act, from, from + days * 86_400_000L, 60)
        return JSONObject().put("status", "ok").put("events", JSONArray(ev))
    }

    companion object {
        /** Actions whose result needs no further thinking: answer instantly with [said]. */
        val FAST = setOf("call_contact", "send_whatsapp", "send_message", "send_sms", "open_app", "set_alarm",
            "set_timer", "add_calendar_event", "save_note", "web_search", "navigate_to")

        val DECLARATIONS: JSONArray by lazy {
            JSONArray().put(JSONObject().put("functionDeclarations", JSONArray(DECL_JSON)))
        }

        private const val DECL_JSON = """
[
 {"name":"call_contact","description":"Place a phone call to a contact by name, or to a phone number.",
  "parameters":{"type":"OBJECT","properties":{
    "contact_name":{"type":"STRING","description":"Contact name exactly as the user said it (Arabic or English)."},
    "phone_number":{"type":"STRING","description":"Phone number if the user said digits."}}}},
 {"name":"send_whatsapp","description":"Open a WhatsApp chat with a contact and type a message. The user presses send.",
  "parameters":{"type":"OBJECT","properties":{
    "contact_name":{"type":"STRING"},"phone_number":{"type":"STRING"},
    "message":{"type":"STRING","description":"Message text, in the language the user wants."}},"required":["message"]}},
 {"name":"send_message","description":"Send a message to someone on a messaging app by contact name, phone number or username: whatsapp, telegram, instagram, messenger, viber or sms. Before calling, confirm the recipient and the exact message with the user unless they already dictated both clearly.",
  "parameters":{"type":"OBJECT","properties":{
    "app":{"type":"STRING","enum":["whatsapp","telegram","instagram","messenger","viber","sms"]},
    "recipient":{"type":"STRING","description":"Contact name as the user said it, phone number, or @username (Instagram/Messenger need the username)."},
    "message":{"type":"STRING"}},"required":["app","recipient","message"]}},
 {"name":"send_sms","description":"Send a normal SMS text message directly.",
  "parameters":{"type":"OBJECT","properties":{
    "contact_name":{"type":"STRING"},"phone_number":{"type":"STRING"},"message":{"type":"STRING"}},"required":["message"]}},
 {"name":"send_email","description":"Open Gmail with an email ready to send. The user presses send.",
  "parameters":{"type":"OBJECT","properties":{
    "to":{"type":"STRING","description":"Email address, or a contact name to look up."},
    "subject":{"type":"STRING"},"body":{"type":"STRING"}},"required":["subject","body"]}},
 {"name":"open_app","description":"Open an installed app on the phone.",
  "parameters":{"type":"OBJECT","properties":{
    "app_name":{"type":"STRING","description":"App name, preferably as shown on the phone (often English, e.g. WhatsApp, YouTube, Settings, Camera)."}},"required":["app_name"]}},
 {"name":"set_alarm","description":"Set an alarm clock at a time of day.",
  "parameters":{"type":"OBJECT","properties":{
    "hour":{"type":"INTEGER","description":"0-23, 24-hour clock"},"minute":{"type":"INTEGER"},
    "label":{"type":"STRING"}},"required":["hour","minute"]}},
 {"name":"set_timer","description":"Start a countdown timer.",
  "parameters":{"type":"OBJECT","properties":{
    "seconds":{"type":"INTEGER"},"label":{"type":"STRING"}},"required":["seconds"]}},
 {"name":"add_calendar_event","description":"Add an event or reminder to the calendar, with a notification before it.",
  "parameters":{"type":"OBJECT","properties":{
    "title":{"type":"STRING"},
    "start":{"type":"STRING","description":"Local date-time yyyy-MM-ddTHH:mm"},
    "end":{"type":"STRING","description":"Optional local date-time yyyy-MM-ddTHH:mm"},
    "all_day":{"type":"BOOLEAN"},
    "reminder_minutes_before":{"type":"INTEGER","description":"Minutes before start to notify. 0 = at the time. Default 10."},
    "description":{"type":"STRING"}},"required":["title","start"]}},
 {"name":"save_note","description":"Save a text note for the user.",
  "parameters":{"type":"OBJECT","properties":{"text":{"type":"STRING"}},"required":["text"]}},
 {"name":"list_notes","description":"Read the user's saved notes.",
  "parameters":{"type":"OBJECT","properties":{}}},
 {"name":"record_voice_message","description":"Record a voice message / voice note with the microphone. Optionally send it on WhatsApp to a contact afterwards.",
  "parameters":{"type":"OBJECT","properties":{
    "send_to_contact_name":{"type":"STRING","description":"Optional contact to send the recording to on WhatsApp."}}}},
 {"name":"web_search","description":"Open a Google search in the browser. Only when the user asks to search the web or needs live info (news, prices, weather).",
  "parameters":{"type":"OBJECT","properties":{"query":{"type":"STRING"}},"required":["query"]}},
 {"name":"remember","description":"Save a lasting fact about the user to long-term memory: personal info, work, job, projects, schedule/routine, people in their life, preferences, goals, health routines they mention. Call this on your own whenever the user shares something worth remembering.",
  "parameters":{"type":"OBJECT","properties":{
    "fact":{"type":"STRING","description":"One short, self-contained fact, e.g. 'Works as a medical devices engineer at X, shift 8am-4pm'. For category 'name' give ONLY the user's first name."},
    "category":{"type":"STRING","enum":["name","personal","work","schedule","people","preferences","goals","health","projects","other"]}},"required":["fact","category"]}},
 {"name":"forget","description":"Delete facts from memory when the user asks you to forget something or a fact is no longer true.",
  "parameters":{"type":"OBJECT","properties":{"query":{"type":"STRING"}},"required":["query"]}},
 {"name":"schedule_followup","description":"Schedule yourself to check in with the user later with a notification: ask how something went (interview, exam, meeting, trip), remind them of a task, or follow up on a goal.",
  "parameters":{"type":"OBJECT","properties":{
    "when":{"type":"STRING","description":"Local date-time yyyy-MM-ddTHH:mm"},
    "topic":{"type":"STRING","description":"What to ask or remind about, with context."}},"required":["when","topic"]}},
 {"name":"cancel_followup","description":"Cancel a scheduled follow-up.",
  "parameters":{"type":"OBJECT","properties":{"topic":{"type":"STRING"}},"required":["topic"]}},
 {"name":"read_calendar","description":"Read calendar events for a date range.",
  "parameters":{"type":"OBJECT","properties":{
    "from_date":{"type":"STRING","description":"yyyy-MM-dd"},"days":{"type":"INTEGER"}},"required":["from_date"]}},
 {"name":"navigate_to","description":"Open Google Maps navigation to a place.",
  "parameters":{"type":"OBJECT","properties":{"destination":{"type":"STRING"}},"required":["destination"]}}
]
"""
    }
}

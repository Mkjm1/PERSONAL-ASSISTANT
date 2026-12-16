package com.mahdi.mosaed

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.Spinner
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SettingsActivity : Activity() {

    private lateinit var prefs: Prefs

    private val perms: Array<String> = Util.PERMS

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        Util.styleBars(this)
        prefs = Prefs(this)

        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }

        val name = findViewById<EditText>(R.id.userName)
        val apiKey = findViewById<EditText>(R.id.apiKey)
        val model = findViewById<EditText>(R.id.model)
        val cc = findViewById<EditText>(R.id.countryCode)
        val speak = findViewById<CheckBox>(R.id.speak)
        val autoListen = findViewById<CheckBox>(R.id.autoListen)
        val liveModel = findViewById<EditText>(R.id.liveModel)
        val sideKeyLive = findViewById<CheckBox>(R.id.sideKeyLive)
        val voice = findViewById<Spinner>(R.id.voice)
        val adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, Prefs.VOICES.map { it.second }) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                (super.getView(position, convertView, parent) as TextView).apply {
                    setTextColor(getColor(R.color.text)); textSize = 15f; setPadding(dp(14), 0, dp(14), 0)
                }
            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
                (super.getDropDownView(position, convertView, parent) as TextView).apply {
                    setTextColor(getColor(R.color.text)); setBackgroundColor(getColor(R.color.surface))
                    textSize = 15f; setPadding(dp(16), dp(14), dp(16), dp(14))
                }
        }
        voice.adapter = adapter
        voice.setSelection(Prefs.VOICES.indexOfFirst { it.first == prefs.voice }.coerceAtLeast(0))
        liveModel.setText(prefs.liveModel)
        sideKeyLive.isChecked = prefs.sideKeyLive

        name.setText(prefs.userName)
        apiKey.setText(prefs.apiKey)
        model.setText(prefs.model)
        cc.setText(prefs.countryCode)
        speak.isChecked = prefs.speak
        autoListen.isChecked = prefs.autoListen

        findViewById<View>(R.id.save).setOnClickListener {
            prefs.userName = name.text.toString()
            prefs.apiKey = apiKey.text.toString()
            prefs.model = model.text.toString()
            prefs.countryCode = cc.text.toString()
            prefs.speak = speak.isChecked
            prefs.autoListen = autoListen.isChecked
            prefs.liveModel = liveModel.text.toString()
            prefs.sideKeyLive = sideKeyLive.isChecked
            prefs.voice = Prefs.VOICES[voice.selectedItemPosition.coerceIn(0, Prefs.VOICES.size - 1)].first
            Toast.makeText(this, "انحفظ ✅", Toast.LENGTH_SHORT).show()
            finish()
        }
        findViewById<View>(R.id.perms).setOnClickListener { requestPermissions(perms, 10) }
        findViewById<View>(R.id.defaultAssist).setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        }
        findViewById<View>(R.id.clearNotes).setOnClickListener { Notes.clear(this); refresh() }
        findViewById<View>(R.id.overlayOpen).setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:$packageName")))
            } catch (_: Exception) {}
        }
        findViewById<View>(R.id.autoSendOpen).setOnClickListener {
            try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } catch (_: Exception) {}
        }
        findViewById<View>(R.id.appInfo).setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$packageName")))
            } catch (_: Exception) {}
        }

        val proactive = findViewById<CheckBox>(R.id.proactive)
        val morning = findViewById<EditText>(R.id.morningTime)
        val evening = findViewById<EditText>(R.id.eveningTime)
        proactive.isChecked = prefs.proactive
        morning.setText(prefs.morningTime)
        evening.setText(prefs.eveningTime)
        findViewById<View>(R.id.saveProactive).setOnClickListener {
            prefs.proactive = proactive.isChecked
            prefs.morningTime = Scheduler.parseTime(morning.text.toString(), java.time.LocalTime.of(8, 30)).toString()
            prefs.eveningTime = Scheduler.parseTime(evening.text.toString(), java.time.LocalTime.of(21, 0)).toString()
            morning.setText(prefs.morningTime); evening.setText(prefs.eveningTime)
            Scheduler.scheduleAll(this)
            Toast.makeText(this, "انحفظ ✅", Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.clearMemory).setOnClickListener {
            Memory.clear(this); Journal.clear(this); refresh()
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun hint(t: String) = TextView(this).apply {
        text = t; textSize = 14f; setTextColor(getColor(R.color.text2)); setPadding(0, dp(4), 0, dp(4))
    }

    private fun row(text: String, onDelete: () -> Unit): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(4), 0, dp(4))
        addView(TextView(this@SettingsActivity).apply {
            this.text = text
            textSize = 15f
            setTextColor(getColor(R.color.text))
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        addView(TextView(this@SettingsActivity).apply {
            this.text = "✕"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.text2))
            setBackgroundResource(R.drawable.pill)
            setOnClickListener { onDelete(); refresh() }
        }, LinearLayout.LayoutParams(dp(36), dp(36)))
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refresh()
    }

    private fun refresh() {
        findViewById<TextView>(R.id.overlayStatus).text =
            if (Settings.canDrawOverlays(this)) "✅ يكدر ينفذ أوامرك وإنت برا التطبيق" else "⛔ الظهور فوق التطبيقات مطفي"
        findViewById<TextView>(R.id.autoSendStatus).text =
            if (AutoSend.enabled(this)) "✅ الإرسال التلقائي شغال" else "⛔ مطفي: الرسائل تنفتح جاهزة وإنت تضغط إرسال"
        val missing = perms.filter { !Util.has(this, it) }
        findViewById<TextView>(R.id.permStatus).text =
            if (missing.isEmpty()) "✅ كل الصلاحيات ممنوحة"
            else "ناقص ${missing.size} صلاحيات (المايك، الأسماء، الاتصال، التقويم، الرسائل، الإشعارات)"

        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val notes = Notes.all(this).reversed()
        findViewById<TextView>(R.id.notes).text =
            if (notes.isEmpty()) "ماكو ملاحظات بعد. كول للمساعد: سجل ملاحظة…"
            else notes.joinToString("\n\n") { "• ${it.text}\n   ${fmt.format(Date(it.time))}" }

        val memBox = findViewById<LinearLayout>(R.id.memoryList)
        memBox.removeAllViews()
        val facts = Memory.all(this).reversed()
        if (facts.isEmpty()) memBox.addView(hint("بعده ما يعرف شي عنك. احجيله عن شغلك وأوقاتك وهو يحفظ."))
        for (f in facts) memBox.addView(row("• ${f.text}") { Memory.remove(this, f.id) })

        val fBox = findViewById<LinearLayout>(R.id.followups)
        fBox.removeAllViews()
        val ups = Followups.all(this)
        if (ups.isEmpty()) fBox.addView(hint("ماكو متابعات مجدولة هسه."))
        for (u in ups) fBox.addView(row("⏰ ${fmt.format(Date(u.time))}\n${u.topic}") {
            Followups.remove(this, u.id); Scheduler.cancelFollowup(this, u.id)
        })

        val box = findViewById<LinearLayout>(R.id.recordings)
        box.removeAllViews()
        val dir = getExternalFilesDir(Environment.DIRECTORY_MUSIC)
        val files = dir?.listFiles()?.filter { it.name.endsWith(".m4a") }?.sortedByDescending { it.lastModified() } ?: emptyList()
        if (files.isEmpty()) box.addView(hint("ماكو تسجيلات بعد. كول للمساعد: سجل رسالة صوتية"))
        for (f in files.take(30)) {
            box.addView(TextView(this).apply {
                text = "▶   " + f.name.removePrefix("voice_").removeSuffix(".m4a")
                textSize = 15f
                setTextColor(getColor(R.color.text))
                setBackgroundResource(R.drawable.pill)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                setOnClickListener { openRecording(f) }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            })
        }
    }

    private fun openRecording(f: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "audio/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val share = Intent(Intent.ACTION_SEND).setType("audio/mp4").putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val chooser = Intent.createChooser(view, "تشغيل أو مشاركة").putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(share))
        startActivity(chooser)
    }
}

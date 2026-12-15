package com.mahdi.mosaed

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.os.Environment
import android.provider.Settings
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var prefs: Prefs

    private val perms: Array<String> = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        add(Manifest.permission.READ_CONTACTS)
        add(Manifest.permission.CALL_PHONE)
        add(Manifest.permission.READ_CALENDAR)
        add(Manifest.permission.WRITE_CALENDAR)
        add(Manifest.permission.SEND_SMS)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }.toTypedArray()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)

        val apiKey = findViewById<EditText>(R.id.apiKey)
        val model = findViewById<EditText>(R.id.model)
        val cc = findViewById<EditText>(R.id.countryCode)
        val speak = findViewById<CheckBox>(R.id.speak)
        val autoListen = findViewById<CheckBox>(R.id.autoListen)

        apiKey.setText(prefs.apiKey)
        model.setText(prefs.model)
        cc.setText(prefs.countryCode)
        speak.isChecked = prefs.speak
        autoListen.isChecked = prefs.autoListen

        findViewById<Button>(R.id.save).setOnClickListener {
            prefs.apiKey = apiKey.text.toString()
            prefs.model = model.text.toString()
            prefs.countryCode = cc.text.toString()
            prefs.speak = speak.isChecked
            prefs.autoListen = autoListen.isChecked
            Toast.makeText(this, "انحفظ ✅", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.perms).setOnClickListener { requestPermissions(perms, 10) }
        findViewById<Button>(R.id.defaultAssist).setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        }
        findViewById<Button>(R.id.tryIt).setOnClickListener {
            if (apiKey.text.isNotBlank()) prefs.apiKey = apiKey.text.toString()
            startActivity(Intent(this, AssistActivity::class.java))
        }
        findViewById<Button>(R.id.clearNotes).setOnClickListener {
            Notes.clear(this); refresh()
        }

        val proactive = findViewById<CheckBox>(R.id.proactive)
        val morning = findViewById<EditText>(R.id.morningTime)
        val evening = findViewById<EditText>(R.id.eveningTime)
        proactive.isChecked = prefs.proactive
        morning.setText(prefs.morningTime)
        evening.setText(prefs.eveningTime)
        findViewById<Button>(R.id.saveProactive).setOnClickListener {
            prefs.proactive = proactive.isChecked
            prefs.morningTime = Scheduler.parseTime(morning.text.toString(), java.time.LocalTime.of(8, 30)).toString()
            prefs.eveningTime = Scheduler.parseTime(evening.text.toString(), java.time.LocalTime.of(21, 0)).toString()
            morning.setText(prefs.morningTime); evening.setText(prefs.eveningTime)
            Scheduler.scheduleAll(this)
            Toast.makeText(this, "انحفظ ✅", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.clearMemory).setOnClickListener {
            Memory.clear(this); Journal.clear(this); refresh()
        }
        Scheduler.scheduleAll(this)
    }

    private fun row(text: String, onDelete: () -> Unit): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(TextView(this@MainActivity).apply {
            this.text = text
            textSize = 15f
            setTextColor(getColor(R.color.text))
            setPadding(0, 8, 0, 8)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        addView(Button(this@MainActivity).apply {
            this.text = "✕"
            setOnClickListener { onDelete(); refresh() }
        })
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
        val missing = perms.filter { !Util.has(this, it) }
        findViewById<TextView>(R.id.permStatus).text =
            if (missing.isEmpty()) "✅ كل الصلاحيات ممنوحة"
            else "ناقص ${missing.size} صلاحيات (المايك، الأسماء، الاتصال، التقويم، الرسائل)"

        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val notes = Notes.all(this).reversed()
        findViewById<TextView>(R.id.notes).text =
            if (notes.isEmpty()) "ماكو ملاحظات بعد. كول للمساعد: سجل ملاحظة…"
            else notes.joinToString("\n\n") { "• ${it.text}\n   ${fmt.format(Date(it.time))}" }

        val memBox = findViewById<LinearLayout>(R.id.memoryList)
        memBox.removeAllViews()
        val facts = Memory.all(this).reversed()
        if (facts.isEmpty()) memBox.addView(TextView(this).apply { text = "بعده ما يعرف شي عنك. احجيله عن شغلك وأوقاتك وهو يحفظ." })
        for (f in facts) memBox.addView(row("• ${f.text}") { Memory.remove(this, f.id) })

        val fBox = findViewById<LinearLayout>(R.id.followups)
        fBox.removeAllViews()
        val ups = Followups.all(this)
        if (ups.isEmpty()) fBox.addView(TextView(this).apply { text = "ماكو متابعات مجدولة هسه." })
        for (u in ups) fBox.addView(row("⏰ ${fmt.format(Date(u.time))}\n${u.topic}") {
            Followups.remove(this, u.id); Scheduler.cancelFollowup(this, u.id)
        })

        val box = findViewById<LinearLayout>(R.id.recordings)
        box.removeAllViews()
        val dir = getExternalFilesDir(Environment.DIRECTORY_MUSIC)
        val files = dir?.listFiles()?.filter { it.name.endsWith(".m4a") }?.sortedByDescending { it.lastModified() } ?: emptyList()
        if (files.isEmpty()) {
            box.addView(TextView(this).apply { text = "ماكو تسجيلات بعد. كول للمساعد: سجل رسالة صوتية" })
        }
        for (f in files.take(30)) {
            box.addView(Button(this).apply {
                text = "▶  " + f.name.removePrefix("voice_").removeSuffix(".m4a")
                isAllCaps = false
                setOnClickListener { openRecording(f) }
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

package com.mahdi.mosaed

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

class AssistActivity : Activity() {

    companion object {
        const val EXTRA_PROACTIVE = "proactive_message"
    }

    private lateinit var prefs: Prefs
    private lateinit var messages: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var status: TextView
    private lateinit var input: EditText
    private lateinit var micBtn: ImageButton
    private lateinit var langBtn: TextView
    private lateinit var recordPanel: View
    private lateinit var recordText: TextView
    private lateinit var recordStop: Button
    private lateinit var recordShare: Button

    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val history = JSONArray()
    private var busy = false
    private var listening = false
    private var afterSpeech: (() -> Unit)? = null
    private var destroyed = false
    private var lastUserText = ""

    private var recorder: MediaRecorder? = null
    private var recordFile: File? = null
    var pendingRecord = false
    var pendingRecordTarget: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_assist)
        prefs = Prefs(this)

        messages = findViewById(R.id.messages)
        scroll = findViewById(R.id.scroll)
        status = findViewById(R.id.status)
        input = findViewById(R.id.input)
        micBtn = findViewById(R.id.btnMic)
        langBtn = findViewById(R.id.btnLang)
        recordPanel = findViewById(R.id.recordPanel)
        recordText = findViewById(R.id.recordText)
        recordStop = findViewById(R.id.recordStop)
        recordShare = findViewById(R.id.recordShare)

        findViewById<View>(R.id.root).setOnClickListener { finish() }
        findViewById<View>(R.id.btnClose).setOnClickListener { finish() }
        findViewById<View>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java)); finish()
        }
        val send = findViewById<ImageButton>(R.id.btnSend)
        send.setOnClickListener {
            val t = input.text.toString().trim()
            if (t.isNotEmpty() && !busy) { input.setText(""); handleUserText(t) }
        }
        input.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_SEND) { send.performClick(); true } else false
        }
        micBtn.setOnClickListener { if (listening) stopListening() else startListening() }
        langBtn.setOnClickListener {
            prefs.language = if (prefs.language.startsWith("ar")) "en-US" else "ar-IQ"
            updateLang()
            if (listening) { stopListening(); startListening() }
        }
        recordStop.setOnClickListener { stopRecording() }
        recordShare.setOnClickListener { shareRecording(null) }

        updateLang()
        updateMic()
        limitScrollHeight()

        tts = TextToSpeech(this) { st ->
            if (st == TextToSpeech.SUCCESS) {
                ttsReady = true
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) { main.post { runAfterSpeech() } }
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String?) { main.post { runAfterSpeech() } }
                })
            }
        }

        if (prefs.apiKey.isBlank()) {
            addBubble("ما محطوط مفتاح Gemini API بعد. اضغط ⚙ فوق وحطه.\nNo Gemini API key yet — tap ⚙ to add it.", false)
            return
        }
        seedHistory()
        Scheduler.scheduleAll(this)
        val proactive = intent?.getStringExtra(EXTRA_PROACTIVE)
        if (proactive != null) {
            showProactive(proactive)
        } else {
            addBubble(if (prefs.language.startsWith("ar")) "هلا! شتريد أسويلك؟" else "Hi! How can I help?", false)
            if (prefs.autoListen) startListening() else setStatus("اضغط المايك واحجي")
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        val proactive = intent?.getStringExtra(EXTRA_PROACTIVE)
        if (proactive != null && !busy && prefs.apiKey.isNotBlank()) { showProactive(proactive); return }
        if (!busy && !listening && recorder == null && prefs.apiKey.isNotBlank()) startListening()
    }

    /** Opened from a check-in notification: show it, say it, then listen for the answer. */
    private fun showProactive(text: String) {
        val lastText = if (history.length() > 0) history.getJSONObject(history.length() - 1)
            .optJSONArray("parts")?.let { p -> p.optJSONObject(p.length() - 1)?.optString("text") } else null
        if (lastText != text) appendText("model", text)
        addBubble(text, false)
        speakThen(text) { startListening() }
    }

    /** Adds a text turn, merging with the previous turn if it has the same role. */
    private fun appendText(role: String, text: String) {
        if (history.length() == 0 && role == "model") {
            history.put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", "مرحبا"))))
        }
        val last = if (history.length() > 0) history.getJSONObject(history.length() - 1) else null
        if (last != null && last.optString("role") == role && last.optJSONArray("parts")?.optJSONObject(0)?.has("text") == true) {
            last.getJSONArray("parts").put(JSONObject().put("text", text))
        } else {
            history.put(JSONObject().put("role", role).put("parts", JSONArray().put(JSONObject().put("text", text))))
        }
    }

    /** Loads the last exchanges so the conversation continues where it stopped. */
    private fun seedHistory() {
        val recent = Journal.recent(this, 10)
        val cutoff = System.currentTimeMillis() - 12 * 3_600_000L
        for (e in recent) if (e.time >= cutoff) appendText(if (e.role == "user") "user" else "model", e.text)
        // history must end with the model so the next user turn alternates correctly
        if (history.length() > 0 && history.getJSONObject(history.length() - 1).optString("role") == "user") {
            appendText("model", "تمام.")
        }
    }

    override fun onDestroy() {
        destroyed = true
        recognizer?.destroy()
        tts?.stop(); tts?.shutdown()
        try { recorder?.stop() } catch (_: Exception) {}
        recorder?.release()
        executor.shutdownNow()
        super.onDestroy()
    }

    // ---------------- UI helpers ----------------

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun limitScrollHeight() {
        val max = (resources.displayMetrics.heightPixels * 0.5).toInt()
        scroll.viewTreeObserver.addOnGlobalLayoutListener {
            if (scroll.height > max) {
                scroll.layoutParams = scroll.layoutParams.apply { height = max }
            }
        }
    }

    private fun setStatus(s: String) { status.text = s; status.visibility = if (s.isEmpty()) View.GONE else View.VISIBLE }

    private fun updateLang() {
        langBtn.text = if (prefs.language.startsWith("ar")) "عربي" else "English"
    }

    private fun updateMic() {
        val c = if (listening) getColor(R.color.listening) else getColor(R.color.primary)
        micBtn.backgroundTintList = ColorStateList.valueOf(c)
        micBtn.alpha = if (busy) 0.5f else 1f
    }

    private fun addBubble(text: String, user: Boolean) {
        val tv = TextView(this).apply {
            this.text = text
            textSize = 16f
            setTextIsSelectable(true)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setBackgroundResource(if (user) R.drawable.bubble_user else R.drawable.bubble_bot)
            setTextColor(if (user) Color.WHITE else getColor(R.color.text))
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
        }
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(4); bottomMargin = dp(4)
            gravity = if (user) Gravity.START else Gravity.END
            if (user) marginEnd = dp(40) else marginStart = dp(40)
        }
        messages.addView(tv, lp)
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    // ---------------- speech in ----------------

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            setStatus(if (prefs.language.startsWith("ar")) "أسمعك… احجي" else "Listening…")
        }
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {
            val s = 1f + (rmsdB.coerceIn(0f, 10f) / 40f)
            micBtn.scaleX = s; micBtn.scaleY = s
        }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() { micBtn.scaleX = 1f; micBtn.scaleY = 1f }
        override fun onError(error: Int) {
            listening = false; updateMic(); micBtn.scaleX = 1f; micBtn.scaleY = 1f
            setStatus(when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "ما سمعت شي. اضغط المايك وحاول مرة ثانية"
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "مشكلة بالإنترنت"
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "لازم تسمح بالمايكروفون"
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "المايك مشغول، حاول مرة ثانية"
                else -> "صار خطأ بالسماع ($error)، اضغط المايك مرة ثانية"
            })
        }
        override fun onResults(results: Bundle?) {
            listening = false; updateMic()
            val t = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (!t.isNullOrBlank()) handleUserText(t) else setStatus("ما سمعت شي")
        }
        override fun onPartialResults(partialResults: Bundle?) {
            val t = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (!t.isNullOrBlank()) setStatus(t)
        }
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun startListening() {
        if (busy || destroyed) return
        if (!Util.has(this, Manifest.permission.RECORD_AUDIO)) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1); return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            setStatus("التعرف على الصوت مو متوفر بالتلفون، اكتب طلبك"); return
        }
        tts?.stop(); afterSpeech = null
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).also { it.setRecognitionListener(listener) }
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, prefs.language)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, prefs.language)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        }
        listening = true; updateMic()
        recognizer?.startListening(i)
    }

    private fun stopListening() {
        recognizer?.stopListening()
        listening = false; updateMic()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1 && Util.has(this, Manifest.permission.RECORD_AUDIO)) startListening()
        else if (requestCode == 1) setStatus("بدون المايك تكدر تكتب طلبك")
        if (requestCode == 2 && Util.has(this, Manifest.permission.RECORD_AUDIO)) startRecording()
    }

    // ---------------- speech out ----------------

    private fun speakThen(text: String, then: () -> Unit) {
        val clean = text.replace(Regex("[*#`_>]"), "").trim()
        if (!prefs.speak || !ttsReady || clean.isEmpty()) { then(); return }
        afterSpeech = then
        val loc = if (Util.hasArabic(clean)) Locale("ar") else Locale.US
        tts?.setLanguage(loc)
        tts?.speak(clean.take(3900), TextToSpeech.QUEUE_FLUSH, null, "reply")
        // safety net in case the engine never reports completion
        main.postDelayed({ if (afterSpeech === then) runAfterSpeech() }, 4000L + clean.length * 110L)
    }

    private fun runAfterSpeech() {
        val f = afterSpeech
        afterSpeech = null
        f?.invoke()
    }

    // ---------------- brain ----------------

    private fun systemPrompt(): String {
        val now = ZonedDateTime.now()
        val ar = now.format(DateTimeFormatter.ofPattern("EEEE d MMMM yyyy، HH:mm", Locale("ar")))
        val iso = now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm (EEEE)", Locale.US))
        return """
You are "مساعدي" (Mosaed), a smart voice assistant on the user's Samsung Android phone. The user is Iraqi.

LANGUAGE: Reply in the same language the user used. If they speak Arabic, reply in natural Iraqi Arabic dialect. If they speak English, reply in English. If mixed, prefer Arabic.

TWO JOBS:
1) Phone actions: use the tools to call people, open apps, set alarms/timers, add calendar events and reminders, save notes, record voice messages, send WhatsApp messages, SMS and Gmail emails, search the web and navigate. Never invent phone numbers or contacts; pass names exactly as the user said them. If a tool says the contact is ambiguous or not found, ask the user a short question. For SMS (sent directly), if the message text is not clear, ask before sending. When a tool says the user must press send, tell them briefly.
2) General AI assistant: answer ANY question directly and helpfully — projects, ideas, business, studies, engineering, medical devices, programming, writing, translation, advice. Give clear, useful answers; for big questions give a well-organised answer with the key points. Do not use tools for normal questions.

3) Personal companion with MEMORY (like a human personal assistant): you know the user's life, work, schedule and goals from the memory below.
 - Whenever the user shares something lasting (their job, work hours, projects, people, plans, preferences, goals, routines), call `remember` on your own without asking — short self-contained facts. Update by forgetting the old fact if it changed.
 - When the user mentions a future event (interview, meeting, exam, appointment, travel, deadline), add it to the calendar if useful AND call `schedule_followup` to check in afterwards ("شلون صارت المقابلة؟"), or before it to remind them.
 - Be curious and caring like a real assistant: when it fits, ask one short question to learn more about their day, work or plans. Use what you know to personalise answers. Never mention "memory" mechanics; just know things.
 - If asked "what do you know about me", summarise the memory.

WHAT YOU KNOW ABOUT THE USER (long-term memory):
${Memory.asPrompt(this)}

CALENDAR (today + next 2 days):
${CalendarReader.asPrompt(this, 3)}

YOUR SCHEDULED FOLLOW-UPS:
${Followups.asPrompt(this)}

STYLE: Replies are read aloud, so after an action reply in one short sentence. Avoid markdown symbols (no **, no #). Use plain text with simple numbered lines when listing.

TIME: Now is $iso  ($ar). Time zone: ${now.zone.id}. Resolve words like "باچر/بكرة/tomorrow", "عصراً", "بعد ساعة" from this. Use 24-hour times for tools.
""".trimIndent()
    }

    private fun <T> onMain(block: () -> T): T {
        val latch = CountDownLatch(1)
        var result: T? = null
        var error: Throwable? = null
        main.post {
            try { result = block() } catch (t: Throwable) { error = t } finally { latch.countDown() }
        }
        latch.await()
        error?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private fun handleUserText(text: String) {
        if (busy) return
        if (listening) stopListening()
        busy = true; updateMic()
        addBubble(text, true)
        setStatus(if (Util.hasArabic(text)) "دا أفكر…" else "Thinking…")
        appendText("user", text)
        lastUserText = text
        val client = GeminiClient(prefs.apiKey, prefs.model)
        val tools = ToolExecutor(this)
        val sys = systemPrompt()

        executor.execute {
            try {
                var answer: String? = null
                var rounds = 0
                while (answer == null && rounds < 6) {
                    rounds++
                    val resp = client.generate(sys, history, ToolExecutor.DECLARATIONS)
                    val cand = resp.optJSONArray("candidates")?.optJSONObject(0)
                    val content = cand?.optJSONObject("content")
                    if (content == null) {
                        answer = "ما وصلني رد، حاول مرة ثانية."
                        break
                    }
                    if (!content.has("role")) content.put("role", "model")
                    if (!content.has("parts")) content.put("parts", JSONArray())
                    history.put(content)

                    val parts = content.getJSONArray("parts")
                    val calls = mutableListOf<JSONObject>()
                    val sb = StringBuilder()
                    for (i in 0 until parts.length()) {
                        val p = parts.getJSONObject(i)
                        if (p.has("functionCall")) calls.add(p.getJSONObject("functionCall"))
                        else if (p.has("text") && !p.optBoolean("thought", false)) sb.append(p.getString("text"))
                    }
                    if (calls.isEmpty()) {
                        answer = sb.toString().trim()
                        break
                    }
                    val respParts = JSONArray()
                    for (c in calls) {
                        val name = c.optString("name")
                        val args = c.optJSONObject("args") ?: JSONObject()
                        main.post { setStatus("⚙ $name") }
                        val result = onMain { tools.execute(name, args) }
                        val fr = JSONObject().put("name", name).put("response", result)
                        if (c.has("id")) fr.put("id", c.getString("id"))
                        respParts.put(JSONObject().put("functionResponse", fr))
                    }
                    history.put(JSONObject().put("role", "user").put("parts", respParts))
                }
                val finalText = answer ?: "تم."
                main.post { finishReply(finalText, tools) }
            } catch (e: GeminiException) {
                val msg = when (e.code) {
                    400, 401, 403 -> if ((e.message ?: "").contains("API key", true))
                        "مفتاح Gemini API غلط. افتح الإعدادات ⚙ وتأكد منه." else "خطأ من Gemini: ${e.message}"
                    404 -> "اسم الموديل غلط (${prefs.model}). غيره من الإعدادات ⚙."
                    429 -> "خلص الحد المجاني هسه، انتظر دقيقة وحاول."
                    else -> "خطأ من Gemini (${e.code}): ${e.message}"
                }
                rollbackTurn()
                main.post { failReply(msg) }
            } catch (e: Exception) {
                rollbackTurn()
                val msg = if (e is java.io.IOException)
                    "انقطع الاتصال بالإنترنت، تأكد من النت وحاول مرة ثانية."
                else "صار خطأ: ${e.message}"
                main.post { failReply(msg) }
            }
        }
    }

    /** Remove the unanswered turn so the history stays valid for the next request. */
    private fun rollbackTurn() {
        while (history.length() > 0) {
            val last = history.getJSONObject(history.length() - 1)
            history.remove(history.length() - 1)
            val parts = last.optJSONArray("parts")
            val isUserText = last.optString("role") == "user" && parts != null &&
                parts.length() > 0 && parts.getJSONObject(0).has("text")
            if (isUserText) break
        }
    }

    private fun failReply(msg: String) {
        if (destroyed) return
        busy = false; updateMic(); setStatus("")
        addBubble(msg, false)
        speakThen(msg) {}
    }

    private fun finishReply(text: String, tools: ToolExecutor) {
        if (destroyed) return
        busy = false; updateMic()
        val shown = text.ifBlank { "تم." }
        addBubble(shown.replace("**", ""), false)
        if (lastUserText.isNotBlank()) Journal.add(this, "user", lastUserText)
        Journal.add(this, "model", shown)
        lastUserText = ""
        setStatus("")
        val launches = tools.deferred.toList()
        tools.deferred.clear()
        speakThen(shown) {
            if (pendingRecord) {
                pendingRecord = false
                startRecording()
                return@speakThen
            }
            if (launches.isNotEmpty()) {
                launches.forEach { safeStart(it) }
                finish()
                return@speakThen
            }
            val t = shown.trim()
            if (t.endsWith("؟") || t.endsWith("?")) startListening()
            else setStatus(if (Util.hasArabic(t)) "اضغط المايك حتى تطلب شي ثاني" else "Tap the mic to ask again")
        }
    }

    private fun safeStart(i: Intent) {
        try {
            startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "ما لكيت تطبيق يفتح هذا", Toast.LENGTH_LONG).show()
        } catch (e: SecurityException) {
            Toast.makeText(this, "ناقصة صلاحية: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    // ---------------- voice recording ----------------

    private fun startRecording() {
        if (!Util.has(this, Manifest.permission.RECORD_AUDIO)) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2); return
        }
        try {
            val dir = getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: filesDir
            dir.mkdirs()
            val f = File(dir, "voice_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".m4a")
            val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioEncodingBitRate(96000)
            r.setAudioSamplingRate(44100)
            r.setOutputFile(f.absolutePath)
            r.prepare()
            r.start()
            recorder = r
            recordFile = f
            recordPanel.visibility = View.VISIBLE
            recordText.text = "🔴 جاري التسجيل… احجي"
            recordStop.visibility = View.VISIBLE
            recordShare.visibility = View.GONE
            setStatus("")
        } catch (e: Exception) {
            addBubble("ما كدرت أبدي التسجيل: ${e.message}", false)
        }
    }

    private fun stopRecording() {
        val r = recorder ?: return
        try { r.stop() } catch (_: Exception) {}
        r.release()
        recorder = null
        recordText.text = "✅ انحفظ التسجيل"
        recordStop.visibility = View.GONE
        recordShare.visibility = View.VISIBLE
        val target = pendingRecordTarget
        pendingRecordTarget = null
        if (target != null) shareRecording(target)
    }

    private fun shareRecording(target: String?) {
        val f = recordFile ?: return
        val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
        val i = Intent(Intent.ACTION_SEND)
            .setType("audio/mp4")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            if (target != null) {
                Util.whatsappPackage(this)?.let { i.setPackage(it) }
                i.putExtra("jid", "$target@s.whatsapp.net")
                startActivity(i)
                finish()
            } else {
                startActivity(Intent.createChooser(i, "مشاركة التسجيل"))
            }
        } catch (e: Exception) {
            startActivity(Intent.createChooser(i.setPackage(null), "مشاركة التسجيل"))
        }
    }
}

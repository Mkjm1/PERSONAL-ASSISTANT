package com.mahdi.mosaed

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.LinearGradient
import android.graphics.Shader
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
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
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

/**
 * The chat engine shared by the full chat screen (MainActivity) and the
 * side-key pop-up (AssistActivity).
 */
abstract class ChatBase : Activity() {

    companion object {
        const val EXTRA_PROACTIVE = "proactive_message"
    }

    abstract val layoutId: Int
    /** true = side-key bottom sheet, false = full chat screen */
    abstract val isSheet: Boolean

    protected lateinit var prefs: Prefs
    private lateinit var messages: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var status: TextView
    private lateinit var input: EditText
    private lateinit var micBtn: ImageButton
    private lateinit var sendBtn: ImageButton
    private var langBtn: TextView? = null
    private var welcome: View? = null
    private lateinit var recordPanel: View
    private lateinit var recordText: TextView
    private lateinit var recordStop: View
    private lateinit var recordShare: View

    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var history = JSONArray()
    private var busy = false
    private var listening = false
    private var afterSpeech: (() -> Unit)? = null
    private var destroyed = false
    private var lastUserText = ""
    private var voiceTurn = false
    private var typingRow: View? = null
    private var typingAnim: ObjectAnimator? = null

    private var recorder: MediaRecorder? = null
    private var recordFile: File? = null
    var pendingRecord = false
    var pendingRecordTarget: String? = null

    // =============================== lifecycle ===============================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(layoutId)
        if (!isSheet) Util.styleBars(this)
        prefs = Prefs(this)

        messages = findViewById(R.id.messages)
        scroll = findViewById(R.id.scroll)
        status = findViewById(R.id.status)
        input = findViewById(R.id.input)
        micBtn = findViewById(R.id.btnMic)
        sendBtn = findViewById(R.id.btnSend)
        langBtn = findViewById(R.id.btnLang)
        welcome = findViewById(R.id.welcome)
        recordPanel = findViewById(R.id.recordPanel)
        recordText = findViewById(R.id.recordText)
        recordStop = findViewById(R.id.recordStop)
        recordShare = findViewById(R.id.recordShare)

        if (isSheet) {
            findViewById<View>(R.id.root).setOnClickListener { finish() }
            findViewById<View>(R.id.btnClose)?.setOnClickListener { finish() }
            limitScrollHeight()
        }
        findViewById<View>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
            if (isSheet) finish()
        }
        findViewById<View>(R.id.btnNewChat)?.setOnClickListener { newChat() }

        sendBtn.setOnClickListener { sendTyped() }
        input.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_SEND) { sendTyped(); true } else false
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                sendBtn.visibility = if (!listening && !s.isNullOrBlank()) View.VISIBLE else View.GONE
            }
        })
        micBtn.setOnClickListener { if (listening) stopListening() else startListening() }
        langBtn?.setOnClickListener {
            prefs.language = if (prefs.language.startsWith("ar")) "en-US" else "ar-IQ"
            updateLang()
            if (listening) { stopListening(); startListening() }
        }
        recordStop.setOnClickListener { stopRecording() }
        recordShare.setOnClickListener { shareRecording(null) }

        updateLang()
        updateMic()
        setupWelcome()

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

        seedHistory()
        Scheduler.scheduleAll(this)

        if (prefs.apiKey.isBlank()) {
            addBot("أهلاً بيك! 👋\nحتى أشتغل أحتاج مفتاح Gemini API (مجاني). اضغط ⚙ فوق وحطه، وبعدها احجي وياي.")
            return
        }
        handleIntent(intent, true)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (prefs.apiKey.isNotBlank()) handleIntent(intent, false)
    }

    override fun onResume() {
        super.onResume()
        updateGreeting()
    }

    private fun handleIntent(i: Intent?, first: Boolean) {
        val p = i?.getStringExtra(EXTRA_PROACTIVE)
        if (p != null) {
            i?.removeExtra(EXTRA_PROACTIVE)
            if (!busy) showProactive(p)
            return
        }
        if (isSheet) {
            if (messages.childCount == 0) addBot(hello())
            if ((!first || prefs.autoListen) && !busy && !listening && recorder == null) startListening()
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

    // =============================== UI ===============================

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun c(id: Int) = getColor(id)

    private fun hello(): String {
        val n = prefs.userName
        return if (prefs.language.startsWith("ar")) (if (n.isNotBlank()) "هلا $n! شتريد أسويلك؟" else "هلا! شتريد أسويلك؟")
        else (if (n.isNotBlank()) "Hi $n! How can I help?" else "Hi! How can I help?")
    }

    private fun limitScrollHeight() {
        val max = (resources.displayMetrics.heightPixels * 0.55).toInt()
        scroll.viewTreeObserver.addOnGlobalLayoutListener {
            if (scroll.height > max) scroll.layoutParams = scroll.layoutParams.apply { height = max }
        }
    }

    private fun updateGreeting() {
        val g = findViewById<TextView>(R.id.greeting) ?: return
        val n = prefs.userName
        g.text = if (n.isNotBlank()) "مرحبا $n" else "مرحبا"
        g.post {
            val w = g.paint.measureText(g.text.toString()).coerceAtLeast(1f)
            g.paint.shader = LinearGradient(0f, 0f, w, 0f,
                intArrayOf(c(R.color.grad1), c(R.color.grad2), c(R.color.grad3)), null, Shader.TileMode.CLAMP)
            g.invalidate()
        }
    }

    private data class Suggestion(val icon: String, val title: String, val text: String, val send: Boolean)

    private fun setupWelcome() {
        val chips = findViewById<LinearLayout>(R.id.chips) ?: return
        updateGreeting()
        val list = listOf(
            Suggestion("💡", "أفكار لمشروع", "عطيني ٥ أفكار مشاريع صغيرة ناجحة بالعراق برأس مال قليل", true),
            Suggestion("⏰", "صحيني الصبح", "صحيني باچر الساعة ٧ الصبح", false),
            Suggestion("📅", "سجل موعد وذكرني", "سجل لي موعد باچر الساعة ٥ العصر وذكرني قبلها بنص ساعة", false),
            Suggestion("🧠", "شنو تعرف عني؟", "شنو تعرف عني لحد هسه؟", true),
        )
        for (s in list) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.chip_bg)
                setPadding(dp(16), dp(14), dp(16), dp(14))
                isClickable = true
                foreground = getDrawable(android.R.drawable.list_selector_background)
                addView(TextView(context).apply { text = s.icon; textSize = 20f },
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(12) })
                addView(TextView(context).apply {
                    text = s.title; textSize = 15f; setTextColor(c(R.color.text))
                })
                setOnClickListener {
                    if (s.send) handleUserText(s.text, false)
                    else { input.setText(s.text); input.setSelection(s.text.length); showKeyboard() }
                }
            }
            chips.addView(card, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            })
        }
    }

    private fun showKeyboard() {
        input.requestFocus()
        getSystemService(InputMethodManager::class.java)?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(input.windowToken, 0)
    }

    private fun refreshWelcome() {
        welcome?.visibility = if (messages.childCount == 0) View.VISIBLE else View.GONE
    }

    private fun setStatus(s: String) {
        status.text = s
        status.visibility = if (s.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun updateLang() {
        langBtn?.text = if (prefs.language.startsWith("ar")) "عربي" else "EN"
        input.hint = if (prefs.language.startsWith("ar")) "اسأل مساعدي…" else "Ask Mosaed…"
    }

    private fun updateMic() {
        micBtn.backgroundTintList = ColorStateList.valueOf(c(if (listening) R.color.listening else R.color.primary))
        micBtn.alpha = if (busy) 0.45f else 1f
        sendBtn.visibility = if (!listening && input.text.isNotBlank()) View.VISIBLE else View.GONE
    }

    private fun scrollDown() = scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }

    private fun fadeIn(v: View) {
        v.alpha = 0f; v.translationY = dp(8).toFloat()
        v.animate().alpha(1f).translationY(0f).setDuration(220).start()
    }

    private fun addUser(text: String, animate: Boolean = true) {
        val tv = TextView(this).apply {
            this.text = text
            textSize = 16f
            setTextColor(c(R.color.text))
            setBackgroundResource(R.drawable.bubble_user)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            maxWidth = (resources.displayMetrics.widthPixels * 0.78).toInt()
            setTextIsSelectable(true)
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
        }
        messages.addView(tv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.END
            topMargin = dp(14); bottomMargin = dp(4)
        })
        if (animate) fadeIn(tv)
        refreshWelcome(); scrollDown()
    }

    private fun botRow(content: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(ImageView(context).apply { setImageResource(R.drawable.ic_spark) },
            LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(10); topMargin = dp(2) })
        addView(content, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    }

    private fun addBot(text: String, animate: Boolean = true) {
        val tv = TextView(this).apply {
            this.text = Md.render(text)
            textSize = 16f
            setTextColor(c(R.color.text))
            setLineSpacing(dp(4).toFloat(), 1f)
            setTextIsSelectable(true)
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
            setOnLongClickListener {
                getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("مساعدي", Md.plain(text)))
                Toast.makeText(context, "انتسخ ✅", Toast.LENGTH_SHORT).show()
                true
            }
        }
        val row = botRow(tv)
        messages.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12); bottomMargin = dp(4)
        })
        if (animate) fadeIn(row)
        refreshWelcome(); scrollDown()
    }

    private fun showTyping() {
        hideTyping()
        val dots = TextView(this).apply {
            text = "●  ●  ●"
            textSize = 12f
            setTextColor(c(R.color.primary))
            setPadding(0, dp(4), 0, dp(4))
        }
        val row = botRow(dots)
        messages.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
        })
        typingRow = row
        typingAnim = ObjectAnimator.ofFloat(dots, "alpha", 0.2f, 1f).apply {
            duration = 550; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE; start()
        }
        refreshWelcome(); scrollDown()
    }

    private fun hideTyping() {
        typingAnim?.cancel(); typingAnim = null
        typingRow?.let { messages.removeView(it) }
        typingRow = null
    }

    private fun newChat() {
        if (busy) return
        tts?.stop(); afterSpeech = null
        if (listening) stopListening()
        prefs.chatStart = System.currentTimeMillis()
        history = JSONArray()
        messages.removeAllViews()
        input.setText("")
        setStatus("")
        refreshWelcome()
    }

    private fun sendTyped() {
        val t = input.text.toString().trim()
        if (t.isEmpty() || busy) return
        input.setText("")
        hideKeyboard()
        handleUserText(t, false)
    }

    // =============================== speech in ===============================

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            setStatus(if (prefs.language.startsWith("ar")) "🎙 أسمعك… احجي" else "🎙 Listening…")
        }
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {
            val s = 1f + (rmsdB.coerceIn(0f, 10f) / 35f)
            micBtn.scaleX = s; micBtn.scaleY = s
        }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() { micBtn.scaleX = 1f; micBtn.scaleY = 1f }
        override fun onError(error: Int) {
            listening = false; updateMic(); micBtn.scaleX = 1f; micBtn.scaleY = 1f
            setStatus(when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "ما سمعت شي، اضغط المايك وحاول مرة ثانية"
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "مشكلة بالإنترنت"
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "لازم تسمح بالمايكروفون"
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "المايك مشغول، حاول مرة ثانية"
                else -> "ما سمعت زين، اضغط المايك مرة ثانية"
            })
        }
        override fun onResults(results: Bundle?) {
            listening = false; updateMic()
            val t = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            input.setText("")
            if (!t.isNullOrBlank()) { setStatus(""); handleUserText(t, true) } else setStatus("ما سمعت شي")
        }
        override fun onPartialResults(partialResults: Bundle?) {
            val t = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (!t.isNullOrBlank()) { input.setText(t); input.setSelection(t.length) }
        }
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    protected fun startListening() {
        if (busy || destroyed) return
        if (!Util.has(this, Manifest.permission.RECORD_AUDIO)) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1); return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            setStatus("التعرف على الصوت مو متوفر بالتلفون، اكتب طلبك"); return
        }
        tts?.stop(); afterSpeech = null
        hideKeyboard()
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

    // =============================== speech out ===============================

    private fun speakThen(text: String, speak: Boolean, then: () -> Unit) {
        val clean = Md.plain(text).replace(Regex("[#_>•]"), "").trim()
        if (!speak || !prefs.speak || !ttsReady || clean.isEmpty()) { then(); return }
        afterSpeech = then
        tts?.setLanguage(if (Util.hasArabic(clean)) Locale("ar") else Locale.US)
        tts?.speak(clean.take(3900), TextToSpeech.QUEUE_FLUSH, null, "reply")
        main.postDelayed({ if (afterSpeech === then) runAfterSpeech() }, 4000L + clean.length * 110L)
    }

    private fun runAfterSpeech() {
        val f = afterSpeech
        afterSpeech = null
        f?.invoke()
    }

    // =============================== history ===============================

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

    /** Restores the current chat (since the last "new chat"). */
    private fun seedHistory() {
        val entries = Journal.recent(this, 40).filter { it.time >= prefs.chatStart }
        if (!isSheet) for (e in entries) {
            if (e.role == "user") addUser(e.text, false) else addBot(e.text, false)
        }
        for (e in entries.takeLast(12)) appendText(if (e.role == "user") "user" else "model", e.text)
        if (history.length() > 0 && history.getJSONObject(history.length() - 1).optString("role") == "user") {
            appendText("model", "تمام.")
        }
        refreshWelcome()
        if (!isSheet) scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    /** Opened from a check-in notification: show it, say it, then listen for the answer. */
    private fun showProactive(text: String) {
        val parts = if (history.length() > 0) history.getJSONObject(history.length() - 1).optJSONArray("parts") else null
        val lastText = parts?.optJSONObject(parts.length() - 1)?.optString("text")
        if (lastText != text) appendText("model", text)
        val shownAlready = !isSheet && Journal.recent(this, 1).firstOrNull()?.text == text &&
            Journal.recent(this, 1).first().time >= prefs.chatStart
        if (!shownAlready) addBot(text)
        speakThen(text, true) { startListening() }
    }

    // =============================== brain ===============================

    private fun systemPrompt(voice: Boolean): String {
        val now = ZonedDateTime.now()
        val ar = now.format(DateTimeFormatter.ofPattern("EEEE d MMMM yyyy، HH:mm", Locale("ar")))
        val iso = now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm (EEEE)", Locale.US))
        val name = prefs.userName
        val style = if (voice) "The user is SPEAKING and your reply is read aloud: keep it short and natural, no markdown symbols."
        else "The user is TYPING in a chat screen: you may use light markdown (**bold**, '- ' bullet lists, short headings) for longer answers. Keep action confirmations to one short sentence."
        return """
You are "مساعدي" (Mosaed), a smart personal AI assistant on the user's Samsung Android phone. The user is Iraqi.
${if (name.isNotBlank()) "The user's name is $name." else "You don't know the user's name yet: at a natural moment ask it once, then save it with remember(category='name')."}

LANGUAGE: Reply in the same language the user used. Arabic -> natural Iraqi Arabic dialect. English -> English. If mixed, prefer Arabic.

YOUR JOBS:
1) Phone actions: use the tools to call people, open apps, set alarms/timers, add calendar events and reminders, read the calendar, save notes, record voice messages, send WhatsApp messages, SMS and Gmail emails, search the web and navigate. Never invent phone numbers or contacts; pass names exactly as the user said them. If a tool says the contact is ambiguous or not found, ask a short question. For SMS (sent directly) ask before sending if the text is unclear. When a tool says the user must press send, tell them briefly.
2) General AI assistant: answer ANY question directly and helpfully — projects, ideas, business, studies, engineering, medical devices, programming, writing, translation, advice. Clear and useful; well organised for big questions. Don't use tools for normal questions.
3) Personal companion with MEMORY: you know the user's life, work, schedule and goals from the memory below.
 - Whenever the user shares something lasting (job, work hours, projects, people, plans, preferences, goals, routines), call `remember` on your own — short self-contained facts. If a fact changed, `forget` the old one.
 - When the user mentions a future event (interview, meeting, exam, appointment, travel, deadline), add it to the calendar if useful AND call `schedule_followup` to check in afterwards or remind them before.
 - Be curious and caring: when it fits, ask one short question to learn more about their day, work or plans. Personalise answers with what you know. Never talk about "memory" mechanics; just know things.
 - If asked what you know about them, summarise the memory warmly.

WHAT YOU KNOW ABOUT THE USER:
${Memory.asPrompt(this)}

CALENDAR (today + next 2 days):
${CalendarReader.asPrompt(this, 3)}

YOUR SCHEDULED FOLLOW-UPS:
${Followups.asPrompt(this)}

STYLE: $style

TIME: Now is $iso ($ar). Time zone: ${now.zone.id}. Resolve "باچر/بكرة/tomorrow", "عصراً", "بعد ساعة" from this. Use 24-hour times for tools.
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

    protected fun handleUserText(text: String, voice: Boolean) {
        if (busy) return
        if (prefs.apiKey.isBlank()) {
            addBot("حط مفتاح Gemini API من الإعدادات ⚙ أول.")
            return
        }
        if (listening) stopListening()
        busy = true; voiceTurn = voice; updateMic()
        tts?.stop(); afterSpeech = null
        addUser(text)
        showTyping()
        appendText("user", text)
        lastUserText = text
        val client = GeminiClient(prefs.apiKey, prefs.model)
        val tools = ToolExecutor(this)
        val sys = systemPrompt(voice || isSheet)

        executor.execute {
            try {
                var answer: String? = null
                var rounds = 0
                while (answer == null && rounds < 6) {
                    rounds++
                    val resp = client.generate(sys, history, ToolExecutor.DECLARATIONS)
                    val content = resp.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")
                    if (content == null) { answer = "ما وصلني رد، حاول مرة ثانية."; break }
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
                    if (calls.isEmpty()) { answer = sb.toString().trim(); break }

                    val respParts = JSONArray()
                    for (call in calls) {
                        val name = call.optString("name")
                        val args = call.optJSONObject("args") ?: JSONObject()
                        val result = onMain { tools.execute(name, args) }
                        val fr = JSONObject().put("name", name).put("response", result)
                        if (call.has("id")) fr.put("id", call.getString("id"))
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
                val msg = if (e is java.io.IOException) "انقطع الاتصال بالإنترنت، تأكد من النت وحاول مرة ثانية."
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
        busy = false; updateMic(); hideTyping(); setStatus("")
        addBot("⚠️ $msg")
        speakThen(msg, voiceTurn || isSheet) {}
    }

    private fun finishReply(text: String, tools: ToolExecutor) {
        if (destroyed) return
        busy = false; updateMic(); hideTyping(); setStatus("")
        val shown = text.ifBlank { "تم ✅" }
        addBot(shown)
        if (lastUserText.isNotBlank()) Journal.add(this, "user", lastUserText)
        Journal.add(this, "model", shown)
        lastUserText = ""
        val launches = tools.deferred.toList()
        tools.deferred.clear()
        val spoken = voiceTurn || isSheet
        speakThen(shown, spoken) {
            if (pendingRecord) { pendingRecord = false; startRecording(); return@speakThen }
            if (launches.isNotEmpty()) {
                launches.forEach { safeStart(it) }
                if (isSheet) finish()
                return@speakThen
            }
            val t = shown.trim()
            if (spoken && (t.endsWith("؟") || t.endsWith("?"))) startListening()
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

    // =============================== voice recording ===============================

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
            recordText.text = "🔴  جاري التسجيل… احجي"
            recordStop.visibility = View.VISIBLE
            recordShare.visibility = View.GONE
            setStatus("")
        } catch (e: Exception) {
            addBot("ما كدرت أبدي التسجيل: ${e.message}")
        }
    }

    private fun stopRecording() {
        val r = recorder ?: return
        try { r.stop() } catch (_: Exception) {}
        r.release()
        recorder = null
        recordText.text = "✅  انحفظ التسجيل"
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
                if (isSheet) finish()
            } else {
                startActivity(Intent.createChooser(i, "مشاركة التسجيل"))
            }
        } catch (e: Exception) {
            startActivity(Intent.createChooser(i.setPackage(null), "مشاركة التسجيل"))
        }
    }
}

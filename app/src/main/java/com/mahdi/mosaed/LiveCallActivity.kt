package com.mahdi.mosaed

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject

/** Live phone-call style conversation with the assistant (Gemini Live). */
class LiveCallActivity : Activity(), LiveSession.Listener {

    private lateinit var prefs: Prefs
    private lateinit var status: TextView
    private lateinit var captionUser: TextView
    private lateinit var captionModel: TextView
    private lateinit var orb: View
    private lateinit var glow: View
    private lateinit var btnMute: ImageButton
    private lateinit var btnSpeaker: ImageButton

    private val main = Handler(Looper.getMainLooper())
    private var session: LiveSession? = null
    private var tools: ToolExecutor? = null
    private var triedFallback = false
    private var connected = false
    private var ending = false
    private var muted = false
    private var speaker = true
    private var startedAt = 0L
    private var level = 0f
    private var breath: ValueAnimator? = null

    private val userBuf = StringBuilder()
    private val modelBuf = StringBuilder()
    private var newTurn = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_live)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = Prefs(this)

        status = findViewById(R.id.callStatus)
        captionUser = findViewById(R.id.captionUser)
        captionModel = findViewById(R.id.captionModel)
        orb = findViewById(R.id.orb)
        glow = findViewById(R.id.orbGlow)
        btnMute = findViewById(R.id.btnMute)
        btnSpeaker = findViewById(R.id.btnSpeaker)

        findViewById<View>(R.id.btnEnd).setOnClickListener { endCall() }
        btnMute.setOnClickListener {
            muted = !muted
            session?.muted = muted
            btnMute.setImageResource(if (muted) R.drawable.ic_mic_off else R.drawable.ic_mic_w)
            btnMute.setBackgroundResource(if (muted) R.drawable.call_btn_on else R.drawable.call_btn)
            btnMute.imageTintList = android.content.res.ColorStateList.valueOf(if (muted) 0xFF10162B.toInt() else 0xFFFFFFFF.toInt())
            if (connected) status.text = if (muted) "المايك مكتوم 🔇" else "أسمعك…"
        }
        btnSpeaker.setOnClickListener {
            speaker = !speaker
            route()
            btnSpeaker.setImageResource(if (speaker) R.drawable.ic_volume else R.drawable.ic_earpiece)
            btnSpeaker.setBackgroundResource(if (speaker) R.drawable.call_btn_on else R.drawable.call_btn)
            btnSpeaker.imageTintList = android.content.res.ColorStateList.valueOf(if (speaker) 0xFF10162B.toInt() else 0xFFFFFFFF.toInt())
        }
        btnSpeaker.imageTintList = android.content.res.ColorStateList.valueOf(0xFF10162B.toInt())

        startBreathing()

        if (prefs.apiKey.isBlank()) {
            status.text = "حط مفتاح Gemini من الإعدادات أول"
            return
        }
        if (!Util.has(this, Manifest.permission.RECORD_AUDIO)) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 7)
        } else {
            connect(prefs.liveModel)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 7) {
            if (Util.has(this, Manifest.permission.RECORD_AUDIO)) connect(prefs.liveModel)
            else status.text = "لازم تسمح بالمايكروفون حتى نحجي"
        }
    }

    override fun onDestroy() {
        ending = true
        breath?.cancel()
        session?.close()
        session = null
        restoreAudio()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ audio route

    private fun route() {
        val am = getSystemService(AudioManager::class.java) ?: return
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        if (Build.VERSION.SDK_INT >= 31) {
            if (speaker) {
                am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    ?.let { am.setCommunicationDevice(it) }
            } else {
                val ear = am.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                }
                if (ear != null) am.setCommunicationDevice(ear) else am.clearCommunicationDevice()
            }
        } else {
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = speaker
        }
    }

    @Suppress("DEPRECATION")
    private fun restoreAudio() {
        val am = getSystemService(AudioManager::class.java) ?: return
        try {
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice() else am.isSpeakerphoneOn = false
            am.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) {}
    }

    // ------------------------------------------------------------------ session

    private fun connect(model: String) {
        status.text = "يتصل…"
        route()
        tools = ToolExecutor(this, null)
        session = LiveSession(
            prefs.apiKey, model, Brain.systemPrompt(this, "live"),
            ToolExecutor.DECLARATIONS, prefs.voice, this
        ).also { it.start() }
    }

    private fun endCall() {
        if (ending) return
        ending = true
        saveTurn()
        session?.close()
        session = null
        restoreAudio()
        finish()
    }

    private fun saveTurn() {
        val u = userBuf.toString().trim()
        val m = modelBuf.toString().trim()
        if (u.isNotEmpty()) Journal.add(this, "user", u)
        if (m.isNotEmpty()) Journal.add(this, "model", m)
        userBuf.clear(); modelBuf.clear()
    }

    private fun tick() {
        if (!connected || ending) return
        val s = (System.currentTimeMillis() - startedAt) / 1000
        val t = String.format("%02d:%02d", s / 60, s % 60)
        if (session?.speaking != true && !muted) status.text = "أسمعك…  •  $t"
        main.postDelayed({ tick() }, 1000)
    }

    // ------------------------------------------------------------------ visuals

    private fun startBreathing() {
        breath = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2400
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener {
                val b = it.animatedValue as Float
                level *= 0.85f
                val s = 1f + b * 0.05f + level * 0.45f
                orb.scaleX = s; orb.scaleY = s
                val g = 1f + b * 0.08f + level * 0.7f
                glow.scaleX = g; glow.scaleY = g
                glow.alpha = 0.55f + level * 0.45f
            }
            start()
        }
    }

    // ------------------------------------------------------------------ LiveSession.Listener (background threads)

    override fun onReady() = main.post {
        connected = true
        startedAt = System.currentTimeMillis()
        status.text = "أسمعك…"
        // let the assistant greet first, like answering a call
        val name = prefs.userName
        session?.sendText("(المستخدم فتح الاتصال المباشر هسه. سلّم عليه بجملة قصيرة وطبيعية باللهجة العراقية${if (name.isNotBlank()) " وناديه باسمه $name" else ""}، واسأله شلون تكدر تساعده.)")
        tick()
    }.let { }

    override fun onUserTranscript(text: String) = main.post {
        if (newTurn) { saveTurn(); newTurn = false; captionModel.text = "" }
        userBuf.append(text)
        captionUser.text = userBuf.toString().trim()
    }.let { }

    override fun onModelTranscript(text: String) = main.post {
        newTurn = false
        modelBuf.append(text)
        captionModel.text = modelBuf.toString().trim()
    }.let { }

    override fun onSpeaking(speaking: Boolean) = main.post {
        if (!connected || ending) return@post
        if (speaking) status.text = "يحجي… (تكدر تقاطعه)"
    }.let { }

    override fun onLevel(level: Float) {
        main.post { if (level > this.level) this.level = level }
    }

    override fun onInterrupted() = main.post {
        captionModel.text = modelBuf.toString().trim() + " …"
    }.let { }

    override fun onTurnComplete() = main.post {
        newTurn = true
        val t = tools ?: return@post
        if (t.deferred.isNotEmpty()) {
            val launches = t.deferred.toList()
            t.deferred.clear()
            waitThenLaunch(launches, 0)
        }
    }.let { }

    /** Let the assistant finish talking, then hang up and open the call / app. */
    private fun waitThenLaunch(launches: List<Intent>, waited: Int) {
        if (session?.idle() == false && waited < 8000) {
            main.postDelayed({ waitThenLaunch(launches, waited + 200) }, 200)
            return
        }
        endCall()
        for (i in launches) {
            try { startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            catch (e: ActivityNotFoundException) { Toast.makeText(this, "ما لكيت تطبيق يفتح هذا", Toast.LENGTH_LONG).show() }
            catch (e: SecurityException) { Toast.makeText(this, "ناقصة صلاحية", Toast.LENGTH_LONG).show() }
        }
    }

    override fun onToolCall(calls: JSONArray) = main.post {
        val t = tools ?: return@post
        val out = JSONArray()
        for (i in 0 until calls.length()) {
            val c = calls.optJSONObject(i) ?: continue
            val name = c.optString("name")
            val result = t.execute(name, c.optJSONObject("args") ?: JSONObject())
            val fr = JSONObject().put("name", name).put("response", result)
            if (c.has("id")) fr.put("id", c.getString("id"))
            out.put(fr)
        }
        session?.sendToolResponse(out)
    }.let { }

    override fun onError(message: String, beforeReady: Boolean) = main.post {
        if (ending) return@post
        val current = session?.model ?: prefs.liveModel
        session = null
        if (beforeReady && !triedFallback && current != Prefs.FALLBACK_LIVE_MODEL) {
            triedFallback = true
            connect(Prefs.FALLBACK_LIVE_MODEL)
            return@post
        }
        connected = false
        saveTurn()
        restoreAudio()
        status.text = "⚠️ $message"
        captionModel.text = ""
    }.let { }

    override fun onClosed() = main.post {
        if (ending) return@post
        connected = false
        saveTurn()
        restoreAudio()
        status.text = "انتهى الاتصال"
    }.let { }
}

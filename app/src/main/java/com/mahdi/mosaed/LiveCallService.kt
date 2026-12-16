package com.mahdi.mosaed

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject

/**
 * Keeps the live call running in the background (foreground service with the microphone),
 * so you can leave the app and keep talking. The call screen only shows its state.
 */
class LiveCallService : Service(), LiveSession.Listener {

    interface Ui {
        fun render()
        fun onLevel(level: Float)
        fun onEnded()
        /** Shrink to the floating window before another app opens. */
        fun minimize()
    }

    companion object {
        const val ACTION_END = "com.mahdi.mosaed.END_CALL"
        private const val CHANNEL = "live_call"
        private const val NOTIF_ID = 4242

        @Volatile var instance: LiveCallService? = null
            private set
        var ui: Ui? = null

        fun start(ctx: Context) {
            val i = Intent(ctx, LiveCallService::class.java)
            ctx.startForegroundService(i)
        }

        fun running() = instance != null
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private var session: LiveSession? = null
    private var tools: ToolExecutor? = null
    private var triedFallback = false
    private var ended = false

    // state shown by the call screen
    var status = "يتصل…"
        private set
    var captionUser = ""
        private set
    var captionModel = ""
        private set
    var connected = false
        private set
    var startedAt = 0L
        private set
    var muted = false
        private set
    var speaker = true
        private set
    val speaking: Boolean
        get() = session?.speaking == true

    private val userBuf = StringBuilder()
    private val modelBuf = StringBuilder()
    private var newTurn = true

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = Prefs(this)
        val n = notification()
        if (Build.VERSION.SDK_INT >= 30) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        else startForeground(NOTIF_ID, n)
        route()
        connect(prefs.liveModel)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_END) endCall()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (!ended) { ended = true; saveTurn(); session?.close(); session = null; restoreAudio() }
        instance = null
        super.onDestroy()
    }

    // ------------------------------------------------------------------ notification

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(NotificationChannel(CHANNEL, "الاتصال المباشر", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 1,
            Intent(this, LiveCallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val end = PendingIntent.getService(this, 2,
            Intent(this, LiveCallService::class.java).setAction(ACTION_END),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("📞 اتصال مباشر ويا مساعدي")
            .setContentText("اضغط حتى ترجع للمكالمة")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "إنهاء الاتصال", end).build())
            .build()
    }

    // ------------------------------------------------------------------ audio

    fun setMuted(m: Boolean) { muted = m; session?.muted = m; if (connected) status = if (m) "المايك مكتوم 🔇" else "أسمعك…"; render() }

    fun setSpeaker(s: Boolean) { speaker = s; route(); render() }

    private fun route() {
        val am = getSystemService(AudioManager::class.java) ?: return
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        if (Build.VERSION.SDK_INT >= 31) {
            val devs = am.availableCommunicationDevices
            val dev = if (speaker) devs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            else devs.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
            }
            if (dev != null) am.setCommunicationDevice(dev) else am.clearCommunicationDevice()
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

    private fun render() = main.post { ui?.render() }

    private fun connect(model: String) {
        status = "يتصل…"; render()
        tools = ToolExecutor(this, null)
        session = LiveSession(prefs.apiKey, model, Brain.systemPrompt(this, "live"),
            ToolExecutor.DECLARATIONS, prefs.voice, this).also { it.muted = muted; it.start() }
    }

    fun endCall() {
        if (ended) return
        ended = true
        saveTurn()
        session?.close(); session = null
        connected = false
        restoreAudio()
        main.post { ui?.onEnded() }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun saveTurn() {
        val u = userBuf.toString().trim()
        val m = modelBuf.toString().trim()
        if (u.isNotEmpty()) Journal.add(this, "user", u)
        if (m.isNotEmpty()) Journal.add(this, "model", m)
        userBuf.clear(); modelBuf.clear()
    }

    private fun launch(i: Intent) {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // from the (floating) call window if it is there: Android allows that even when we are in the background
        val screen = ui as? android.app.Activity
        try {
            if (screen != null && !screen.isFinishing) { screen.startActivity(i); return }
        } catch (_: Exception) {}
        try { startActivity(i) }
        catch (e: ActivityNotFoundException) { Toast.makeText(this, "ما لكيت تطبيق يفتح هذا", Toast.LENGTH_LONG).show() }
        catch (e: SecurityException) { Toast.makeText(this, "ناقصة صلاحية", Toast.LENGTH_LONG).show() }
    }

    private fun isPhoneCall(i: Intent) = i.action == Intent.ACTION_CALL || i.action == Intent.ACTION_DIAL

    /** Phone calls end the live call (the mic is needed); other apps open while we keep talking. */
    private fun handleLaunches(launches: List<Intent>, waited: Int = 0) {
        if (launches.any { isPhoneCall(it) }) {
            if (session?.idle() == false && waited < 8000) {
                main.postDelayed({ handleLaunches(launches, waited + 200) }, 200); return
            }
            endCall()
            launches.forEach { launch(it) }
        } else {
            ui?.minimize()
            main.postDelayed({ launches.forEach { launch(it) } }, 250)
        }
    }

    // ------------------------------------------------------------------ LiveSession.Listener (background threads)

    override fun onReady() { main.post {
        connected = true
        startedAt = System.currentTimeMillis()
        status = "أسمعك…"
        val name = prefs.userName
        session?.sendText("(المستخدم فتح الاتصال المباشر هسه. سلّم عليه بجملة قصيرة وطبيعية باللهجة العراقية${if (name.isNotBlank()) " وناديه باسمه $name" else ""}، واسأله شلون تكدر تساعده.)")
        render()
    } }

    override fun onUserTranscript(text: String) { main.post {
        if (newTurn) { saveTurn(); newTurn = false; captionModel = "" }
        userBuf.append(text)
        captionUser = userBuf.toString().trim()
        render()
    } }

    override fun onModelTranscript(text: String) { main.post {
        newTurn = false
        modelBuf.append(text)
        captionModel = modelBuf.toString().trim()
        render()
    } }

    override fun onSpeaking(speaking: Boolean) { main.post {
        if (!connected) return@post
        status = if (speaking) "يحجي… (تكدر تقاطعه)" else if (muted) "المايك مكتوم 🔇" else "أسمعك…"
        render()
    } }

    override fun onLevel(level: Float) { main.post { ui?.onLevel(level) } }

    override fun onInterrupted() { main.post { captionModel = "$captionModel …"; render() } }

    override fun onTurnComplete() { main.post {
        newTurn = true
        val t = tools ?: return@post
        if (t.deferred.isNotEmpty()) {
            val launches = t.deferred.toList()
            t.deferred.clear()
            handleLaunches(launches)
        }
    } }

    override fun onToolCall(calls: JSONArray) { main.post {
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
    } }

    override fun onError(message: String, beforeReady: Boolean) { main.post {
        if (ended) return@post
        val current = session?.model ?: prefs.liveModel
        session = null
        if (beforeReady && !triedFallback && current != Prefs.FALLBACK_LIVE_MODEL) {
            triedFallback = true
            connect(Prefs.FALLBACK_LIVE_MODEL)
            return@post
        }
        status = "⚠️ $message"
        captionModel = ""
        render()
        main.postDelayed({ endCall() }, 200)
    } }

    override fun onClosed() { main.post {
        if (ended) return@post
        status = "انتهى الاتصال"
        render()
        endCall()
    } }
}

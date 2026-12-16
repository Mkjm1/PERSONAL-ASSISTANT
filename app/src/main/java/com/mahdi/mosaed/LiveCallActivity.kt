package com.mahdi.mosaed

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.app.PictureInPictureParams
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.TextView

/** The call screen. The call itself lives in LiveCallService, so it keeps going when you leave. */
class LiveCallActivity : Activity(), LiveCallService.Ui {

    private lateinit var prefs: Prefs
    private lateinit var status: TextView
    private lateinit var title: TextView
    private lateinit var captionUser: TextView
    private lateinit var captionModel: TextView
    private lateinit var orb: View
    private lateinit var glow: View
    private lateinit var controls: View
    private lateinit var btnMute: ImageButton
    private lateinit var btnSpeaker: ImageButton

    private val main = Handler(Looper.getMainLooper())
    private var level = 0f
    private var breath: ValueAnimator? = null
    private var inPip = false
    private var errorShown = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_live)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = Prefs(this)

        title = findViewById(R.id.callTitle)
        status = findViewById(R.id.callStatus)
        captionUser = findViewById(R.id.captionUser)
        captionModel = findViewById(R.id.captionModel)
        orb = findViewById(R.id.orb)
        glow = findViewById(R.id.orbGlow)
        controls = findViewById(R.id.controls)
        btnMute = findViewById(R.id.btnMute)
        btnSpeaker = findViewById(R.id.btnSpeaker)

        findViewById<View>(R.id.btnEnd).setOnClickListener {
            LiveCallService.instance?.endCall() ?: finish()
        }
        findViewById<View>(R.id.btnMinimize).setOnClickListener { minimize() }
        btnMute.setOnClickListener { LiveCallService.instance?.let { it.setMuted(!it.muted) } }
        btnSpeaker.setOnClickListener { LiveCallService.instance?.let { it.setSpeaker(!it.speaker) } }

        if (Build.VERSION.SDK_INT >= 31) {
            setPictureInPictureParams(PictureInPictureParams.Builder()
                .setAspectRatio(Rational(1, 1)).setAutoEnterEnabled(true).build())
        }

        startBreathing()
        LiveCallService.ui = this

        if (prefs.apiKey.isBlank()) { status.text = "حط مفتاح Gemini من الإعدادات أول"; return }
        askOverlayOnce()
        if (LiveCallService.running()) { render(); return }
        val need = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 && !Util.has(this, Manifest.permission.POST_NOTIFICATIONS)) need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (!Util.has(this, Manifest.permission.RECORD_AUDIO)) requestPermissions(need.toTypedArray(), 7)
        else LiveCallService.start(this)
    }

    /** "Display over other apps" lets the call open apps for you while it runs in the background. */
    private fun askOverlayOnce() {
        if (android.provider.Settings.canDrawOverlays(this) || prefs.askedOverlay) return
        prefs.askedOverlay = true
        android.app.AlertDialog.Builder(this)
            .setTitle("صلاحية وحدة حتى يشتغل أحسن")
            .setMessage("حتى أكدر أفتح لك التطبيقات وأنفذ أوامرك وإنت طالع من التطبيق والمكالمة شغالة، فعّل (الظهور فوق التطبيقات الأخرى) لمساعدي.")
            .setPositiveButton("فعّلها") { _, _ ->
                try {
                    startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:$packageName")))
                } catch (_: Exception) {}
            }
            .setNegativeButton("بعدين", null)
            .show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 7) {
            if (Util.has(this, Manifest.permission.RECORD_AUDIO)) LiveCallService.start(this)
            else status.text = "لازم تسمح بالمايكروفون حتى نحجي"
        }
    }

    override fun onResume() {
        super.onResume()
        LiveCallService.ui = this
        render()
    }

    override fun onDestroy() {
        breath?.cancel()
        if (LiveCallService.ui === this) LiveCallService.ui = null
        super.onDestroy()
    }

    /** Leaving with Home keeps the call in a small floating window. */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < 31) minimize()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (LiveCallService.running()) minimize() else super.onBackPressed()
    }

    override fun minimize() {
        if (!LiveCallService.running() || inPip) { if (!LiveCallService.running()) finish(); return }
        try {
            enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(1, 1)).build())
        } catch (e: Exception) {
            moveTaskToBack(true) // the notification brings you back
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        val v = if (inPip) View.GONE else View.VISIBLE
        controls.visibility = v
        captionUser.visibility = v
        captionModel.visibility = v
        title.visibility = v
        status.visibility = v
        orb.layoutParams = orb.layoutParams.apply { width = dp(if (inPip) 70 else 170); height = width }
        glow.layoutParams = glow.layoutParams.apply { width = dp(if (inPip) 120 else 300); height = width }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun render() {
        val s = LiveCallService.instance
        if (s == null) {
            if (!errorShown && status.text.isEmpty()) status.text = "انتهى الاتصال"
            return
        }
        status.text = s.status
        captionUser.text = s.captionUser
        captionModel.text = s.captionModel
        val dark = 0xFF10162B.toInt(); val white = 0xFFFFFFFF.toInt()
        btnMute.setImageResource(if (s.muted) R.drawable.ic_mic_off else R.drawable.ic_mic_w)
        btnMute.setBackgroundResource(if (s.muted) R.drawable.call_btn_on else R.drawable.call_btn)
        btnMute.imageTintList = ColorStateList.valueOf(if (s.muted) dark else white)
        btnSpeaker.setImageResource(if (s.speaker) R.drawable.ic_volume else R.drawable.ic_earpiece)
        btnSpeaker.setBackgroundResource(if (s.speaker) R.drawable.call_btn_on else R.drawable.call_btn)
        btnSpeaker.imageTintList = ColorStateList.valueOf(if (s.speaker) dark else white)
        if (s.status.startsWith("⚠️")) errorShown = true
    }

    override fun onLevel(level: Float) { if (level > this.level) this.level = level }

    override fun onEnded() {
        if (inPip || !errorShown) { main.postDelayed({ finish() }, if (inPip) 0L else 600L) }
        else main.postDelayed({ finish() }, 3500)
    }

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
                // call timer
                val svc = LiveCallService.instance
                if (svc != null && svc.connected && !svc.speaking && !svc.muted && !inPip) {
                    val sec = (System.currentTimeMillis() - svc.startedAt) / 1000
                    status.text = "أسمعك…  •  " + String.format("%02d:%02d", sec / 60, sec % 60)
                }
            }
            start()
        }
    }
}

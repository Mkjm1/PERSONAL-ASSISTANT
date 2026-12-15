package com.mahdi.mosaed

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/**
 * A real-time voice conversation with Gemini Live:
 * microphone (16 kHz PCM) -> websocket -> Gemini -> spoken audio (24 kHz PCM) -> speaker.
 * All listener callbacks come from background threads.
 */
class LiveSession(
    private val apiKey: String,
    val model: String,
    private val systemPrompt: String,
    private val tools: JSONArray?,
    private val voice: String,
    private val l: Listener,
) {
    interface Listener {
        fun onReady()
        fun onUserTranscript(text: String)
        fun onModelTranscript(text: String)
        fun onSpeaking(speaking: Boolean)
        fun onLevel(level: Float)
        fun onInterrupted()
        fun onTurnComplete()
        fun onToolCall(calls: JSONArray)
        fun onError(message: String, beforeReady: Boolean)
        fun onClosed()
    }

    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private var ws: WebSocket? = null

    @Volatile private var ready = false
    @Volatile private var closed = false
    @Volatile var muted = false
    @Volatile var speaking = false
        private set
    @Volatile private var lastAudioAt = 0L

    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private val playQueue = LinkedBlockingQueue<ByteArray>()
    private var micThread: Thread? = null
    private var playThread: Thread? = null

    fun start() {
        val url = "wss://generativelanguage.googleapis.com/ws/" +
            "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        ws = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(setupJson().toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) = handle(text)
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = handle(bytes.utf8())

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                if (closed) return
                val wasReady = ready
                shutdown()
                if (code == 1000 && wasReady) l.onClosed() else l.onError(closeMessage(code, reason), !wasReady)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (closed) return
                val wasReady = ready
                shutdown()
                val msg = when {
                    response?.code == 400 || response?.code == 403 -> "المفتاح أو الموديل مو مقبول (${response.code})."
                    response?.code == 404 -> "موديل الاتصال المباشر مو موجود."
                    response?.code == 429 -> "خلص الحد المجاني هسه، انتظر شوية وحاول."
                    else -> "انقطع الاتصال، تأكد من الإنترنت."
                }
                l.onError(msg, !wasReady)
            }
        })
    }

    private fun closeMessage(code: Int, reason: String): String {
        val r = reason.lowercase()
        return when {
            r.contains("api key") -> "مفتاح Gemini غلط، تأكد منه بالإعدادات."
            r.contains("not found") || r.contains("not supported") || r.contains("model") ->
                "الموديل ($model) ما يشتغل: $reason"
            r.contains("quota") || r.contains("exhausted") || r.contains("rate") -> "خلص الحد المجاني هسه، انتظر شوية وحاول."
            reason.isBlank() -> "انقطع الاتصال ($code)."
            else -> "انقطع الاتصال: $reason"
        }
    }

    private fun setupJson(): JSONObject {
        val setup = JSONObject()
            .put("model", "models/$model")
            .put("generationConfig", JSONObject()
                .put("responseModalities", JSONArray().put("AUDIO"))
                .put("speechConfig", JSONObject().put("voiceConfig",
                    JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", voice)))))
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
        if (tools != null) setup.put("tools", tools)
        return JSONObject().put("setup", setup)
    }

    private fun handle(text: String) {
        val m = try { JSONObject(text) } catch (e: Exception) { return }
        if (m.has("setupComplete")) {
            ready = true
            try { startAudio() } catch (e: Exception) {
                l.onError("ما كدرت أشغل المايك: ${e.message}", false); close(); return
            }
            l.onReady()
            return
        }
        m.optJSONObject("serverContent")?.let { sc ->
            if (sc.optBoolean("interrupted")) {
                playQueue.clear()
                track?.let { t -> try { t.pause(); t.flush(); t.play() } catch (_: Exception) {} }
                setSpeaking(false)
                l.onInterrupted()
            }
            sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let { l.onUserTranscript(it) }
            sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let { l.onModelTranscript(it) }
            sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                for (i in 0 until parts.length()) {
                    val d = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                    val b64 = d.optString("data")
                    if (b64.isNotEmpty()) playQueue.offer(Base64.decode(b64, Base64.DEFAULT))
                }
            }
            if (sc.optBoolean("turnComplete")) l.onTurnComplete()
        }
        m.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { l.onToolCall(it) }
    }

    private fun setSpeaking(s: Boolean) {
        if (speaking != s) { speaking = s; l.onSpeaking(s) }
    }

    private fun rms(b: ByteArray, n: Int): Float {
        var sum = 0.0
        var count = 0
        var i = 0
        while (i + 1 < n) {
            val s = ((b[i + 1].toInt() shl 8) or (b[i].toInt() and 0xff)).toShort().toInt()
            sum += (s * s).toDouble(); count++; i += 2
        }
        if (count == 0) return 0f
        return (sqrt(sum / count) / 32768.0 * 5.0).toFloat().coerceIn(0f, 1f)
    }

    @SuppressLint("MissingPermission")
    private fun startAudio() {
        val minRec = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16000,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minRec, 3200) * 2)
        if (AcousticEchoCanceler.isAvailable()) aec = AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
        if (NoiseSuppressor.isAvailable()) ns = NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }
        rec.startRecording()
        record = rec

        val minPlay = AudioTrack.getMinBufferSize(24000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(24000)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(minPlay, 9600))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        t.play()
        track = t

        micThread = Thread {
            val buf = ByteArray(1280) // 40 ms
            while (!closed) {
                val n = try { rec.read(buf, 0, buf.size) } catch (e: Exception) { -1 }
                if (n <= 0) { if (closed) break else continue }
                if (muted) continue
                if (!speaking) l.onLevel(rms(buf, n))
                val msg = JSONObject().put("realtimeInput", JSONObject().put("audio", JSONObject()
                    .put("data", Base64.encodeToString(buf, 0, n, Base64.NO_WRAP))
                    .put("mimeType", "audio/pcm;rate=16000")))
                ws?.send(msg.toString())
            }
        }.apply { name = "live-mic"; start() }

        playThread = Thread {
            while (!closed) {
                val chunk = try { playQueue.poll(120, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) { break }
                if (chunk == null) {
                    if (speaking && System.currentTimeMillis() - lastAudioAt > 450) setSpeaking(false)
                    continue
                }
                setSpeaking(true)
                l.onLevel(rms(chunk, chunk.size))
                try { t.write(chunk, 0, chunk.size) } catch (e: Exception) { break }
                lastAudioAt = System.currentTimeMillis()
            }
        }.apply { name = "live-play"; start() }
    }

    /** True when nothing is left to play. */
    fun idle() = playQueue.isEmpty() && !speaking

    fun sendText(text: String) {
        val msg = JSONObject().put("clientContent", JSONObject()
            .put("turns", JSONArray().put(JSONObject().put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", text)))))
            .put("turnComplete", true))
        ws?.send(msg.toString())
    }

    fun sendToolResponse(responses: JSONArray) {
        ws?.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", responses)).toString())
    }

    @Synchronized
    private fun shutdown() {
        if (closed) return
        closed = true
        playQueue.clear()
        try { micThread?.join(150) } catch (_: Exception) {}
        try { playThread?.interrupt(); playThread?.join(150) } catch (_: Exception) {}
        try { record?.stop() } catch (_: Exception) {}
        try { record?.release() } catch (_: Exception) {}
        try { aec?.release(); ns?.release() } catch (_: Exception) {}
        try { track?.pause(); track?.flush(); track?.release() } catch (_: Exception) {}
        record = null; track = null
        client.dispatcher.executorService.shutdown()
    }

    fun close() {
        if (closed) return
        try { ws?.close(1000, "bye") } catch (_: Exception) {}
        shutdown()
    }
}

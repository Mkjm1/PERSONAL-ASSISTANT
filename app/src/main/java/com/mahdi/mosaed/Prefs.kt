package com.mahdi.mosaed

import android.content.Context

class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var apiKey: String
        get() = sp.getString("api_key", "") ?: ""
        set(v) = sp.edit().putString("api_key", v.trim()).apply()

    var model: String
        get() {
            val m = (sp.getString("model", "") ?: "").trim()
            // the old default became a slow "thinking" model, move to the fast one
            // old defaults move to the current recommended model
            return if (m.isBlank() || m == "gemini-flash-latest" || m == "gemini-3.5-flash-lite") DEFAULT_MODEL else m
        }
        set(v) = sp.edit().putString("model", v.trim()).apply()

    var countryCode: String
        get() = (sp.getString("cc", "") ?: "").ifBlank { "964" }
        set(v) = sp.edit().putString("cc", v.filter { it.isDigit() }).apply()

    /** Speech recognition language: "ar-IQ" or "en-US". */
    var language: String
        get() = sp.getString("lang", "ar-IQ") ?: "ar-IQ"
        set(v) = sp.edit().putString("lang", v).apply()

    /** Read written replies with the phone's built-in voice (off: it sounds robotic). */
    var speak: Boolean
        get() = sp.getBoolean("speak_tts", false)
        set(v) = sp.edit().putBoolean("speak_tts", v).apply()

    var liveModel: String
        get() = (sp.getString("live_model", "") ?: "").ifBlank { DEFAULT_LIVE_MODEL }
        set(v) = sp.edit().putString("live_model", v.trim()).apply()

    var voice: String
        get() = sp.getString("voice", "Puck") ?: "Puck"
        set(v) = sp.edit().putString("voice", v).apply()

    /** Side key opens the live call directly. */
    var sideKeyLive: Boolean
        get() = sp.getBoolean("side_key_live", false)
        set(v) = sp.edit().putBoolean("side_key_live", v).apply()

    var autoListen: Boolean
        get() = sp.getBoolean("auto_listen", true)
        set(v) = sp.edit().putBoolean("auto_listen", v).apply()

    var userName: String
        get() = sp.getString("user_name", "") ?: ""
        set(v) = sp.edit().putString("user_name", v.trim()).apply()

    /** Messages before this time belong to older chats. */
    var chatStart: Long
        get() = sp.getLong("chat_start", 0L)
        set(v) = sp.edit().putLong("chat_start", v).apply()

    var askedOverlay: Boolean
        get() = sp.getBoolean("asked_overlay", false)
        set(v) = sp.edit().putBoolean("asked_overlay", v).apply()

    var askedPerms: Boolean
        get() = sp.getBoolean("asked_perms", false)
        set(v) = sp.edit().putBoolean("asked_perms", v).apply()

    var proactive: Boolean
        get() = sp.getBoolean("proactive", true)
        set(v) = sp.edit().putBoolean("proactive", v).apply()

    var morningTime: String
        get() = sp.getString("morning", "08:30") ?: "08:30"
        set(v) = sp.edit().putString("morning", v.trim()).apply()

    var eveningTime: String
        get() = sp.getString("evening", "21:00") ?: "21:00"
        set(v) = sp.edit().putString("evening", v.trim()).apply()

    companion object {
        /** Best balance: fast, and reliable at doing actions (tools). */
        const val DEFAULT_MODEL = "gemini-3.6-flash"
        const val FALLBACK_MODEL = "gemini-3.5-flash-lite"
        const val DEFAULT_LIVE_MODEL = "gemini-3.8-live"
        const val FALLBACK_LIVE_MODEL = "gemini-3.1-flash-live-preview"

        /** Gemini voices: id to Arabic label. */
        val VOICES = listOf(
            "Puck" to "Puck — رجالي، حيوي",
            "Charon" to "Charon — رجالي، هادئ",
            "Orus" to "Orus — رجالي، ثابت",
            "Fenrir" to "Fenrir — رجالي، متحمس",
            "Kore" to "Kore — نسائي، واضح",
            "Aoede" to "Aoede — نسائي، ناعم",
            "Zephyr" to "Zephyr — نسائي، مشرق",
        )
    }
}

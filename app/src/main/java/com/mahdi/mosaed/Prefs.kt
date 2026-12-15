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
            return if (m.isBlank() || m == "gemini-flash-latest") DEFAULT_MODEL else m
        }
        set(v) = sp.edit().putString("model", v.trim()).apply()

    var countryCode: String
        get() = (sp.getString("cc", "") ?: "").ifBlank { "964" }
        set(v) = sp.edit().putString("cc", v.filter { it.isDigit() }).apply()

    /** Speech recognition language: "ar-IQ" or "en-US". */
    var language: String
        get() = sp.getString("lang", "ar-IQ") ?: "ar-IQ"
        set(v) = sp.edit().putString("lang", v).apply()

    var speak: Boolean
        get() = sp.getBoolean("speak", true)
        set(v) = sp.edit().putBoolean("speak", v).apply()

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
        const val DEFAULT_MODEL = "gemini-3.5-flash-lite"
    }
}

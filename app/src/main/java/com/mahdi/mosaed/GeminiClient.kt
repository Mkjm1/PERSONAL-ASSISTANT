package com.mahdi.mosaed

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

class GeminiException(val code: Int, message: String) : Exception(message)

class GeminiClient(private val apiKey: String, private var model: String) {

    /** Fast replies: as little "thinking" as the model allows. */
    private fun thinkingConfig(): JSONObject? {
        val m = model.lowercase()
        return when {
            m.contains("pro") -> null
            m.contains("2.5") -> JSONObject().put("thinkingBudget", 0)
            m.contains("flash-lite") || m.contains("3-flash") || m.contains("3.6-flash") ->
                JSONObject().put("thinkingLevel", "minimal")
            m.contains("flash") -> JSONObject().put("thinkingLevel", "low")
            else -> null
        }
    }

    fun generate(systemPrompt: String, contents: JSONArray, tools: JSONArray?): JSONObject {
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            .put("contents", contents)
        if (tools != null) body.put("tools", tools)
        val thinking = thinkingConfig()
        if (thinking != null) body.put("generationConfig", JSONObject().put("thinkingConfig", thinking))

        var attempt = 0
        while (true) {
            attempt++
            try {
                return post(body)
            } catch (e: GeminiException) {
                // model doesn't accept the thinking setting -> send without it
                if (e.code == 400 && body.has("generationConfig") &&
                    (e.message ?: "").contains("think", ignoreCase = true)) {
                    body.remove("generationConfig"); continue
                }
                // model name not available on this key -> use the dependable fast model
                if (e.code == 404 && model != Prefs.FALLBACK_MODEL) {
                    model = Prefs.FALLBACK_MODEL
                    val t = thinkingConfig()
                    if (t != null) body.put("generationConfig", JSONObject().put("thinkingConfig", t)) else body.remove("generationConfig")
                    continue
                }
                if ((e.code == 500 || e.code == 503) && attempt < 3) { Thread.sleep(800L * attempt); continue }
                throw e
            } catch (e: IOException) {
                // dropped / stale connection: try again
                if (attempt < 3) { Thread.sleep(500L * attempt); continue }
                throw e
            }
        }
    }

    private fun post(body: JSONObject): JSONObject {
        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 15000
            conn.readTimeout = 60000
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("Connection", "close")
            conn.setRequestProperty("x-goog-api-key", apiKey)
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                val msg = try {
                    JSONObject(text).getJSONObject("error").optString("message", text)
                } catch (e: Exception) { text }
                throw GeminiException(code, msg)
            }
            return JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }
}

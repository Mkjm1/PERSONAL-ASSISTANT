package com.mahdi.mosaed

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class Fact(val id: Long, val text: String, val category: String, val time: Long)
data class JournalEntry(val role: String, val text: String, val time: Long)
data class Followup(val id: Long, val time: Long, val topic: String)

/** Long-term memory: facts the assistant learned about the user. */
object Memory {
    private fun sp(ctx: Context) = ctx.getSharedPreferences("memory", Context.MODE_PRIVATE)

    private fun load(ctx: Context): JSONArray =
        try { JSONArray(sp(ctx).getString("facts", "[]")) } catch (e: Exception) { JSONArray() }

    private fun save(ctx: Context, arr: JSONArray) = sp(ctx).edit().putString("facts", arr.toString()).apply()

    fun all(ctx: Context): List<Fact> {
        val a = load(ctx)
        return (0 until a.length()).map {
            val o = a.getJSONObject(it)
            Fact(o.optLong("id"), o.optString("x"), o.optString("c", "other"), o.optLong("t"))
        }
    }

    fun add(ctx: Context, text: String, category: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        val existing = all(ctx)
        if (existing.any { ArabicText.normalize(it.text) == ArabicText.normalize(t) }) return false
        val a = load(ctx)
        a.put(JSONObject().put("id", System.currentTimeMillis()).put("x", t).put("c", category).put("t", System.currentTimeMillis()))
        // keep memory bounded
        while (a.length() > 300) a.remove(0)
        save(ctx, a)
        return true
    }

    fun remove(ctx: Context, id: Long) {
        val a = load(ctx)
        val out = JSONArray()
        for (i in 0 until a.length()) if (a.getJSONObject(i).optLong("id") != id) out.put(a.getJSONObject(i))
        save(ctx, out)
    }

    fun clear(ctx: Context) = save(ctx, JSONArray())

    fun asPrompt(ctx: Context): String {
        val f = all(ctx)
        if (f.isEmpty()) return "(nothing saved yet)"
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        return f.joinToString("\n") { "- [${it.category}] ${it.text} (saved ${fmt.format(Date(it.time))})" }
    }
}

/** Recent conversation log, so the assistant remembers what you talked about. */
object Journal {
    private fun sp(ctx: Context) = ctx.getSharedPreferences("journal", Context.MODE_PRIVATE)

    fun add(ctx: Context, role: String, text: String) {
        val a = try { JSONArray(sp(ctx).getString("log", "[]")) } catch (e: Exception) { JSONArray() }
        a.put(JSONObject().put("r", role).put("x", text.take(2000)).put("t", System.currentTimeMillis()))
        while (a.length() > 60) a.remove(0)
        sp(ctx).edit().putString("log", a.toString()).apply()
    }

    fun recent(ctx: Context, n: Int): List<JournalEntry> {
        val a = try { JSONArray(sp(ctx).getString("log", "[]")) } catch (e: Exception) { JSONArray() }
        val from = maxOf(0, a.length() - n)
        return (from until a.length()).map {
            val o = a.getJSONObject(it)
            JournalEntry(o.optString("r"), o.optString("x"), o.optLong("t"))
        }
    }

    fun clear(ctx: Context) = sp(ctx).edit().putString("log", "[]").apply()

    fun asPrompt(ctx: Context, n: Int): String {
        val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.US)
        val r = recent(ctx, n)
        if (r.isEmpty()) return "(no previous conversations)"
        return r.joinToString("\n") { "${fmt.format(Date(it.time))} ${if (it.role == "user") "User" else "Assistant"}: ${it.text.take(400)}" }
    }
}

/** Things the assistant promised to ask or remind about later. */
object Followups {
    private fun sp(ctx: Context) = ctx.getSharedPreferences("followups", Context.MODE_PRIVATE)
    private fun load(ctx: Context): JSONArray =
        try { JSONArray(sp(ctx).getString("list", "[]")) } catch (e: Exception) { JSONArray() }

    fun all(ctx: Context): List<Followup> {
        val a = load(ctx)
        return (0 until a.length()).map {
            val o = a.getJSONObject(it)
            Followup(o.optLong("id"), o.optLong("t"), o.optString("x"))
        }.sortedBy { it.time }
    }

    fun get(ctx: Context, id: Long) = all(ctx).firstOrNull { it.id == id }

    fun add(ctx: Context, time: Long, topic: String): Long {
        val id = System.currentTimeMillis()
        val a = load(ctx)
        a.put(JSONObject().put("id", id).put("t", time).put("x", topic))
        sp(ctx).edit().putString("list", a.toString()).apply()
        return id
    }

    fun remove(ctx: Context, id: Long) {
        val a = load(ctx)
        val out = JSONArray()
        for (i in 0 until a.length()) if (a.getJSONObject(i).optLong("id") != id) out.put(a.getJSONObject(i))
        sp(ctx).edit().putString("list", out.toString()).apply()
    }

    fun asPrompt(ctx: Context): String {
        val f = all(ctx)
        if (f.isEmpty()) return "(none)"
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        return f.joinToString("\n") { "- ${fmt.format(Date(it.time))}: ${it.topic}" }
    }
}

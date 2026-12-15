package com.mahdi.mosaed

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class Note(val time: Long, val text: String)

object Notes {
    private fun sp(ctx: Context) = ctx.getSharedPreferences("notes", Context.MODE_PRIVATE)

    fun all(ctx: Context): List<Note> {
        val arr = try { JSONArray(sp(ctx).getString("list", "[]")) } catch (e: Exception) { JSONArray() }
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Note(o.optLong("t"), o.optString("x"))
        }
    }

    fun add(ctx: Context, text: String) {
        val arr = try { JSONArray(sp(ctx).getString("list", "[]")) } catch (e: Exception) { JSONArray() }
        arr.put(JSONObject().put("t", System.currentTimeMillis()).put("x", text))
        sp(ctx).edit().putString("list", arr.toString()).apply()
    }

    fun remove(ctx: Context, time: Long) {
        val arr = try { JSONArray(sp(ctx).getString("list", "[]")) } catch (e: Exception) { JSONArray() }
        val out = JSONArray()
        for (i in 0 until arr.length()) if (arr.getJSONObject(i).optLong("t") != time) out.put(arr.getJSONObject(i))
        sp(ctx).edit().putString("list", out.toString()).apply()
    }

    fun clear(ctx: Context) = sp(ctx).edit().putString("list", "[]").apply()
}

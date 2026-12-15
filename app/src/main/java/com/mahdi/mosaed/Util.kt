package com.mahdi.mosaed

import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat

object ArabicText {
    private val marks = Regex("[\\u064B-\\u0652\\u0670\\u0640]")
    private val spaces = Regex("\\s+")

    fun normalize(s: String): String = marks.replace(s.lowercase(), "")
        .replace('أ', 'ا').replace('إ', 'ا').replace('آ', 'ا')
        .replace('ة', 'ه').replace('ى', 'ي').replace('ؤ', 'و').replace('ئ', 'ي')
        .replace(spaces, " ").trim()

    /** 0 = no match, 100 = exact. */
    fun score(query: String, candidate: String): Int {
        val q = normalize(query)
        val c = normalize(candidate)
        if (q.isEmpty() || c.isEmpty()) return 0
        if (c == q) return 100
        if (c.startsWith(q)) return 85
        if (c.split(" ").any { it == q }) return 80
        if (c.contains(q)) return 70
        val qt = q.split(" ").filter { it.isNotEmpty() }
        if (qt.isNotEmpty() && qt.all { c.contains(it) }) return 60
        if (q.contains(c) && c.length >= 3) return 50
        val hits = qt.count { t -> t.length >= 3 && c.contains(t) }
        if (hits > 0) return 30 + hits
        return 0
    }
}

object Util {
    val PERMS: Array<String> = buildList {
        add(android.Manifest.permission.RECORD_AUDIO)
        add(android.Manifest.permission.READ_CONTACTS)
        add(android.Manifest.permission.CALL_PHONE)
        add(android.Manifest.permission.READ_CALENDAR)
        add(android.Manifest.permission.WRITE_CALENDAR)
        add(android.Manifest.permission.SEND_SMS)
        if (android.os.Build.VERSION.SDK_INT >= 33) add(android.Manifest.permission.POST_NOTIFICATIONS)
    }.toTypedArray()

    fun has(ctx: Context, perm: String) =
        ContextCompat.checkSelfPermission(ctx, perm) == PackageManager.PERMISSION_GRANTED

    fun installed(ctx: Context, pkg: String): Boolean = try {
        ctx.packageManager.getPackageInfo(pkg, 0); true
    } catch (e: Exception) { false }

    fun whatsappPackage(ctx: Context): String? =
        listOf("com.whatsapp", "com.whatsapp.w4b").firstOrNull { installed(ctx, it) }

    /** Converts any digits (incl. Arabic-Indic) to ASCII and keeps a leading '+'. */
    fun cleanNumber(num: String): String {
        val sb = StringBuilder()
        for (ch in num) {
            if (ch.isDigit()) sb.append(('0' + Character.getNumericValue(ch)))
            else if (ch == '+' && sb.isEmpty()) sb.append('+')
        }
        return sb.toString()
    }

    /** International form without '+', e.g. 07701234567 -> 9647701234567 */
    fun intl(num: String, countryCode: String): String {
        val d = cleanNumber(num)
        return when {
            d.startsWith("+") -> d.drop(1)
            d.startsWith("00") -> d.drop(2)
            d.startsWith("0") -> countryCode + d.drop(1)
            d.length <= 10 -> countryCode + d
            else -> d
        }
    }

    fun hasArabic(s: String) = s.any { it in '؀'..'ۿ' }
}

object Ui {
    fun isNight(a: android.app.Activity) =
        (a.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
}

/** Light status/navigation bar icons on the light theme. */
@Suppress("DEPRECATION")
fun Util.styleBars(a: android.app.Activity) {
    if (Ui.isNight(a)) return
    var flags = a.window.decorView.systemUiVisibility or android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
    if (android.os.Build.VERSION.SDK_INT >= 27) flags = flags or android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
    a.window.decorView.systemUiVisibility = flags
}

/** Tiny markdown renderer: **bold**, # headings, - bullets. */
object Md {
    private val bold = Regex("\\*\\*(.+?)\\*\\*")
    private val heading = Regex("^#{1,6}\\s+")
    private val bullet = Regex("^\\s*[-*•]\\s+")
    private val single = Regex("(?<![*])[*](?![*])")

    fun render(src: String): CharSequence {
        val lines = src.replace("\r", "").trim().split("\n")
        val sb = android.text.SpannableStringBuilder()
        lines.forEachIndexed { i, raw ->
            var line = raw.trimEnd()
            var isHeading = false
            heading.find(line)?.let { line = line.substring(it.range.last + 1); isHeading = true }
            bullet.find(line)?.let { line = "•  " + line.substring(it.range.last + 1) }
            line = line.replace("`", "").replace(single, "")
            val start = sb.length
            var last = 0
            for (m in bold.findAll(line)) {
                sb.append(line, last, m.range.first)
                val s = sb.length
                sb.append(m.groupValues[1])
                sb.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), s, sb.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                last = m.range.last + 1
            }
            sb.append(line, last, line.length)
            if (isHeading && sb.length > start) {
                sb.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), start, sb.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(android.text.style.RelativeSizeSpan(1.12f), start, sb.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (i < lines.size - 1) sb.append("\n")
        }
        return sb
    }

    fun plain(src: String) = render(src).toString()
}

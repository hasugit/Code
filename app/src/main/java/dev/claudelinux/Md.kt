package dev.claudelinux

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView

/** A small Markdown renderer for chat replies: headings, bullets, **bold**, `code` and fenced code blocks. */
object Md {
    private const val F = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
    private val heading = Regex("^(#{1,6})\\s+(.*)$")
    private val bullet = Regex("^(\\s*)[-*+]\\s+(.*)$")

    fun inline(s: String): SpannableStringBuilder {
        val out = SpannableStringBuilder()
        var i = 0
        while (i < s.length) {
            if (s.startsWith("**", i)) {
                val e = s.indexOf("**", i + 2)
                if (e > i + 2) {
                    val st = out.length
                    out.append(inline(s.substring(i + 2, e)))
                    out.setSpan(StyleSpan(Typeface.BOLD), st, out.length, F)
                    i = e + 2; continue
                }
            }
            if (s[i] == '`') {
                val e = s.indexOf('`', i + 1)
                if (e > i + 1) {
                    val st = out.length
                    out.append(s.substring(i + 1, e))
                    out.setSpan(TypefaceSpan("monospace"), st, out.length, F)
                    out.setSpan(BackgroundColorSpan(Color.parseColor("#33FFFFFF")), st, out.length, F)
                    i = e + 1; continue
                }
            }
            out.append(s[i]); i++
        }
        return out
    }

    fun render(c: Context, md: String): LinearLayout {
        val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        val para = ArrayList<String>()
        var code: StringBuilder? = null

        fun flushPara() {
            if (para.isEmpty()) return
            val sb = SpannableStringBuilder()
            for ((n, line) in para.withIndex()) {
                if (n > 0) sb.append('\n')
                val h = heading.find(line)
                val b = bullet.find(line)
                if (h != null) {
                    val st = sb.length
                    sb.append(inline(h.groupValues[2]))
                    sb.setSpan(StyleSpan(Typeface.BOLD), st, sb.length, F)
                    sb.setSpan(RelativeSizeSpan(if (h.groupValues[1].length <= 2) 1.25f else 1.1f), st, sb.length, F)
                } else if (b != null) {
                    sb.append(b.groupValues[1]).append("• ").append(inline(b.groupValues[2]))
                } else sb.append(inline(line))
            }
            para.clear()
            val tv = Ui.text(c, "", 14.5f, Ui.TEXT)
            tv.text = sb
            tv.setTextIsSelectable(true)
            tv.setLineSpacing(0f, 1.2f)
            box.addView(tv, Ui.lp(top = 6, c = c))
        }

        fun addCode(body: String) {
            val tv = TextView(c)
            tv.text = body
            tv.typeface = Typeface.MONOSPACE
            tv.textSize = 12.5f
            tv.setTextColor(Ui.TEXT)
            tv.setTextIsSelectable(true)
            tv.setPadding(Ui.dp(c, 12), Ui.dp(c, 10), Ui.dp(c, 12), Ui.dp(c, 10))
            val hs = HorizontalScrollView(c)
            hs.isHorizontalScrollBarEnabled = false
            hs.background = Ui.round(Color.parseColor("#0D0D10"), 10, c, Ui.BORDER)
            hs.addView(tv)
            box.addView(hs, Ui.lp(top = 8, c = c))
        }

        for (line in md.split('\n')) {
            if (line.trimStart().startsWith("```")) {
                val open = code
                if (open == null) { flushPara(); code = StringBuilder() }
                else { addCode(open.toString().trimEnd('\n')); code = null }
                continue
            }
            val open = code
            if (open != null) { if (open.isNotEmpty()) open.append('\n'); open.append(line); continue }
            if (line.isBlank()) flushPara() else para.add(line)
        }
        code?.let { addCode(it.toString()) }
        flushPara()
        return box
    }
}

package dev.claudelinux

import android.content.Context
import android.view.View
import android.view.ViewGroup

/** Wraps children onto new lines when they don't fit; each line is centered. Children never get squeezed. */
class FlowLayout(c: Context) : ViewGroup(c) {
    var hGap = 0
    var vGap = 0

    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val maxW = MeasureSpec.getSize(wSpec) - paddingLeft - paddingRight
        var x = 0; var lineH = 0; var totalH = 0; var widest = 0
        for (i in 0 until childCount) {
            val v = getChildAt(i); if (v.visibility == View.GONE) continue
            measureChild(v, MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST), MeasureSpec.UNSPECIFIED)
            val w = v.measuredWidth; val h = v.measuredHeight
            if (x > 0 && x + w > maxW) { totalH += lineH + vGap; widest = maxOf(widest, x - hGap); x = 0; lineH = 0 }
            x += w + hGap; lineH = maxOf(lineH, h)
        }
        widest = maxOf(widest, x - hGap)
        totalH += lineH
        val wMode = MeasureSpec.getMode(wSpec)
        val w = if (wMode == MeasureSpec.EXACTLY) MeasureSpec.getSize(wSpec) else widest + paddingLeft + paddingRight
        setMeasuredDimension(w, totalH + paddingTop + paddingBottom)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val maxW = r - l - paddingLeft - paddingRight
        val lines = ArrayList<MutableList<View>>()
        var cur = ArrayList<View>(); var x = 0
        for (i in 0 until childCount) {
            val v = getChildAt(i); if (v.visibility == View.GONE) continue
            if (cur.isNotEmpty() && x + v.measuredWidth > maxW) { lines += cur; cur = ArrayList(); x = 0 }
            cur += v; x += v.measuredWidth + hGap
        }
        if (cur.isNotEmpty()) lines += cur
        var y = paddingTop
        for (line in lines) {
            val lineW = line.sumOf { it.measuredWidth } + hGap * (line.size - 1)
            var px = paddingLeft + (maxW - lineW) / 2
            val lh = line.maxOf { it.measuredHeight }
            for (v in line) { v.layout(px, y, px + v.measuredWidth, y + v.measuredHeight); px += v.measuredWidth + hGap }
            y += lh + vGap
        }
    }
}

package dev.claudelinux

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast

/** A small file browser for the Linux side. Tap a folder name to open it; tick boxes to select. */
object LinuxPicker {
    private const val MAX_ROWS = 400

    private fun parentOf(p: String): String {
        val i = p.trimEnd('/').lastIndexOf('/')
        return if (i <= 0) "/" else p.substring(0, i)
    }

    /**
     * multi = true  -> pick any number of files/folders, returns their Linux paths.
     * multi = false -> pick one folder (the one currently open), returns a single path.
     */
    fun pick(a: Activity, startGuest: String, multi: Boolean, title: String, onDone: (List<String>) -> Unit) {
        fun dp(v: Int) = Ui.dp(a, v)
        var cur = if (Transfer.host(a, startGuest).isDirectory) startGuest else "/root"
        val selected = LinkedHashSet<String>()
        var dlg: AlertDialog? = null

        val pathView = Ui.text(a, "", 12f, Ui.DIM).apply { typeface = Typeface.MONOSPACE }
        val list = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(a).apply { addView(list) }
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
            addView(pathView)
            addView(scroll, LinearLayout.LayoutParams(-1, dp(320)).apply { topMargin = dp(8) })
        }

        fun updateButton() {
            val b = dlg?.getButton(AlertDialog.BUTTON_POSITIVE) ?: return
            if (multi) {
                b.text = if (selected.isEmpty()) "Select" else "Select (${selected.size})"
                b.isEnabled = selected.isNotEmpty()
            } else b.text = "Use this folder"
        }

        lateinit var render: () -> Unit
        fun rowText(label: String, onClick: () -> Unit) = Ui.text(a, label, 14f, Ui.TEXT).apply {
            setPadding(dp(8), dp(11), dp(8), dp(11)); isClickable = true
            setOnClickListener { onClick() }
        }

        render = {
            list.removeAllViews()
            pathView.text = cur
            val dir = Transfer.host(a, cur)
            if (cur != "/") list.addView(rowText("⬑   ..") { cur = parentOf(cur); render() })
            val all = (dir.listFiles() ?: emptyArray())
                .filter { multi || it.isDirectory }
                .sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
            for (k in all.take(MAX_ROWS)) {
                val path = if (cur == "/") "/${k.name}" else "$cur/${k.name}"
                val isDir = k.isDirectory
                val line = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                var cb: CheckBox? = null
                if (multi) {
                    cb = CheckBox(a).apply {
                        isChecked = path in selected
                        setOnCheckedChangeListener { _, on -> if (on) selected += path else selected -= path; updateButton() }
                    }
                    line.addView(cb)
                }
                val size = if (!isDir && k.isFile) "   ${Transfer.fmt(k.length())}" else ""
                val label = (if (isDir) "📁  " else "📄  ") + k.name + size
                val tv = rowText(label) { if (isDir) { cur = path; render() } else cb?.toggle() }
                line.addView(tv, LinearLayout.LayoutParams(0, -2, 1f))
                list.addView(line)
            }
            if (all.size > MAX_ROWS) list.addView(Ui.text(a, "… ${all.size - MAX_ROWS} more not shown", 12f, Ui.DIM).apply { setPadding(dp(8), dp(8), dp(8), dp(8)) })
            if (all.isEmpty()) list.addView(Ui.text(a, if (multi) "Empty folder" else "No subfolders", 13f, Ui.DIM).apply { setPadding(dp(8), dp(12), dp(8), dp(8)) })
            scroll.post { scroll.scrollTo(0, 0) }
        }

        val b = AlertDialog.Builder(a, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(title).setView(box)
            .setPositiveButton(if (multi) "Select" else "Use this folder") { _, _ ->
                onDone(if (multi) selected.toList() else listOf(cur))
            }
            .setNegativeButton("Cancel", null)
        if (!multi) b.setNeutralButton("New folder", null)
        val d0 = b.create()
        dlg = d0
        d0.show()
        // "New folder" must not close the dialog, so wire it after show().
        if (!multi) d0.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            val et = Ui.input(a, "", "Folder name")
            et.inputType = InputType.TYPE_CLASS_TEXT
            val f = FrameLayout(a).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(et) }
            AlertDialog.Builder(a, android.R.style.Theme_Material_Dialog_Alert).setTitle("New folder").setView(f)
                .setPositiveButton("Create") { _, _ ->
                    val n = et.text.toString().trim().replace('/', '_')
                    if (n.isEmpty() || n == "." || n == "..") return@setPositiveButton
                    val d = java.io.File(Transfer.host(a, cur), n)
                    if (d.mkdirs() || d.isDirectory) { cur = if (cur == "/") "/$n" else "$cur/$n"; render() }
                    else Toast.makeText(a, "Could not create folder", Toast.LENGTH_SHORT).show()
                }.setNegativeButton("Cancel", null).show()
        }
        render()
        updateButton()
    }
}

package dev.claudelinux

import android.app.Activity
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

/**
 * Small text editor for the Workspace: open, edit and save a file in Linux or on the phone.
 * Extras: "root" = "linux" | "phone", "path" = virtual path of the file.
 * Files over 1 MB and binary files are not opened (saving a half-read file would damage it).
 */
class EditorActivity : Activity() {
    private lateinit var root: GuestFs.Root
    private lateinit var path: String
    private lateinit var edit: EditText
    private lateinit var saveBtn: TextView
    private lateinit var titleView: TextView
    private lateinit var info: TextView
    private lateinit var body: LinearLayout
    private var original = ""
    private var loaded = false
    private var saving = false

    private fun dp(v: Int) = Ui.dp(this, v)
    private val dirty get() = loaded && edit.text.toString() != original

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        root = GuestFs.rootFor(this, intent.getStringExtra("root"))
        path = GuestFs.norm(intent.getStringExtra("path") ?: "/")

        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.BG) }
        val (hdr, sub) = Ui.header(this, GuestFs.nameOf(path), root.display(GuestFs.parent(path))) { onBackPressed() }
        titleView = (hdr.getChildAt(1) as LinearLayout).getChildAt(0) as TextView
        saveBtn = Ui.chip(this, "Save", selected = true) { save() }.apply { alpha = 0.4f }
        hdr.addView(saveBtn, Ui.lp(-2, -2).apply { leftMargin = dp(8) })
        page.addView(hdr, Ui.lp())

        info = Ui.text(this, "Opening…", 13.5f, Ui.DIM).apply { setPadding(dp(20), dp(12), dp(20), dp(12)); setLineSpacing(0f, 1.15f) }
        page.addView(info, Ui.lp())

        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        edit = EditText(this).apply {
            setTextColor(Ui.TEXT); setHintTextColor(Ui.DIM); textSize = 13f
            setTypeface(android.graphics.Typeface.MONOSPACE)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            gravity = Gravity.TOP or Gravity.START
            background = Ui.round(Ui.SURFACE, 14, this@EditorActivity, Ui.BORDER)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setHorizontallyScrolling(false)
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(e: Editable?) { saveBtn.alpha = if (dirty) 1f else 0.4f }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        body.addView(ScrollView(this).apply { isFillViewport = true; addView(edit) },
            LinearLayout.LayoutParams(-1, 0, 1f).apply { leftMargin = dp(10); rightMargin = dp(10); bottomMargin = dp(6) })
        body.addView(symbolRow(), Ui.lp())
        page.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(page)

        thread {
            try {
                val t = GuestFs.readText(root, path)
                runOnUiThread {
                    if (t.text == null) { info.text = t.reason; info.setTextColor(Ui.WARN) }
                    else {
                        original = t.text; loaded = true
                        edit.setText(t.text)
                        info.visibility = View.GONE; body.visibility = View.VISIBLE
                        saveBtn.alpha = 0.4f
                    }
                }
            } catch (e: Exception) { runOnUiThread { info.text = "Cannot open: ${e.message}"; info.setTextColor(Ui.ERR) } }
        }
    }

    /** Punctuation a phone keyboard hides, so code can be edited without hunting for symbols. */
    private fun symbolRow(): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(8), dp(2), dp(8), dp(8)) }
        fun key(label: String, ins: String) = row.addView(
            Ui.chip(this, label, mono = true) {
                val s = edit.selectionStart.coerceAtLeast(0); val e = edit.selectionEnd.coerceAtLeast(0)
                edit.text.replace(minOf(s, e), maxOf(s, e), ins)
            }.apply { isFocusable = false; minHeight = dp(38); minWidth = dp(40) },
            Ui.lp(-2, -2).apply { rightMargin = dp(5) })
        key("Tab", "    "); key("{", "{"); key("}", "}"); key("(", "("); key(")", ")"); key("[", "["); key("]", "]")
        key("\"", "\""); key("'", "'"); key(";", ";"); key(":", ":"); key("=", "="); key("/", "/"); key("\\", "\\")
        key("#", "#"); key("$", "$"); key("<", "<"); key(">", ">"); key("|", "|"); key("&", "&"); key("_", "_"); key("~", "~")
        return HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; setBackgroundColor(Ui.BG); addView(row) }
    }

    private fun save(after: (() -> Unit)? = null) {
        if (!loaded || saving) return
        if (!dirty) { after?.invoke(); return }
        saving = true
        val text = edit.text.toString()
        thread {
            val err = try { GuestFs.writeText(root, path, text); null } catch (e: Exception) { e.message ?: "Could not save" }
            runOnUiThread {
                saving = false
                if (err != null) Toast.makeText(this, err, Toast.LENGTH_LONG).show()
                else {
                    original = text; saveBtn.alpha = if (dirty) 1f else 0.4f
                    Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
                    after?.invoke()
                }
            }
        }
    }

    override fun onBackPressed() {
        if (!dirty) { super.onBackPressed(); return }
        Ui.modal(this, "Save changes?", Ui.text(this, "\"${GuestFs.nameOf(path)}\" has changes that are not saved.", 14f, Ui.DIM),
            Ui.Btn("Cancel") { d -> d.dismiss() },
            Ui.Btn("Discard", danger = true) { d -> d.dismiss(); loaded = false; finish() },
            Ui.Btn("Save", primary = true) { d -> d.dismiss(); save { finish() } }).show()
    }
}

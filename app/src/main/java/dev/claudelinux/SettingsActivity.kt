package dev.claudelinux

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.ViewGroup
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.concurrent.thread

class SettingsActivity : Activity() {
    private fun dp(v: Int) = Ui.dp(this, v)
    private class M(val id: String, val free: Boolean)

    /** True while "OpenAI-compatible" is selected: the endpoint is then asked for /models instead of /v1/models. */
    private var openaiFmt = false

    private fun modelsUrl(base: String) =
        if (openaiFmt) base.trim().trimEnd('/') + "/models" else Config.cleanBase(base) + "/v1/models"

    private fun httpGet(u: String, key: String, mode: String): Pair<Int, String> {
        if (!u.startsWith("http://") && !u.startsWith("https://")) throw Exception("Base URL must start with http:// or https://")
        val conn = URL(u).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15000; conn.readTimeout = 30000
            conn.setRequestProperty("anthropic-version", "2023-06-01")
            conn.setRequestProperty("Accept", "application/json")
            if (key.isNotEmpty() && mode != "none") {
                if (mode == "token") conn.setRequestProperty("Authorization", "Bearer $key")
                else conn.setRequestProperty("x-api-key", key)
            }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            return Pair(code, body)
        } finally { conn.disconnect() }
    }

    private class Probe(val code: Int, val body: String, val ms: Long)

    private fun httpPost(u: String, key: String, mode: String, openai: Boolean, json: String): Probe {
        if (!u.startsWith("http://") && !u.startsWith("https://")) throw Exception("Base URL must start with http:// or https://")
        val conn = URL(u).openConnection() as HttpURLConnection
        val t0 = System.currentTimeMillis()
        try {
            conn.requestMethod = "POST"; conn.doOutput = true
            conn.connectTimeout = 15000; conn.readTimeout = 60000
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "application/json")
            if (!openai) conn.setRequestProperty("anthropic-version", "2023-06-01")
            if (key.isNotEmpty() && mode != "none") {
                if (openai || mode == "token") conn.setRequestProperty("Authorization", "Bearer $key")
                else conn.setRequestProperty("x-api-key", key)
            }
            conn.outputStream.use { it.write(json.toByteArray()) }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            return Probe(code, body, System.currentTimeMillis() - t0)
        } finally { conn.disconnect() }
    }

    /** Pulls the human-readable error out of Anthropic / OpenAI / Google error bodies. */
    private fun errMsg(body: String): String {
        val t = body.trim()
        try {
            val o = if (t.startsWith("[")) JSONArray(t).optJSONObject(0) else JSONObject(t)
            if (o != null) {
                val e = o.opt("error")
                if (e is JSONObject) return e.optString("message", e.toString())
                if (e is String) return e + (o.optString("message").let { if (it.isNotEmpty()) ": $it" else "" })
                if (o.has("message")) return o.optString("message")
            }
        } catch (_: Exception) {}
        return t.take(300)
    }

    /** Plain-language advice for the most common failures. */
    private fun adviceFor(code: Int, msg: String, openai: Boolean): String = when {
        code == 401 || code == 403 -> "The endpoint rejected the key. Check the key and the Authentication type (Bearer token vs x-api-key)."
        code == 404 && msg.contains("model", true) -> "The endpoint does not know this model id. Use Browse to pick a valid one."
        code == 404 -> if (openai) "Wrong address. Paste the full base exactly as another app uses it; the app adds /chat/completions."
                       else "Wrong address. Use the host only (no /v1). The gateway must serve /v1/messages."
        code == 400 && msg.contains("model", true) -> "The model id was refused. Use Browse to pick a valid one."
        code == 400 -> "The endpoint refused the request. Often a wrong model id or an API format mismatch."
        code == 402 -> "Payment or credits required on this account."
        code == 408 || code == 504 -> "The endpoint timed out. Try again or use a faster model."
        code == 413 -> "Request too large for this endpoint."
        code == 429 -> "Rate limit or quota reached. Wait a bit, or check your plan and credits."
        code in 500..599 -> "The provider had a server error. Usually temporary; try again."
        else -> ""
    }

    private fun exceptionAdvice(e: Exception): String = when (e) {
        is java.net.UnknownHostException -> "Host not found. Check the Base URL spelling and your internet connection."
        is java.net.SocketTimeoutException -> "Timed out. The endpoint did not answer in time."
        is java.net.ConnectException -> "Could not connect. Is the server running and the port right?"
        is javax.net.ssl.SSLException -> "TLS/SSL problem. Check https vs http and the certificate."
        else -> ""
    }

    /** Result of one stage of the connection test. */
    private class Step(val ok: Boolean?, val title: String, val detail: String)  // ok == null: warning

    /** Sends a 1-word request to [mdl] exactly as Claude Code would (via the format selected in settings). */
    private fun chatProbe(base: String, key: String, mode: String, openai: Boolean, mdl: String): Step {
        val label = "Message → $mdl"
        try {
            val msgs = JSONArray().put(JSONObject().put("role", "user").put("content", "Reply with the single word: ok"))
            val body = JSONObject().put("model", mdl).put("max_tokens", 32).put("messages", msgs).toString()
            val r: Probe
            if (openai) {
                val b = base.trim().trimEnd('/')
                var rr = httpPost("$b/chat/completions", key, mode, true, body)
                if (rr.code == 404 && !errMsg(rr.body).contains("model", true))
                    rr = httpPost("$b/v1/chat/completions", key, mode, true, body)
                r = rr
            } else r = httpPost(Config.cleanBase(base) + "/v1/messages", key, mode, false, body)
            if (r.code in 200..299) {
                val txt = try {
                    val o = JSONObject(r.body)
                    if (openai) o.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content", "") ?: ""
                    else o.optJSONArray("content")?.optJSONObject(0)?.optString("text", "") ?: ""
                } catch (_: Exception) { "" }
                val note = if (txt.isBlank()) "  (no text returned, the model may have only thought. Usually fine.)" else "  Reply: \"${txt.trim().take(40)}\""
                return Step(true, label, "HTTP ${r.code} in ${r.ms} ms.$note")
            }
            val m = errMsg(r.body); val adv = adviceFor(r.code, m, openai)
            return Step(false, label, "HTTP ${r.code}: ${m.ifEmpty { "(empty body)" }}" + (if (adv.isNotEmpty()) "\n→ $adv" else ""))
        } catch (e: Exception) {
            val adv = exceptionAdvice(e)
            return Step(false, label, (e.message ?: e.toString()) + (if (adv.isNotEmpty()) "\n→ $adv" else ""))
        }
    }

    private fun runFullTest(base: String, key: String, mode: String, mainModel: String, fastModel: String): List<Step> {
        val openai = openaiFmt
        val out = mutableListOf<Step>()
        out += Step(true, "Settings", "Format: ${if (openai) "OpenAI-compatible" else "Anthropic"}  ·  Auth: " +
            when (mode) { "none" -> "none"; "token" -> "Bearer token"; else -> "x-api-key" } +
            "  ·  Key: ${if (key.isEmpty()) "empty" else "set (${key.length} chars)"}")
        if (key.isEmpty() && mode != "none")
            out += Step(null, "Key", "No key entered but authentication is on. Most endpoints will answer 401.")

        // 1) model list (many gateways do not offer it, so a failure here is only a warning if the message test passes)
        var listStep: Step
        try {
            val t0 = System.currentTimeMillis()
            val (code, body) = httpGet(modelsUrl(base), key, mode)
            val ms = System.currentTimeMillis() - t0
            listStep = if (code in 200..299) {
                val n = try { val t = body.trim(); if (t.startsWith("[")) JSONArray(t).length() else { val o = JSONObject(t); (o.optJSONArray("data") ?: o.optJSONArray("models"))?.length() ?: 0 } } catch (_: Exception) { 0 }
                Step(true, "Reach endpoint (model list)", "HTTP $code in $ms ms" + if (n > 0) ", $n models." else ".")
            } else {
                val m = errMsg(body); val adv = adviceFor(code, m, openai)
                Step(false, "Reach endpoint (model list)", "HTTP $code: ${m.ifEmpty { "(empty body)" }}" + (if (adv.isNotEmpty()) "\n→ $adv" else ""))
            }
        } catch (e: Exception) {
            val adv = exceptionAdvice(e)
            listStep = Step(false, "Reach endpoint (model list)", (e.message ?: e.toString()) + (if (adv.isNotEmpty()) "\n→ $adv" else ""))
        }
        out += listStep

        // 2) real message with the main model (and the small model if different)
        if (mainModel.isBlank()) {
            out += Step(null, "Message", "No main model set. Enter one in Models, then test again. This is the step that catches most API errors.")
        } else {
            val first = chatProbe(base, key, mode, openai, mainModel)
            out += first
            if (fastModel.isNotBlank() && fastModel != mainModel) out += chatProbe(base, key, mode, openai, fastModel)
            // list failed but message works: downgrade the list step to a warning
            if (first.ok == true && listStep.ok == false) out[out.indexOf(listStep)] = Step(null, listStep.title, listStep.detail + "\nMessages still work, so you can ignore this (Browse will not work).")
        }
        return out
    }

    private fun fetchModels(base: String, key: String, mode: String): List<M> {
        fun zero(v: String) = v.toDoubleOrNull() == 0.0
        val out = LinkedHashMap<String, M>()
        var afterId: String? = null
        var useLimit = true
        for (page in 0 until 50) {
            val q = mutableListOf<String>()
            if (useLimit) q += "limit=1000"
            if (afterId != null) q += "after_id=" + URLEncoder.encode(afterId, "UTF-8")
            val u = modelsUrl(base) + (if (q.isNotEmpty()) "?" + q.joinToString("&") else "")
            var (code, body) = httpGet(u, key, mode)
            if (code in 400..499 && useLimit && page == 0) {
                useLimit = false
                val r = httpGet(modelsUrl(base), key, mode); code = r.first; body = r.second
            }
            if (code !in 200..299) throw Exception("HTTP $code: ${body.take(200)}")
            val t = body.trim()
            var more = false; var last = ""
            val arr: JSONArray = if (t.startsWith("[")) JSONArray(t) else {
                val o = JSONObject(t)
                more = o.optBoolean("has_more", false); last = o.optString("last_id", "")
                o.optJSONArray("data") ?: o.optJSONArray("models") ?: JSONArray()
            }
            for (i in 0 until arr.length()) {
                val item = arr.opt(i)
                var id: String; var free: Boolean
                if (item is JSONObject) {
                    id = item.optString("id", item.optString("name", ""))
                    val pr = item.optJSONObject("pricing")
                    free = pr != null && pr.has("prompt") && zero(pr.optString("prompt")) && zero(pr.optString("completion", "0"))
                } else { id = item?.toString() ?: ""; free = false }
                if (id.isEmpty()) continue
                if (isGoogle(base) && id.startsWith("models/")) id = id.removePrefix("models/")
                if (id.contains("free", ignoreCase = true)) free = true
                out[id] = M(id, free)
            }
            if (!more || last.isEmpty() || last == afterId) break
            afterId = last
        }
        return out.values.sortedWith(compareByDescending<M> { it.free }.thenBy { it.id.lowercase() })
    }

    private fun showPicker(models: List<M>, target: EditText) {
        val ctx = this
        val search = Ui.input(this, "", "Search ${models.size} models…")
        var shown: List<M> = models
        val lv = ListView(this).apply {
            divider = null; dividerHeight = 0
            selector = android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
            setOnTouchListener { v, _ -> v.parent.requestDisallowInterceptTouchEvent(true); false }
        }
        val adapter = object : BaseAdapter() {
            override fun getCount() = shown.size
            override fun getItem(i: Int): Any = shown[i]
            override fun getItemId(i: Int) = i.toLong()
            override fun getView(i: Int, cv: android.view.View?, p: ViewGroup?): android.view.View {
                val m = shown[i]
                val row = (cv as? LinearLayout) ?: LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(8), dp(11), dp(8), dp(11))
                    addView(Ui.badge(ctx, "FREE", Ui.OK), Ui.lp(-2, -2).apply { rightMargin = dp(8) })
                    addView(Ui.text(ctx, "", 13.5f, Ui.TEXT).apply {
                        setTypeface(android.graphics.Typeface.MONOSPACE); maxLines = 2
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                }
                row.getChildAt(0).visibility = if (m.free) android.view.View.VISIBLE else android.view.View.GONE
                (row.getChildAt(1) as TextView).text = m.id
                return row
            }
        }
        lv.adapter = adapter
        val empty = Ui.text(this, "No model matches. You can still type the id by hand.", 12.5f, Ui.DIM).apply { visibility = android.view.View.GONE }
        search.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString()?.trim() ?: ""
                shown = models.filter { it.id.contains(q, ignoreCase = true) }
                adapter.notifyDataSetChanged()
                empty.visibility = if (shown.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(Ui.text(this, "${models.count { it.free }} free · tap one to use it", 12f, Ui.DIM))
        box.addView(search, Ui.lp(top = 8, c = this))
        box.addView(empty, Ui.lp(top = 10, c = this))
        box.addView(lv, LinearLayout.LayoutParams(-1, dp(320)).apply { topMargin = dp(8) })
        val dlg = Ui.modal(this, "Choose a model", box, Ui.Btn("Cancel") { d -> d.dismiss() })
        lv.setOnItemClickListener { _, _, i, _ -> target.setText(shown[i].id); dlg.dismiss() }
        dlg.show()
    }

    private var dirty = false

    private companion object {
        const val GOOGLE_BASE = "https://generativelanguage.googleapis.com/v1beta/openai"
        fun isGoogle(u: String) = u.contains("generativelanguage.googleapis.com", ignoreCase = true)
    }

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun onBackPressed() {
        if (dirty) Ui.confirm(this, "Discard changes?", "You have unsaved changes on this screen.", "Discard", danger = true) { dirty = false; finish() }
        else super.onBackPressed()
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        // Nothing is preselected: a choice the user never made stays null and the dropdown shows "Select…".
        var authMode: String? = if (Config.has(this, "auth_mode")) Config.get(this, "auth_mode") else null
        var apiFormat: String? = if (Config.has(this, "api_format")) Config.get(this, "api_format") else null
        openaiFmt = apiFormat == "openai"
        var storage: String? = if (Config.has(this, "storage")) Config.get(this, "storage") else null
        var netMode: String? = if (Config.has(this, "net_mode")) Config.get(this, "net_mode") else null

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.BG) }
        val dirtyLabel = Ui.text(this, "✓ All changes saved", 12.5f, Ui.DIM)
        var heroUpdate: (() -> Unit)? = null
        fun mark() {
            dirty = true; dirtyLabel.text = "● Unsaved changes"; dirtyLabel.setTextColor(Ui.WARN)
            heroUpdate?.invoke()
        }
        fun EditText.watch() = addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { mark() }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        fun label(parent: LinearLayout, t: String, top: Int = 14) =
            parent.addView(Ui.text(this, t, 12f, Ui.DIM), Ui.lp(top = top, c = this))
        fun hint(parent: LinearLayout, t: String, top: Int = 6) =
            parent.addView(Ui.text(this, t, 11.5f, Ui.DIM).apply { setLineSpacing(0f, 1.1f) }, Ui.lp(top = top, c = this))
        fun divider(parent: LinearLayout) = parent.addView(Ui.divider(this), Ui.lp(h = 1, top = 14, c = this))

        /** A yes/no setting shown as a dropdown. Returns the dropdown so Save can flag it. */
        fun boolDd(parent: LinearLayout, title: String, sub: String, cur: Boolean?, yes: Ui.Opt, no: Ui.Opt,
                   top: Int = 14, onPick: (Boolean) -> Unit): Ui.Dropdown {
            val r = Ui.boolRow(this, title, sub, cur, yes, no) { v -> onPick(v); mark() }
            parent.addView(r.first, Ui.lp(top = top, c = this))
            return r.second
        }

        // ---------- header ----------
        root.addView(Ui.header(this, "Settings", "Endpoint, models and behavior") { onBackPressed() }.first, Ui.lp())

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(4), dp(16), dp(24)) }

        val hero = Ui.hero(this)
        col.addView(hero.view, Ui.lp(top = 6, c = this))
        col.addView(Ui.text(this, "Nothing is chosen for you. Open each dropdown and pick what you want. Anything you leave unselected uses a safe built-in behaviour, described under it.",
            12f, Ui.DIM).apply { setLineSpacing(0f, 1.1f) }, Ui.lp(top = 10, c = this))

        // ---------- connection ----------
        val conn = Ui.foldCard(this, "⇄", "Connection", "Anthropic or OpenAI-style gateways")

        val url = Ui.input(this, Config.get(this, "base_url"), "https://my-gateway.example.com")
        val key = Ui.input(this, Config.get(this, "api_key"), "leave empty if your endpoint has no auth", secret = true)

        val formatHint = Ui.text(this, "", 11.5f, Ui.DIM).apply { setLineSpacing(0f, 1.1f) }
        val urlHint = Ui.text(this, "", 11.5f, Ui.DIM).apply { setLineSpacing(0f, 1.1f) }
        val authHint = Ui.text(this, "", 11.5f, Ui.DIM).apply { setLineSpacing(0f, 1.1f) }
        fun refreshHints() {
            formatHint.text = when (apiFormat) {
                "openai" -> "For gateways that only offer the OpenAI chat API. The app translates Claude Code's requests for you."
                "anthropic" -> "For Anthropic and gateways that accept the Anthropic /v1/messages API."
                else -> "Required when a Base URL is set. Pick the API your endpoint speaks."
            }
            urlHint.text = if (isGoogle(url.text.toString())) "Google Gemini: get a free key at aistudio.google.com/apikey, paste it below and use Bearer token. Models look like gemini-2.5-pro or gemini-2.5-flash."
            else if (apiFormat == "openai")
                "Paste the full address exactly as another app uses it, for example https://host/functions/v1/gonka. The app adds /chat/completions."
            else "Host only. A trailing /v1 is removed for you."
            authHint.text = when (authMode) {
                "token" -> "Sends  Authorization: Bearer <key>  (ANTHROPIC_AUTH_TOKEN). Typical for OpenRouter and most gateways."
                "none" -> "No login. Claude gets a placeholder token, so an open endpoint works without a key."
                "key" -> "Sends  x-api-key: <key>  (ANTHROPIC_API_KEY). Typical for Anthropic's own API."
                else -> "Required when a Base URL is set. Pick how your endpoint expects the key."
            }
        }

        val formatDd = Ui.dropdown(this, "API format", listOf(
            Ui.Opt("anthropic", "Anthropic", "Anthropic and gateways with /v1/messages"),
            Ui.Opt("openai", "OpenAI-compatible", "Gateways that only offer chat/completions")
        ), apiFormat, "Select API format…") { apiFormat = it; openaiFmt = it == "openai"; mark(); refreshHints() }

        val authDd = Ui.dropdown(this, "Authentication", listOf(
            Ui.Opt("key", "x-api-key", "Header used by Anthropic's own API"),
            Ui.Opt("token", "Bearer token", "Authorization header, used by OpenRouter and most gateways"),
            Ui.Opt("none", "No authentication", "Open endpoint, no key needed")
        ), authMode, "Select authentication…") { authMode = it; mark(); refreshHints() }

        class Prov(val id: String, val name: String, val url: String, val auth: String, val sub: String, val fmt: String = "anthropic")
        val provs = listOf(
            Prov("anthropic", "Anthropic", "https://api.anthropic.com", "key", "Official API, x-api-key"),
            Prov("openrouter", "OpenRouter", "https://openrouter.ai/api", "token", "Bearer token, many models"),
            Prov("google", "Google Gemini", GOOGLE_BASE, "token", "Gemini API key from aistudio.google.com, Bearer token", "openai"),
            Prov("local", "Local gateway", "http://127.0.0.1:4000", "none", "Runs on this phone, no key")
        )
        fun providerFor(u: String): String? {
            val cur = Config.cleanBase(u)
            if (cur.isEmpty()) return null
            return provs.firstOrNull { Config.cleanBase(it.url) == cur }?.id ?: "custom"
        }
        val provDd = Ui.dropdown(this, "Provider",
            provs.map { Ui.Opt(it.id, it.name, it.sub) } + Ui.Opt("custom", "Custom endpoint", "Your own gateway or proxy address"),
            providerFor(url.text.toString()), "Select provider…") { id ->
            val p = provs.firstOrNull { it.id == id }
            if (p != null) {
                url.setText(p.url)
                authMode = p.auth; authDd.select(p.auth)
                apiFormat = p.fmt; openaiFmt = p.fmt == "openai"; formatDd.select(p.fmt)
                mark(); refreshHints()
            } else url.requestFocus()
        }
        refreshHints()

        label(conn, "Provider", 14)
        conn.addView(provDd, Ui.lp(top = 6, c = this))
        hint(conn, "Picking one fills the address, authentication and format. You can still edit them.")

        label(conn, "API format  *")
        conn.addView(formatDd, Ui.lp(top = 6, c = this))
        conn.addView(formatHint, Ui.lp(top = 6, c = this))

        label(conn, "Base URL")
        conn.addView(url, Ui.lp(top = 6, c = this))
        conn.addView(urlHint, Ui.lp(top = 6, c = this))
        url.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { mark(); provDd.select(providerFor(s?.toString() ?: "")); refreshHints() }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })

        label(conn, "Authentication  *")
        conn.addView(authDd, Ui.lp(top = 6, c = this))
        conn.addView(authHint, Ui.lp(top = 6, c = this))

        label(conn, "API key / token")
        var keyShown = false
        val keyRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        keyRow.addView(key, LinearLayout.LayoutParams(0, -2, 1f))
        val eye = Ui.chip(this, "Show") {}
        eye.minWidth = dp(64)
        eye.setOnClickListener {
            keyShown = !keyShown
            key.inputType = if (keyShown) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            key.setSelection(key.text.length)
            eye.text = if (keyShown) "Hide" else "Show"
        }
        keyRow.addView(eye, Ui.lp(-2, -2).apply { leftMargin = dp(8) })
        conn.addView(keyRow, Ui.lp(top = 6, c = this))
        key.watch()

        val status = Ui.text(this, "", 13f, Ui.DIM)
        var modelRef: EditText? = null; var fastRef: EditText? = null
        var testing = false
        conn.addView(Ui.ghost(this, "Test connection") {
            if (testing) return@ghost
            if (url.text.isBlank()) { status.text = "Enter the Base URL first"; status.setTextColor(Ui.ERR); return@ghost }
            val m = authMode
            if (m == null) { authDd.flagMissing(true); status.text = "Choose an authentication type first"; status.setTextColor(Ui.ERR); return@ghost }
            if (apiFormat == null) { formatDd.flagMissing(true); status.text = "Choose the API format first"; status.setTextColor(Ui.ERR); return@ghost }
            testing = true
            status.text = "Testing endpoint and sending a small message…"; status.setTextColor(Ui.DIM)
            val u = url.text.toString(); val k = key.text.toString().trim()
            val mm = modelRef?.text?.toString()?.trim() ?: ""; val fm = fastRef?.text?.toString()?.trim() ?: ""
            thread {
                val steps = try { runFullTest(u, k, m, mm, fm) } catch (e: Exception) { listOf(Step(false, "Test", e.message ?: e.toString())) }
                val bad = steps.count { it.ok == false }; val warn = steps.count { it.ok == null }
                val (txt, colr) = when {
                    bad > 0 -> Pair("✗ $bad check${if (bad > 1) "s" else ""} failed. Tap Test connection to retry; details below.", Ui.ERR)
                    warn > 0 -> Pair("✓ Works, with $warn note${if (warn > 1) "s" else ""}.", Ui.OK)
                    else -> Pair("✓ All checks passed. Claude Code should work with these settings.", Ui.OK)
                }
                runOnUiThread {
                    testing = false
                    status.text = txt; status.setTextColor(colr)
                    val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    for (st in steps) {
                        val sym = when (st.ok) { true -> "✓"; false -> "✗"; null -> "!" }
                        val sc = when (st.ok) { true -> Ui.OK; false -> Ui.ERR; null -> Ui.DIM }
                        box.addView(Ui.text(this, "$sym  ${st.title}", 14f, sc, true), Ui.lp(top = 12, c = this))
                        box.addView(Ui.text(this, st.detail, 12.5f, Ui.DIM).apply { setLineSpacing(0f, 1.15f); setTextIsSelectable(true) }, Ui.lp(top = 3, c = this))
                    }
                    Ui.modal(this, "Connection test", box,
                        Ui.Btn("Copy") { _ ->
                            val all = steps.joinToString("\n\n") { "${when (it.ok) { true -> "OK"; false -> "FAIL"; null -> "NOTE" }}: ${it.title}\n${it.detail}" }
                            (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                                .setPrimaryClip(android.content.ClipData.newPlainText("connection test", all))
                            Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
                        },
                        Ui.Btn("Close", primary = true) { d -> d.dismiss() }).show()
                }
            }
        }, Ui.lp(top = 16, c = this))
        conn.addView(status, Ui.lp(top = 8, c = this))
        col.addView(conn, Ui.lp(top = 14, c = this))

        // ---------- models ----------
        val mc = Ui.foldCard(this, "◆", "Models", "Pick from your endpoint or type an id")
        fun modelRow(input: EditText) {
            val r = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            r.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
            r.addView(Ui.chip(this, "Browse") {
                val m = authMode
                if (m == null) {
                    authDd.flagMissing(true)
                    Toast.makeText(this, "Choose an authentication type first", Toast.LENGTH_SHORT).show()
                } else fetch(url, key, m, input)
            }, Ui.lp(-2, -2).apply { leftMargin = dp(8) })
            mc.addView(r, Ui.lp(top = 6, c = this))
        }
        label(mc, "Main model", 12)
        val model = Ui.input(this, Config.get(this, "model"), "model id from your gateway")
        modelRow(model); model.watch(); modelRef = model
        label(mc, "Small / fast model  (optional, defaults to main)")
        val fast = Ui.input(this, Config.get(this, "fast_model"), "used for background tasks")
        modelRow(fast); fast.watch(); fastRef = fast

        val limits = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val c1 = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val c2 = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val ctxField = Ui.input(this, Config.get(this, "context"), "200000")
        ctxField.inputType = InputType.TYPE_CLASS_NUMBER; ctxField.watch()
        val maxOut = Ui.input(this, Config.get(this, "max_output"), "default")
        maxOut.inputType = InputType.TYPE_CLASS_NUMBER; maxOut.watch()
        c1.addView(Ui.text(this, "Context window", 12f, Ui.DIM)); c1.addView(ctxField, Ui.lp(top = 6, c = this))
        c2.addView(Ui.text(this, "Max output", 12f, Ui.DIM)); c2.addView(maxOut, Ui.lp(top = 6, c = this))
        limits.addView(c1, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6) })
        limits.addView(c2, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(6) })
        mc.addView(limits, Ui.lp(top = 14, c = this))
        hint(mc, "Tokens, both optional. Set the context window if your model is not 200k, so auto-compact uses the right size.")
        col.addView(mc, Ui.lp(top = 14, c = this))

        heroUpdate = {
            val u = url.text.toString().trim()
            val h = try { java.net.URI(Config.cleanBase(u)).host } catch (_: Exception) { null }
            val m = model.text.toString().trim()
            val ok = u.isNotEmpty() || key.text.isNotBlank()
            hero.glyph.text = if (ok) "⚡" else "!"
            hero.glyph.background = Ui.round(if (ok) Ui.ACCENT else Ui.WARN, 26, this)
            hero.title.text = if (ok) (h ?: "Default endpoint") else "Set up your endpoint"
            hero.sub.text = if (ok) listOfNotNull(if (apiFormat == "openai") "OpenAI format" else null,
                when (authMode) { "none" -> "No auth"; "token" -> "Bearer token"; "key" -> "x-api-key"; else -> "auth not chosen" },
                m.ifEmpty { "no model chosen yet" }).joinToString("  ·  ") else "Pick a provider below and add a key to get started"
        }
        heroUpdate?.invoke()

        // ---------- provider presets ----------
        val presetCard = Ui.foldCard(this, "★", "Presets", "Switch provider in one tap", open = false)
        val presetList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun curPreset(name: String) = Config.Preset(name, url.text.toString().trim(), key.text.toString().trim(), authMode ?: "",
            model.text.toString().trim(), fast.text.toString().trim(), apiFormat ?: "")
        fun renderPresets() {
            presetList.removeAllViews()
            val l = Config.presets(this)
            if (l.isEmpty()) hint(presetList, "No presets yet. Tap Add preset, or fill in the connection above and tap Save current as preset.", 8)
            for (p in l) {
                val h = try { java.net.URI(Config.cleanBase(p.url)).host } catch (_: Exception) { null }
                val sub = listOfNotNull(h ?: p.url.ifEmpty { "no URL" }, p.model.ifEmpty { null }, if (p.key.isNotEmpty()) "key saved" else "no key").joinToString("  ·  ")
                presetList.addView(Ui.navRow(this, "◆", p.name, sub) {
                    Ui.modal(this, p.name, Ui.text(this, sub, 13.5f, Ui.DIM),
                        Ui.Btn("Delete", danger = false) { d ->
                            d.dismiss()
                            Ui.confirm(this, "Delete preset?", p.name, "Delete", danger = true) { Config.deletePreset(this, p.name); renderPresets() }
                        },
                        Ui.Btn("Overwrite") { d -> d.dismiss(); Config.upsertPreset(this, curPreset(p.name)); renderPresets(); Toast.makeText(this, "Preset updated", Toast.LENGTH_SHORT).show() },
                        Ui.Btn("Use", primary = true) { d ->
                            d.dismiss()
                            url.setText(p.url); key.setText(p.key)
                            authMode = p.auth.ifEmpty { null }; authDd.select(authMode)
                            if (p.format.isNotEmpty()) { apiFormat = p.format; openaiFmt = p.format == "openai"; formatDd.select(apiFormat) }
                            model.setText(p.model); fast.setText(p.fast)
                            if (isGoogle(p.url)) { apiFormat = "openai"; openaiFmt = true; formatDd.select("openai") }
                            refreshHints(); mark()
                            Toast.makeText(this, "Loaded ${p.name}. Tap Save to apply.", Toast.LENGTH_SHORT).show()
                        }
                    ).show()
                }, Ui.lp(top = 4, c = this))
            }
        }
        presetCard.addView(presetList, Ui.lp(top = 6, c = this))
        presetCard.addView(Ui.ghost(this, "＋ Add preset") {
            val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val fName = Ui.input(this, "", "Name, e.g. OpenRouter free", plain = true)
            val fUrl = Ui.input(this, "https://", "Base URL")
            val fKey = Ui.input(this, "", "API key (optional)", secret = true)
            val fModel = Ui.input(this, "", "Model (optional)")
            val fFast = Ui.input(this, "", "Small / fast model (optional)")
            var pAuth: String? = null
            var pFmt: String? = null
            val pAuthDd = Ui.dropdown(this, "Authentication", listOf(
                Ui.Opt("key", "x-api-key"), Ui.Opt("token", "Bearer token"), Ui.Opt("none", "No authentication")
            ), null, "Authentication (optional)") { pAuth = it }
            val pFmtDd = Ui.dropdown(this, "API format", listOf(
                Ui.Opt("anthropic", "Anthropic"), Ui.Opt("openai", "OpenAI-compatible")
            ), null, "API format (optional)") { pFmt = it }
            box.addView(Ui.text(this, "Creates a preset directly. It does not change your current connection until you tap Use on it and Save.", 13f, Ui.DIM))
            for (f in listOf(fName, fUrl, fKey, fModel, fFast)) box.addView(f, Ui.lp(top = 10, c = this))
            box.addView(pAuthDd, Ui.lp(top = 10, c = this))
            box.addView(pFmtDd, Ui.lp(top = 10, c = this))
            Ui.modal(this, "Add preset", box,
                Ui.Btn("Cancel") { d -> d.dismiss() },
                Ui.Btn("Add", primary = true) { d ->
                    val n = fName.text.toString().trim(); val u = fUrl.text.toString().trim()
                    if (n.isEmpty()) { Toast.makeText(this, "Give the preset a name", Toast.LENGTH_SHORT).show(); return@Btn }
                    if (!u.startsWith("http://") && !u.startsWith("https://")) { Toast.makeText(this, "Base URL must start with http:// or https://", Toast.LENGTH_LONG).show(); return@Btn }
                    Config.upsertPreset(this, Config.Preset(n, u, fKey.text.toString().trim(), pAuth ?: "", fModel.text.toString().trim(), fFast.text.toString().trim(), pFmt ?: ""))
                    renderPresets(); d.dismiss()
                    Toast.makeText(this, "Preset added", Toast.LENGTH_SHORT).show()
                }).show()
        }, Ui.lp(top = 12, c = this))
        presetCard.addView(Ui.ghost(this, "Save current as preset") {
            if (url.text.isBlank()) { Toast.makeText(this, "Enter the Base URL first", Toast.LENGTH_SHORT).show(); return@ghost }
            val hostName = try { java.net.URI(Config.cleanBase(url.text.toString())).host } catch (_: Exception) { null }
            val nameField = Ui.input(this, hostName ?: "", "Preset name, e.g. OpenRouter work", plain = true)
            val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            box.addView(Ui.text(this, "Saves the Base URL, key, authentication type, API format and both models. A preset with the same name is replaced.", 13f, Ui.DIM))
            box.addView(nameField, Ui.lp(top = 12, c = this))
            Ui.modal(this, "Save preset", box,
                Ui.Btn("Cancel") { d -> d.dismiss() },
                Ui.Btn("Save", primary = true) { d ->
                    val n = nameField.text.toString().trim()
                    if (n.isEmpty()) { Toast.makeText(this, "Give the preset a name", Toast.LENGTH_SHORT).show(); return@Btn }
                    Config.upsertPreset(this, curPreset(n)); renderPresets(); d.dismiss()
                    Toast.makeText(this, "Preset saved", Toast.LENGTH_SHORT).show()
                }).show()
        }, Ui.lp(top = 8, c = this))
        hint(presetCard, "Presets are stored in app-private preferences, like your API key. Using one only fills the fields above; Save applies it.", 8)
        renderPresets()
        col.addView(presetCard, Ui.lp(top = 14, c = this))

        // ---------- AI prompt ----------
        var promptOn: Boolean? = Config.boolOrNull(this, "prompt_on")
        var promptAsk: Boolean? = Config.boolOrNull(this, "prompt_ask")
        val pc = Ui.foldCard(this, "✦", "AI prompt", "Your own instructions, added to Claude's system prompt")
        val promptBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val promptField = Ui.input(this, Config.get(this, "prompt_text"),
            "e.g. Always answer in simple English. Explain your plan before editing files. Keep replies short.", multiline = true)
        promptField.minLines = 6; promptField.watch()
        boolDd(pc, "Custom prompt", "Your text stays saved when it is not used. If you do not choose, no prompt is added.", promptOn,
            Ui.Opt("y", "Use my prompt"), Ui.Opt("n", "Do not use a prompt"), top = 12) { promptOn = it; Ui.show(promptBox, it) }
        label(promptBox, "Prompt text", 12)
        promptBox.addView(promptField, Ui.lp(top = 6, c = this))
        divider(promptBox)
        boolDd(promptBox, "When a new session starts", "Choose per session whether to use the prompt, or always use it. If you do not choose, you are asked each time.", promptAsk,
            Ui.Opt("y", "Ask me each time", "Shows the prompt so you can edit it for that session"), Ui.Opt("n", "Always use it", "No question, the saved prompt is used"), top = 12) { promptAsk = it }
        hint(promptBox, "Applies to sessions you open afterwards, including resumed chats. It is added on top of Claude Code's own instructions, not instead of them.", 10)
        Ui.show(promptBox, promptOn == true)
        pc.addView(promptBox, Ui.lp())
        col.addView(pc, Ui.lp(top = 14, c = this))

        // ---------- system prompt (replaces the built-in one) ----------
        var sysOn: Boolean? = Config.boolOrNull(this, "sys_on")
        var sysNone: Boolean? = Config.boolOrNull(this, "sys_none")
        val sc = Ui.foldCard(this, "⌘", "System prompt", "Replaces Claude Code's built-in system prompt")
        val sysBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val sysField = Ui.input(this, Config.get(this, "sys_text"),
            "Full system prompt text. Use Load Claude Code default to start from the real one.", multiline = true)
        sysField.minLines = 8; sysField.maxLines = 18; sysField.watch()
        boolDd(sc, "Built-in system prompt", "Removing it also ignores the replacement text below. Your AI prompt is separate and still works. Claude loses its tool guidance and may work worse. If you do not choose, Claude Code keeps its own.", sysNone,
            Ui.Opt("y", "Remove it entirely", "Claude gets no system prompt"), Ui.Opt("n", "Keep Claude Code's own"), top = 12) { sysNone = it }
        divider(sc)
        boolDd(sc, "Replacement text", "Your text stays saved when it is not used. If you do not choose, Claude Code uses its own prompt.", sysOn,
            Ui.Opt("y", "Replace with my text"), Ui.Opt("n", "Use Claude Code's own"), top = 12) { sysOn = it; Ui.show(sysBox, it) }
        label(sysBox, "System prompt text", 12)
        sysBox.addView(sysField, Ui.lp(top = 6, c = this))
        val sysBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        sysBtns.addView(Ui.chip(this, "Load Claude Code default") {
            val d = Config.readDefaultSystem(this)
            if (d == null) {
                Ui.modal(this, "Nothing extracted yet",
                    Ui.text(this, "Open the main screen, tap ⋮ → Extract Claude Code's system prompt, wait for it to finish, then come back and tap this again.", 13.5f, Ui.DIM),
                    Ui.Btn("OK", primary = true) { x -> x.dismiss() }).show()
            } else {
                fun load() { sysField.setText(d); sysField.setSelection(0); mark() }
                if (sysField.text.isBlank()) load()
                else Ui.confirm(this, "Replace your text?", "This overwrites the text in the box with Claude Code's default prompt.", "Replace", danger = true) { load() }
            }
        })
        sysBtns.addView(Ui.chip(this, "Clear") { sysField.setText("") }, Ui.lp(-2, -2).apply { leftMargin = dp(8) })
        sysBox.addView(sysBtns, Ui.lp(top = 10, c = this))
        hint(sysBox, "Applies to new sessions via --system-prompt. A very short prompt removes Claude Code's tool guidance, so edit the default instead of starting empty. The AI prompt above is still added on top.", 10)
        Ui.show(sysBox, sysOn == true)
        sc.addView(sysBox, Ui.lp())
        col.addView(sc, Ui.lp(top = 14, c = this))

        // ---------- behavior ----------
        val bc = Ui.foldCard(this, "◉", "Behavior", "Permissions, keyboard and telemetry")
        var yoloOn: Boolean? = Config.boolOrNull(this, "yolo")
        boolDd(bc, "Permission prompts", "Never ask auto-approves every command and edit. Claude can then change or delete anything it can reach, including /sdcard if enabled. If you do not choose, Claude asks.", yoloOn,
            Ui.Opt("y", "Never ask me", "Auto-approve everything"), Ui.Opt("n", "Ask before acting", "Claude's normal prompts"), top = 12) { yoloOn = it }
        divider(bc)
        // Bypass rules: pre-approve single kinds of action, each with its own dropdown.
        bc.addView(Ui.text(this, "Bypass rules", 14f, Ui.TEXT, true), Ui.lp(top = 14, c = this))
        hint(bc, "Choose what Claude may do without asking. Anything you leave unselected still asks. Not needed when you chose Never ask me.", 4)
        val bypassState = Config.bypassRules.associate { it.key to Config.boolOrNull(this, it.key) }.toMutableMap()
        for (r in Config.bypassRules) {
            boolDd(bc, r.title, r.sub, bypassState[r.key], Ui.Opt("y", "Allow without asking"), Ui.Opt("n", "Ask me each time"), top = 12) { bypassState[r.key] = it }
        }
        divider(bc)
        var rawOn: Boolean? = Config.boolOrNull(this, "raw_keys")
        boolDd(bc, "Typing mode", "Text box shows a message field above the keys. Raw keys hides it and your keyboard types straight into the terminal. If you do not choose, the text box is used.", rawOn,
            Ui.Opt("y", "Raw keys", "Keyboard goes straight to the terminal"), Ui.Opt("n", "Text box", "Type in a message field"), top = 12) { rawOn = it }
        divider(bc)
        var leanOn: Boolean? = Config.boolOrNull(this, "lean")
        boolDd(bc, "Telemetry and update checks", "Turning them off is recommended for custom endpoints. If you do not choose, they are turned off.", leanOn,
            Ui.Opt("y", "Turn off", "Recommended"), Ui.Opt("n", "Leave on"), top = 12) { leanOn = it }
        col.addView(bc, Ui.lp(top = 14, c = this))

        // ---------- phone storage ----------
        val stc = Ui.foldCard(this, "⌂", "Phone storage", "Expose phone files to Claude as /sdcard")
        val sstatus = Ui.text(this, "", 12f, Ui.DIM)
        fun refreshStorage() {
            val ok = Linux.storageGranted(this)
            sstatus.text = when (storage) {
                null -> "Not chosen yet. Until you choose, Claude cannot see your phone files."
                "off" -> "Claude cannot see your phone files."
                "downloads" -> if (ok) "✓ Permission granted. Claude can use your Download folder at /sdcard/." else "Recommended. Android will ask for file access when you tap Save."
                else -> if (ok) "⚠ Permission granted. Claude can edit or delete anything on your phone." else "⚠ Claude can edit or delete anything. Android will ask for file access when you tap Save."
            }
            sstatus.setTextColor(when { storage == "all" -> Ui.WARN; storage == "downloads" && ok -> Ui.OK; else -> Ui.DIM })
        }
        label(stc, "Access level", 12)
        stc.addView(Ui.dropdown(this, "Phone storage access", listOf(
            Ui.Opt("off", "Off", "Claude cannot see your phone files"),
            Ui.Opt("downloads", "Downloads folder only", "Recommended: only /sdcard/Download"),
            Ui.Opt("all", "All files", "Claude can edit or delete anything on the phone")
        ), storage, "Select access level…") { storage = it; mark(); refreshStorage() }, Ui.lp(top = 6, c = this))
        stc.addView(sstatus, Ui.lp(top = 8, c = this))
        refreshStorage()
        col.addView(stc, Ui.lp(top = 14, c = this))
        storageRefresh = { refreshStorage() }
        storagePick = { storage ?: "off" }

        // ---------- token-saving proxy ----------
        var proxyOn: Boolean? = Config.boolOrNull(this, "proxy_on")
        val pxc = Ui.foldCard(this, "◈", "Token-saving proxy", "Caches repeated requests, merges duplicates, trims old history")
        val pxBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        boolDd(pxc, "Proxy",
            "Starts inside Linux with each new Claude session (tab shows ◈). The first start installs Python packages and needs internet. If it cannot start, Claude uses your API directly. If you do not choose, it stays off.",
            proxyOn, Ui.Opt("y", "On", "Cache and trim requests"), Ui.Opt("n", "Off"), top = 10) { proxyOn = it; Ui.show(pxBox, it) }
        label(pxBox, "Cache lifetime in seconds (0 = no cache)")
        val pxTtl = Ui.input(this, ProxyMgr.ttl(this), "3600")
        pxTtl.inputType = InputType.TYPE_CLASS_NUMBER; pxTtl.watch()
        pxBox.addView(pxTtl, Ui.lp(top = 6, c = this))
        label(pxBox, "Max history tokens (0 = never trim)")
        val pxHist = Ui.input(this, ProxyMgr.maxHistory(this), "60000")
        pxHist.inputType = InputType.TYPE_CLASS_NUMBER; pxHist.watch()
        pxBox.addView(pxHist, Ui.lp(top = 6, c = this))
        hint(pxBox, "Past this size the oldest messages are dropped, so Claude forgets them. Keep it well below your model's context window, or use 0.")
        pxBox.addView(Ui.ghost(this, "Show proxy stats") { ProxyMgr.showStats(this) }, Ui.lp(top = 12, c = this))
        Ui.show(pxBox, proxyOn == true)
        pxc.addView(pxBox, Ui.lp(c = this))
        col.addView(pxc, Ui.lp(top = 14, c = this))

        // ---------- network ----------
        val nc = Ui.foldCard(this, "◎", "Network access", "What Claude's Linux can reach on the internet")
        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val netAllow = Ui.input(this, Config.get(this, "net_allow", NetProxy.COMMON.joinToString("\n")), "github.com\npypi.org", multiline = true)
        netAllow.watch()
        fun addDomain(d: String) {
            val have = netAllow.text.toString().lines().mapNotNull { NetProxy.normalize(it) }.toSet()
            if (d !in have) {
                val t = netAllow.text.toString().trimEnd()
                netAllow.setText(if (t.isEmpty()) d else "$t\n$d")
            }
        }
        label(listBox, "Allowed domains, one per line (subdomains included)", 12)
        listBox.addView(netAllow, Ui.lp(top = 6, c = this))
        listBox.addView(Ui.ghost(this, "+ Add common package sites") { NetProxy.COMMON.forEach { addDomain(it) } }, Ui.lp(top = 8, c = this))
        val blockedLabel = Ui.text(this, "Recently blocked (tap to allow)", 12f, Ui.DIM)
        val blockedRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listBox.addView(blockedLabel, Ui.lp(top = 14, c = this))
        listBox.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(blockedRow) }, Ui.lp(top = 6, c = this))
        fun refreshBlocked() {
            blockedRow.removeAllViews()
            val l = NetProxy.recentBlocked()
            Ui.show(blockedLabel, l.isNotEmpty())
            for (h in l.take(12)) blockedRow.addView(Ui.chip(this, h, mono = true) { addDomain(h); Toast.makeText(this, "Added $h", Toast.LENGTH_SHORT).show() },
                Ui.lp(-2, -2).apply { rightMargin = dp(6) })
        }
        val nstatus = Ui.text(this, "", 12f, Ui.DIM)
        fun refreshNet() {
            Ui.show(listBox, netMode == "custom")
            nstatus.text = when (netMode) {
                "custom" -> "Your API endpoint is always allowed. A blocked site shows a clear 403 message."
                "off" -> "Claude can only talk to your API endpoint. Installing packages or cloning repos will fail."
                "all" -> "No restrictions."
                else -> "Not chosen yet. Until you choose, there are no restrictions."
            }
            if (netMode == "custom") refreshBlocked()
        }
        label(nc, "Internet access", 12)
        nc.addView(Ui.dropdown(this, "Internet access", listOf(
            Ui.Opt("all", "Allow all", "No restrictions"),
            Ui.Opt("custom", "Allow list", "Only the sites you list"),
            Ui.Opt("off", "Only my API", "Block everything else")
        ), netMode, "Select internet access…") { netMode = it; mark(); refreshNet() }, Ui.lp(top = 6, c = this))
        nc.addView(nstatus, Ui.lp(top = 8, c = this))
        nc.addView(listBox, Ui.lp(top = 4, c = this))
        refreshNet()
        hint(nc, "Applies to sessions you open afterwards. The first-time install always has full access. A guardrail for normal tools (npm, pip, apk, git, curl), not a firewall.", 10)
        col.addView(nc, Ui.lp(top = 14, c = this))
        netRefresh = { if (netMode == "custom") refreshBlocked() }

        // ---------- chats ----------
        val chatCard = Ui.foldCard(this, "›_", "Chats", "Export a chat to a file and import it later to continue", open = false)
        chatCard.addView(Ui.ghost(this, "Export / import chats") { startActivity(Intent(this, ChatsActivity::class.java)) }, Ui.lp(top = 10, c = this))
        col.addView(chatCard, Ui.lp(top = 14, c = this))

        // ---------- MCP ----------
        val mcpCard = Ui.foldCard(this, "☰", "MCP servers", "Extra tools for Claude: docs, memory, GitHub, files…", open = false)
        val mcpStatus = Ui.text(this, "", 12.5f, Ui.DIM)
        mcpCard.addView(mcpStatus, Ui.lp(top = 8, c = this))
        mcpCard.addView(Ui.ghost(this, "Manage MCP servers") { startActivity(Intent(this, McpActivity::class.java)) }, Ui.lp(top = 10, c = this))
        col.addView(mcpCard, Ui.lp(top = 14, c = this))
        mcpRefresh = {
            val n = Mcp.enabledCount(this); val total = Mcp.load(this).size
            mcpStatus.text = if (total == 0) "No servers added yet" else "$n of $total enabled. They are added to new Claude sessions."
            mcpStatus.setTextColor(if (n > 0) Ui.OK else Ui.DIM)
        }
        mcpRefresh?.invoke()

        // ---------- tools ported from Taixu ----------
        val devCard = Ui.foldCard(this, "▦", "Developer tools", "Android, Flutter, Rust, JADX, wireless ADB, logcat", open = false)
        devCard.addView(Ui.ghost(this, "Open developer tools") { startActivity(Intent(this, DevToolsActivity::class.java)) }, Ui.lp(top = 10, c = this))
        col.addView(devCard, Ui.lp(top = 14, c = this))

        val distroCard = Ui.foldCard(this, "◐", "Linux systems and folders", "Install more distros, switch, bind phone folders", open = false)
        distroCard.addView(Ui.text(this, "Alpine, Debian, Ubuntu, Kali, Arch, Fedora, AlmaLinux, Rocky, openSUSE, Manjaro.", 12.5f, Ui.DIM), Ui.lp(top = 8, c = this))
        distroCard.addView(Ui.ghost(this, "Manage systems and folders") { startActivity(Intent(this, DistroActivity::class.java)) }, Ui.lp(top = 10, c = this))
        col.addView(distroCard, Ui.lp(top = 14, c = this))

        val backupCard = Ui.foldCard(this, "⤒", "Backup and profiles", "ZIP backup, restore, model profile import and export", open = false)
        backupCard.addView(Ui.ghost(this, "Open backup and profiles") { startActivity(Intent(this, BackupActivity::class.java)) }, Ui.lp(top = 10, c = this))
        col.addView(backupCard, Ui.lp(top = 14, c = this))

        // ---------- advanced (collapsible) ----------
        val ac = Ui.foldCard(this, "⚙", "Advanced", "Starting folder and extra environment variables", open = false)
        val workDir = Ui.input(this, Config.get(this, "work_dir", "/root/work"), "/root/work"); workDir.watch()
        val extra = Ui.input(this, Config.get(this, "extra_env"), "API_TIMEOUT_MS=600000", multiline = true); extra.watch()
        label(ac, "Starting folder for Claude (inside Linux)", 14)
        ac.addView(workDir, Ui.lp(top = 6, c = this))
        label(ac, "Extra environment variables (KEY=VALUE per line)")
        ac.addView(extra, Ui.lp(top = 6, c = this))
        ac.expand(extra.text.isNotBlank() || workDir.text.toString().trim().trimEnd('/') != "/root/work")
        col.addView(ac, Ui.lp(top = 14, c = this))
        col.addView(Ui.text(this, "Changes apply to sessions you open afterwards.", 12f, Ui.DIM).apply { gravity = Gravity.CENTER }, Ui.lp(top = 16, c = this))

        root.addView(ScrollView(this).apply {
            isFillViewport = true; isVerticalScrollBarEnabled = false
            addView(col, ViewGroup.LayoutParams(-1, -2))
        }, LinearLayout.LayoutParams(-1, 0, 1f))

        // ---------- fixed save bar ----------
        root.addView(Ui.divider(this), Ui.lp(h = 1))
        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(Ui.SURFACE)
            setPadding(dp(16), dp(10), dp(16), dp(12))
        }
        bar.addView(dirtyLabel, LinearLayout.LayoutParams(0, -2, 1f))
        bar.addView(Ui.primary(this, "Save") {
            val u = url.text.toString().trim()
            val k = key.text.toString().trim()
            if (u.isNotEmpty() && !u.startsWith("http://") && !u.startsWith("https://")) {
                Toast.makeText(this, "Base URL must start with http:// or https://", Toast.LENGTH_LONG).show()
                url.requestFocus()
                return@primary
            }
            // A connection needs both choices made by the user; nothing is picked for them.
            if (u.isNotEmpty() || k.isNotEmpty()) {
                var missing = false
                if (apiFormat == null) { formatDd.flagMissing(true); missing = true }
                if (authMode == null) { authDd.flagMissing(true); missing = true }
                if (missing) {
                    Toast.makeText(this, "Choose the API format and authentication first (marked *)", Toast.LENGTH_LONG).show()
                    conn.expand(true)
                    return@primary
                }
            }
            Config.put(this, "base_url", u)
            Config.put(this, "api_key", k)
            authMode?.let { Config.put(this, "auth_mode", it) }
            apiFormat?.let { Config.put(this, "api_format", it) }
            Config.put(this, "model", model.text.toString().trim())
            Config.put(this, "fast_model", fast.text.toString().trim())
            Config.put(this, "context", ctxField.text.toString().filter { it.isDigit() })
            Config.put(this, "max_output", maxOut.text.toString().filter { it.isDigit() })
            Config.put(this, "extra_env", extra.text.toString())
            val wd = workDir.text.toString().trim().trimEnd('/')
            Config.put(this, "work_dir", if (wd.startsWith("/") && wd.length > 1) wd else "/root/work")
            leanOn?.let { Config.putBool(this, "lean", it) }
            rawOn?.let { Config.putBool(this, "raw_keys", it) }
            storage?.let { Config.put(this, "storage", it) }
            netMode?.let { Config.put(this, "net_mode", it) }
            yoloOn?.let { Config.putBool(this, "yolo", it) }
            for ((bk, bv) in bypassState) bv?.let { Config.putBool(this, bk, it) }
            promptOn?.let { Config.putBool(this, "prompt_on", it) }
            promptAsk?.let { Config.putBool(this, "prompt_ask", it) }
            Config.put(this, "prompt_text", promptField.text.toString().trim())
            sysOn?.let { Config.putBool(this, "sys_on", it) }
            sysNone?.let { Config.putBool(this, "sys_none", it) }
            Config.put(this, "sys_text", sysField.text.toString().trim())
            Config.put(this, "net_allow", netAllow.text.toString())
            proxyOn?.let { Config.putBool(this, "proxy_on", it) }
            Config.put(this, "proxy_ttl", pxTtl.text.toString().filter { it.isDigit() }.ifEmpty { "3600" })
            Config.put(this, "proxy_hist", pxHist.text.toString().filter { it.isDigit() }.ifEmpty { "0" })
            dirty = false
            dirtyLabel.text = "✓ All changes saved"; dirtyLabel.setTextColor(Ui.DIM)
            if ((storage ?: "off") != "off" && !Linux.storageGranted(this)) {
                requestStorage()
                Toast.makeText(this, "Saved. Allow file access, then come back.", Toast.LENGTH_LONG).show()
                return@primary
            }
            Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
            finish()
        }, LinearLayout.LayoutParams(dp(150), -2))
        root.addView(bar, Ui.lp())

        setContentView(root)
    }

    private var storageRefresh: (() -> Unit)? = null
    private var netRefresh: (() -> Unit)? = null
    private var mcpRefresh: (() -> Unit)? = null
    private var storagePick: (() -> String)? = null

    private fun requestStorage() {
        returnedFromPerm = true
        if (Build.VERSION.SDK_INT >= 30) {
            val i = try {
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
            } catch (_: Exception) { Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION) }
            try { startActivity(i) } catch (_: Exception) { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
        } else {
            requestPermissions(arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE, android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 7)
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        storageRefresh?.invoke()
        if (code == 7 && Linux.storageGranted(this)) finish()
    }

    override fun onResume() {
        super.onResume()
        storageRefresh?.invoke()
        netRefresh?.invoke()
        mcpRefresh?.invoke()
        // Came back from Android's "All files access" screen with permission granted: we are done.
        if (storagePick?.invoke() != "off" && Linux.storageGranted(this) && Config.get(this, "storage", "off") != "off" && returnedFromPerm) finish()
    }

    private var returnedFromPerm = false

    private fun fetch(url: EditText, key: EditText, mode: String, target: EditText) {
        if (url.text.isBlank()) { Toast.makeText(this, "Enter the Base URL first", Toast.LENGTH_SHORT).show(); return }
        Toast.makeText(this, "Fetching models…", Toast.LENGTH_SHORT).show()
        val u = url.text.toString(); val k = key.text.toString().trim()
        thread {
            try {
                val list = fetchModels(u, k, mode)
                runOnUiThread { if (list.isEmpty()) Toast.makeText(this, "No models returned", Toast.LENGTH_LONG).show() else showPicker(list, target) }
            } catch (e: Exception) {
                runOnUiThread {
                    Ui.modal(this, "Could not fetch models", Ui.text(this, e.message ?: e.toString(), 13.5f, Ui.DIM),
                        Ui.Btn("OK", primary = true) { d -> d.dismiss() }).show()
                }
            }
        }
    }
}

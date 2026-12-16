package dev.claudelinux

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * Tiny OCI / Docker registry client: resolves `name[:tag]` to a linux/arm64 image and downloads its layers.
 * Registries are tried in order (Docker Hub first, then a public mirror). Every layer is verified against
 * the SHA-256 in the manifest. Only gzip / plain tar layers are supported (what the official images use).
 */
object Oci {
    private val REGISTRIES = listOf("https://registry-1.docker.io", "https://docker.m.daocloud.io")
    private const val ACCEPT = "application/vnd.oci.image.index.v1+json, application/vnd.docker.distribution.manifest.list.v2+json, " +
        "application/vnd.oci.image.manifest.v1+json, application/vnd.docker.distribution.manifest.v2+json"

    class Layer(val digest: String, val size: Long, val mediaType: String)
    class Image(val registry: String, val repo: String, val layers: List<Layer>, val token: String?)

    private fun parseRef(ref: String): Pair<String, String> {
        val tagAt = ref.lastIndexOf(':').takeIf { it > ref.lastIndexOf('/') } ?: -1
        val name = if (tagAt >= 0) ref.substring(0, tagAt) else ref
        val tag = if (tagAt >= 0) ref.substring(tagAt + 1) else "latest"
        return Pair(if (name.contains('/')) name else "library/$name", tag)
    }

    private fun open(url: String, token: String?, accept: String?, timeout: Int = 30000): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 20000; c.readTimeout = timeout
        c.instanceFollowRedirects = false
        c.setRequestProperty("User-Agent", "claude-code-android")
        if (accept != null) c.setRequestProperty("Accept", accept)
        if (token != null) c.setRequestProperty("Authorization", "Bearer $token")
        return c
    }

    /** GET that follows redirects by hand and drops the Authorization header on a host change (CDNs reject it). */
    private fun get(url: String, token: String?, accept: String?): HttpURLConnection {
        var u = url
        var tok = token
        repeat(6) {
            val c = open(u, tok, accept)
            val code = c.responseCode
            if (code in 300..399) {
                val loc = c.getHeaderField("Location") ?: throw IOException("Redirect without Location from ${URL(u).host}")
                val next = URL(URL(u), loc).toString()
                if (URL(next).host != URL(u).host) tok = null
                c.disconnect(); u = next
            } else return c
        }
        throw IOException("Too many redirects from ${URL(url).host}")
    }

    private fun fetchToken(www: String): String? {
        val m = Regex("(\\w+)=\"([^\"]*)\"").findAll(www).associate { it.groupValues[1] to it.groupValues[2] }
        val realm = m["realm"] ?: return null
        val q = buildString {
            append(realm)
            append(if (realm.contains('?')) '&' else '?')
            m["service"]?.let { append("service=").append(URLEncoder.encode(it, "UTF-8")).append('&') }
            m["scope"]?.let { append("scope=").append(URLEncoder.encode(it, "UTF-8")) }
        }
        val c = open(q, null, null)
        try {
            if (c.responseCode !in 200..299) throw IOException("Registry token request failed (HTTP ${c.responseCode})")
            val o = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            return o.optString("token").ifEmpty { o.optString("access_token") }.ifEmpty { null }
        } finally { c.disconnect() }
    }

    /** Fetch a JSON manifest, authenticating on demand. Returns (json, tokenUsed). */
    private fun manifest(reg: String, repo: String, ref: String, token: String?): Pair<JSONObject, String?> {
        var tok = token
        val url = "$reg/v2/$repo/manifests/$ref"
        var c = get(url, tok, ACCEPT)
        if (c.responseCode == 401) {
            val www = c.getHeaderField("WWW-Authenticate") ?: ""
            c.disconnect()
            tok = fetchToken(www) ?: throw IOException("Registry asked for login and gave no token endpoint")
            c = get(url, tok, ACCEPT)
        }
        try {
            if (c.responseCode !in 200..299) throw IOException("HTTP ${c.responseCode} for manifest from ${URL(url).host}")
            return Pair(JSONObject(c.inputStream.bufferedReader().use { it.readText() }), tok)
        } finally { c.disconnect() }
    }

    /** Resolve an image reference to its linux/arm64 layer list. */
    fun resolve(imageRef: String): Image {
        val (repo, tag) = parseRef(imageRef)
        var last: Exception? = null
        for (reg in REGISTRIES) {
            try {
                var (m, tok) = manifest(reg, repo, tag, null)
                if (m.has("manifests")) {
                    val arr: JSONArray = m.getJSONArray("manifests")
                    var digest: String? = null
                    for (i in 0 until arr.length()) {
                        val e = arr.getJSONObject(i)
                        val p = e.optJSONObject("platform") ?: continue
                        if (p.optString("os") == "linux" && p.optString("architecture") == "arm64") { digest = e.getString("digest"); break }
                    }
                    if (digest == null) throw IOException("$imageRef has no linux/arm64 image")
                    val r = manifest(reg, repo, digest, tok)
                    m = r.first; tok = r.second
                }
                val ls = m.optJSONArray("layers") ?: throw IOException("Image manifest has no layers")
                val layers = (0 until ls.length()).map { i ->
                    val l = ls.getJSONObject(i)
                    Layer(l.getString("digest"), l.optLong("size", -1), l.optString("mediaType"))
                }
                return Image(reg, repo, layers, tok)
            } catch (e: Exception) { last = e }
        }
        throw IOException("Could not reach a Docker registry for $imageRef" + (last?.message?.let { ": $it" } ?: ""))
    }

    /** Download one layer to [dest] and verify its SHA-256. [cb] gets the percentage of this layer. */
    fun downloadLayer(img: Image, l: Layer, dest: File, cb: (Int) -> Unit) {
        val url = "${img.registry}/v2/${img.repo}/blobs/${l.digest}"
        val c = get(url, img.token, null)
        if (c.responseCode !in 200..299) { val code = c.responseCode; c.disconnect(); throw IOException("HTTP $code downloading a layer") }
        val total = if (l.size > 0) l.size else c.contentLengthLong
        val md = MessageDigest.getInstance("SHA-256")
        try {
            c.inputStream.use { ins ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(128 * 1024)
                    var done = 0L; var lastPct = -1
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n); md.update(buf, 0, n); done += n
                        if (total > 0) { val p = (done * 100 / total).toInt(); if (p != lastPct) { lastPct = p; cb(p) } }
                    }
                }
            }
        } catch (e: Exception) { dest.delete(); throw e } finally { c.disconnect() }
        val got = "sha256:" + md.digest().joinToString("") { "%02x".format(it) }
        if (!got.equals(l.digest, ignoreCase = true)) { dest.delete(); throw IOException("SHA-256 mismatch for a layer") }
    }
}

package com.vtlo.unrestrict3d.skills

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream
import kotlin.random.Random

/**
 * In-app web access in the spirit of gakido (browser-impersonating HTTP client): requests carry a
 * complete browser header profile (ordered, with client hints), follow redirects, keep cookies for
 * the session and retry with exponential backoff + jitter. For pages that need JavaScript there is a
 * render mode that loads the page in a hidden WebView. Nothing ever leaves the app: no browser
 * is launched, so the app is never sent to the background.
 *
 * Note: this reproduces the HTTP-level profile only; the TLS fingerprint stays the system's.
 */
class Gakido(private val ctx: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val jar = HashMap<String, MutableMap<String, String>>()

    private val profiles = mapOf(
        "chrome" to linkedMapOf(
            "sec-ch-ua" to "\"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\", \"Google Chrome\";v=\"131\"",
            "sec-ch-ua-mobile" to "?1", "sec-ch-ua-platform" to "\"Android\"",
            "upgrade-insecure-requests" to "1",
            "user-agent" to "Mozilla/5.0 (Linux; Android 15; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36",
            "accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8",
            "sec-fetch-site" to "none", "sec-fetch-mode" to "navigate", "sec-fetch-user" to "?1", "sec-fetch-dest" to "document",
            "accept-encoding" to "gzip, deflate", "accept-language" to "en-US,en;q=0.9",
        ),
        "firefox" to linkedMapOf(
            "user-agent" to "Mozilla/5.0 (Android 15; Mobile; rv:133.0) Gecko/133.0 Firefox/133.0",
            "accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "accept-language" to "en-US,en;q=0.5", "accept-encoding" to "gzip, deflate",
            "upgrade-insecure-requests" to "1", "sec-fetch-dest" to "document", "sec-fetch-mode" to "navigate", "sec-fetch-site" to "none",
        ),
        "safari" to linkedMapOf(
            "user-agent" to "Mozilla/5.0 (iPhone; CPU iPhone OS 18_1 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.1 Mobile/15E148 Safari/604.1",
            "accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "accept-language" to "en-US,en;q=0.9", "accept-encoding" to "gzip, deflate",
        ),
    )

    private fun host(u: URL) = u.host.lowercase()

    private fun readAll(c: HttpURLConnection): ByteArray {
        val raw = (if (c.responseCode >= 400) c.errorStream else c.inputStream) ?: return ByteArray(0)
        val s = when (c.contentEncoding?.lowercase()) {
            "gzip" -> GZIPInputStream(raw)
            "deflate" -> InflaterInputStream(raw)
            else -> raw
        }
        val out = ByteArrayOutputStream(); val buf = ByteArray(16384)
        s.use { while (out.size() < 2_000_000) { val n = it.read(buf); if (n < 0) break; out.write(buf, 0, n) } }
        return out.toByteArray()
    }

    /** One request with redirects; returns (status, finalUrl, contentType, body). */
    private fun once(start: String, method: String, headers: Map<String, String>, body: String?, profile: Map<String, String>): List<Any> {
        var url = URL(start); var m = method; var data = body
        repeat(9) {
            val c = url.openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false; c.connectTimeout = 15000; c.readTimeout = 25000; c.requestMethod = m
            profile.forEach { (k, v) -> c.setRequestProperty(k, v) }
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            synchronized(jar) { jar[host(url)]?.takeIf { it.isNotEmpty() }?.let { c.setRequestProperty("cookie", it.entries.joinToString("; ") { e -> "${e.key}=${e.value}" }) } }
            if (data != null && m != "GET") { c.doOutput = true; c.outputStream.use { it.write(data!!.toByteArray()) } }
            val code = c.responseCode
            c.headerFields["Set-Cookie"]?.forEach { sc ->
                val kv = sc.substringBefore(';'); val k = kv.substringBefore('=').trim(); val v = kv.substringAfter('=', "")
                synchronized(jar) { jar.getOrPut(host(url)) { HashMap() }[k] = v }
            }
            if (code in 300..399 && c.getHeaderField("Location") != null) {
                url = URL(url, c.getHeaderField("Location")); if (code != 307 && code != 308) { m = "GET"; data = null }
                c.disconnect(); return@repeat
            }
            val bytes = readAll(c); val ct = c.contentType ?: ""
            c.disconnect()
            return listOf(code, url.toString(), ct, String(bytes, Charsets.UTF_8))
        }
        return listOf(310, url.toString(), "", "too many redirects")
    }

    /** Plain-text view of an HTML page, plus its first links. */
    private fun toText(html: String): String {
        val title = Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(html)?.groupValues?.get(1)?.trim().orEmpty()
        var t = html.replace(Regex("<(script|style|noscript|svg)[\\s\\S]*?</\\1>", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("<br\\s*/?>|</(p|div|li|h[1-6]|tr)>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("<[^>]+>"), " ")
            .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")
            .replace(Regex("[ \\t]+"), " ").replace(Regex("\\n\\s*\\n+"), "\n").trim()
        if (title.isNotEmpty()) t = "# $title\n$t"
        return t
    }

    suspend fun fetch(
        url: String, method: String = "GET", headers: Map<String, String> = emptyMap(), body: String? = null,
        profile: String = "chrome", retries: Int = 3, render: Boolean = false, maxChars: Int = 6000,
    ): String {
        val u = if (url.startsWith("http")) url else "https://$url"
        if (render) return shape(renderPage(u), maxChars)
        val prof = profiles[profile] ?: profiles.getValue("chrome")
        var last = "request failed"
        for (attempt in 0..retries) {
            try {
                val r = once(u, method.uppercase(), headers, body, prof)
                val code = r[0] as Int
                if (code == 429 || code >= 500) { last = "HTTP $code"; throw RuntimeException(last) }
                val ct = r[2] as String; val txt = r[3] as String
                val text = if (ct.contains("html", true) || txt.trimStart().startsWith("<")) toText(txt) else txt
                return JSONObject().put("status", code).put("url", r[1]).put("content_type", ct)
                    .put("text", text.take(maxChars)).put("truncated", text.length > maxChars).toString()
            } catch (t: Throwable) {
                last = t.message ?: t.javaClass.simpleName
                if (attempt < retries) delay((500L shl attempt) + Random.nextLong(0, 300))
            }
        }
        return JSONObject().put("error", last).toString()
    }

    private fun shape(text: String, maxChars: Int): String =
        JSONObject().put("text", text.take(maxChars)).put("truncated", text.length > maxChars).toString()

    /** Hidden WebView: runs the page's JavaScript and returns the visible text. */
    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun renderPage(url: String): String {
        val out = CompletableDeferred<String>()
        var web: WebView? = null
        main.post {
            runCatching {
                val w = WebView(ctx); web = w
                w.settings.javaScriptEnabled = true; w.settings.domStorageEnabled = true
                w.settings.userAgentString = profiles.getValue("chrome").getValue("user-agent")
                w.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(v: WebView, u: String) {
                        main.postDelayed({
                            v.evaluateJavascript("(document.title?'# '+document.title+'\\n':'')+(document.body?document.body.innerText:'')") { out.complete(runCatching { JSONObject("{\"v\":$it}").getString("v") }.getOrDefault(it ?: "")) }
                        }, 1500)
                    }
                    override fun onReceivedError(v: WebView, r: android.webkit.WebResourceRequest, e: android.webkit.WebResourceError) {
                        if (r.isForMainFrame) out.complete("error: ${e.description}")
                    }
                }
                w.loadUrl(url)
            }.onFailure { out.complete("error: ${it.message}") }
        }
        return try { withTimeout(40_000) { out.await() } } catch (t: Throwable) { "error: timeout" } finally { main.post { runCatching { web?.destroy() } } }
    }
}

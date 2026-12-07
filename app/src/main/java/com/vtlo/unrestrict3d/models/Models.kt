package com.vtlo.unrestrict3d.models

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Model files on the phone + the persisted choices (active model, context size, Hugging Face login). */
class ModelStore(private val ctx: Context) {
    private val sp = ctx.getSharedPreferences("models", Context.MODE_PRIVATE)
    private val base: File = ctx.getExternalFilesDir(null) ?: ctx.filesDir
    val dir = File(base, "models").apply { mkdirs() }
    private val legacy = File(base, "model.litertlm")        // the path used by adb push / earlier builds

    fun list(): List<File> =
        (listOfNotNull(legacy.takeIf { it.exists() }) + (dir.listFiles { f -> f.name.endsWith(".litertlm") }?.sortedBy { it.name } ?: emptyList()))

    fun fileFor(name: String): File = if (name == "model.litertlm") legacy else File(dir, name)

    var active: String
        get() = sp.getString("active", "model.litertlm") ?: "model.litertlm"
        set(v) { sp.edit().putString("active", v).apply() }

    /** The selected model if it exists, otherwise the first installed one. */
    fun activeFile(): File? = list().firstOrNull { it.name == active } ?: list().firstOrNull()

    fun delete(name: String) { fileFor(name).delete() }

    var ctxTokens: Int
        get() = sp.getInt("ctx", 4096)
        set(v) { sp.edit().putInt("ctx", v).apply() }

    var autoReset: Boolean
        get() = sp.getBoolean("auto_reset", true)
        set(v) { sp.edit().putBoolean("auto_reset", v).apply() }

    var hfToken: String
        get() = sp.getString("hf_token", "") ?: ""
        set(v) { sp.edit().putString("hf_token", v).apply() }

    var hfRepo: String
        get() = sp.getString("hf_repo", "") ?: ""
        set(v) { sp.edit().putString("hf_repo", v).apply() }
}

/** Hugging Face Hub access with an optional token (needed for gated / private repos). */
object Hf {
    private fun open(url: String, token: String, range: Long, json: Boolean): HttpURLConnection {
        var u = url
        repeat(8) {
            val c = URL(u).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 20000; c.readTimeout = 60000
            // the token goes to huggingface.co only, never to the CDN it redirects to
            if (token.isNotBlank() && URL(u).host.endsWith("huggingface.co")) c.setRequestProperty("Authorization", "Bearer $token")
            if (range > 0) c.setRequestProperty("Range", "bytes=$range-")
            if (json) c.setRequestProperty("Accept", "application/json")
            val code = c.responseCode
            if (code in intArrayOf(301, 302, 303, 307, 308)) {
                val loc = c.getHeaderField("Location") ?: throw IOException("redirect without location")
                u = URL(URL(u), loc).toString(); c.disconnect(); return@repeat
            }
            if (code == 401 || code == 403) throw IOException("Access denied (HTTP $code). Check the token and that you accepted the model's licence on huggingface.co")
            if (code == 404) throw IOException("Not found (HTTP 404). Check the repo id and file name")
            if (code !in 200..299) throw IOException("HTTP $code")
            return c
        }
        throw IOException("too many redirects")
    }

    /** All .litertlm files of a repo with their size in bytes. */
    fun listFiles(repo: String, token: String): List<Pair<String, Long>> {
        val c = open("https://huggingface.co/api/models/${repo.trim().trim('/')}?blobs=true", token, 0, true)
        val o = JSONObject(c.inputStream.bufferedReader().readText())
        val sib = o.optJSONArray("siblings") ?: return emptyList()
        return (0 until sib.length()).map { sib.getJSONObject(it) }
            .filter { it.getString("rfilename").endsWith(".litertlm") }
            .map { it.getString("rfilename") to it.optLong("size", 0) }
    }

    /** Resumable download into [dest] (via dest.part). Returns when complete; throws on failure or cancel. */
    fun download(repo: String, file: String, token: String, dest: File, onProgress: (Long, Long) -> Unit, cancelled: () -> Boolean) {
        val part = File(dest.path + ".part")
        val path = file.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
        val url = "https://huggingface.co/${repo.trim().trim('/')}/resolve/main/$path"
        var attempt = 0
        while (true) {
            try {
                val have = if (part.exists()) part.length() else 0L
                val c = open(url, token, have, false)
                val resumed = c.responseCode == 206 && have > 0
                val start = if (resumed) have else 0L
                val len = c.contentLengthLong
                val total = if (len > 0) start + len else 0L
                if (total > 0 && dest.parentFile!!.usableSpace < total - start + (200L shl 20)) throw IOException("Not enough free storage")
                c.inputStream.use { inp ->
                    java.io.FileOutputStream(part, resumed).use { out ->
                        val buf = ByteArray(1 shl 20); var done = start
                        while (true) {
                            if (cancelled()) throw InterruptedException("cancelled")
                            val n = inp.read(buf); if (n < 0) break
                            out.write(buf, 0, n); done += n; onProgress(done, total)
                        }
                    }
                }
                if (total > 0 && part.length() != total) throw IOException("incomplete download")
                dest.delete()
                check(part.renameTo(dest)) { "rename failed" }
                return
            } catch (e: InterruptedException) { throw e
            } catch (e: IOException) {
                if (e.message?.startsWith("Access denied") == true || e.message?.startsWith("Not found") == true || e.message?.startsWith("Not enough") == true) throw e
                if (++attempt > 6) throw e
                Thread.sleep(2000L * attempt)
            }
        }
    }
}

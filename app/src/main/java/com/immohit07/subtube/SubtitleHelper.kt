package com.immohit07.subtube

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class Cue(val timing: String, val text: String)

object SubtitleHelper {
    fun cleanText(t: String?): String {
        return (t ?: "").replace(Regex("<[^>]+>"), "").replace(Regex("\\s+"), " ").trim()
    }

    fun isMostlyLatin(cues: List<Cue>): Boolean {
        val sample = cues.take(25).joinToString(" ") { it.text }
        val letters = sample.filter { it.isLetter() }
        if (letters.isEmpty()) return false
        val latin = letters.count { it.lowercaseChar() in 'a'..'z' }
        return (latin.toDouble() / letters.length) >= 0.45
    }

    private fun fmtTime(sec: Double): String {
        val totalMs = max(0.0, sec).times(1000.0).roundToInt()
        val h = totalMs / 3600000
        val m = (totalMs % 3600000) / 60000
        val s = (totalMs % 60000) / 1000
        val ms = totalMs % 1000
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s, ms)
    }

    private fun normTs(raw: String): String {
        val ts = raw.trim().split(" ").first().replace('.', ',')
        return if (ts.split(":").size == 2) "00:$ts" else ts
    }

    private fun parseJson3(data: String): List<Cue> {
        val events = JSONObject(data).optJSONArray("events") ?: return emptyList()
        val cues = mutableListOf<Cue>()
        var lastTxt = ""
        for (i in 0 until events.length()) {
            val ev = events.optJSONObject(i) ?: continue
            val segs = ev.optJSONArray("segs") ?: continue
            if (!ev.has("tStartMs")) continue
            val sb = StringBuilder()
            for (j in 0 until segs.length()) {
                sb.append(segs.optJSONObject(j)?.optString("utf8", "") ?: "")
            }
            val txt = cleanText(sb.toString())
            if (txt.isEmpty() || txt == lastTxt) continue
            lastTxt = txt
            val st = ev.optDouble("tStartMs", 0.0) / 1000.0
            val dur = ev.optDouble("dDurationMs", 2000.0) / 1000.0
            cues.add(Cue("${fmtTime(st)} --> ${fmtTime(st + max(dur, 0.4))}", txt))
        }
        return cues
    }

    private fun parseVtt(data: String): List<Cue> {
        val cues = mutableListOf<Cue>()
        var lastTxt = ""
        for (block in data.replace("\r", "").trim().split(Regex("\\n\\s*\\n"))) {
            val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val tIdx = lines.indexOfFirst { it.contains("-->") }
            if (tIdx == -1 || tIdx + 1 >= lines.size) continue
            val parts = lines[tIdx].split("-->", limit = 2)
            val txt = cleanText(lines.drop(tIdx + 1).joinToString(" "))
            if (txt.isEmpty() || txt == lastTxt) continue
            lastTxt = txt
            cues.add(Cue("${normTs(parts[0])} --> ${normTs(parts[1])}", txt))
        }
        return cues
    }

    private fun httpGet(urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 15000
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
        }
        return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    private fun fetchLangTracks(src: JSONObject, lang: String): List<Cue>? {
        val arr = src.optJSONArray(lang) ?: return null
        for (ext in listOf("json3", "vtt")) {
            var chosenUrl: String? = null
            for (i in 0 until arr.length()) {
                val f = arr.optJSONObject(i) ?: continue
                val fUrl = f.optString("url")
                if (f.optString("ext") == ext && fUrl.isNotBlank() && !fUrl.contains("tlang=")) {
                    chosenUrl = fUrl
                    break
                }
            }
            if (chosenUrl != null) {
                try {
                    val data = httpGet(chosenUrl)
                    val cues = if (ext == "json3") parseJson3(data) else parseVtt(data)
                    if (cues.isNotEmpty()) return cues
                } catch (_: Exception) {}
            }
        }
        return null
    }

    fun getTracksFromInfo(info: JSONObject, onLog: (String) -> Unit): Triple<List<Cue>?, List<Cue>?, List<Cue>?> {
        val manual = info.optJSONObject("subtitles") ?: JSONObject()
        val auto = info.optJSONObject("automatic_captions") ?: JSONObject()

        fun pick(prefix: String?, manualOnly: Boolean = false): List<Cue>? {
            val sources = if (manualOnly) listOf(manual) else listOf(manual, auto)
            for (src in sources) {
                val keys = mutableListOf<String>()
                val iter = src.keys()
                while (iter.hasNext()) keys.add(iter.next())
                val sorted = keys.sortedWith(
                    compareBy({ prefix != null && it.lowercase(Locale.US) != prefix }, { it.lowercase(Locale.US) })
                )
                for (k in sorted) {
                    if (prefix == null || k.lowercase(Locale.US).startsWith(prefix)) {
                        val cues = fetchLangTracks(src, k)
                        if (cues != null) {
                            onLog("Found subtitle: $k (${cues.size} lines)")
                            return cues
                        }
                    }
                }
            }
            return null
        }

        val enCues = pick("en")
        val hiCues = if (enCues != null) pick("hi", manualOnly = true) else pick("hi")
        if (enCues != null || hiCues != null) return Triple(hiCues, enCues, null)
        return Triple(null, null, pick(null))
    }

    fun fetchSubsViaYtDlp(url: String, workDir: File, processId: String): Triple<List<Cue>?, List<Cue>?, List<Cue>?> {
        return try {
            val req = YoutubeDLRequest(url).apply {
                addOption("--skip-download")
                addOption("--no-playlist")
                addOption("--write-subs")
                addOption("--write-auto-subs")
                addOption("--sub-langs", "en,en-orig,hi")
                addOption("--sub-format", "vtt")
                addOption("-o", File(workDir, "sub").absolutePath)
            }
            YoutubeDL.getInstance().execute(req, processId)
            val vtts = workDir.listFiles()?.filter { it.extension.equals("vtt", true) } ?: emptyList()
            var enCues: List<Cue>? = null
            var hiCues: List<Cue>? = null
            var origCues: List<Cue>? = null
            for (f in vtts) {
                val cues = parseVtt(f.readText(Charsets.UTF_8))
                if (cues.isEmpty()) continue
                val n = f.name.lowercase(Locale.US)
                when {
                    ".en" in n && enCues == null -> enCues = cues
                    ".hi" in n && hiCues == null -> hiCues = cues
                    origCues == null -> origCues = cues
                }
            }
            Triple(hiCues, enCues, origCues)
        } catch (_: Exception) {
            Triple(null, null, null)
        }
    }

    private var bingTok = ""
    private var bingTs = 0L

    private fun getBingToken(): String {
        val now = System.currentTimeMillis()
        if (bingTok.isNotBlank() && now - bingTs < 480000L) return bingTok
        try {
            val c = (URL("https://edge.microsoft.com/translate/auth").openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000; readTimeout = 10000; setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            if (c.responseCode == 200) {
                val t = c.inputStream.bufferedReader().use { it.readText() }.trim()
                if (t.isNotBlank()) { bingTok = t; bingTs = now; return t }
            }
        } catch (_: Exception) {}
        return ""
    }

    private fun bingBatch(texts: List<String>, target: String): List<String>? {
        try {
            val tok = getBingToken()
            if (tok.isBlank()) return null
            val body = JSONArray().apply { texts.forEach { put(JSONObject().put("Text", it)) } }
            val c = (URL("https://api-edge.cognitive.microsofttranslator.com/translate?to=$target&api-version=3.0").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"; doOutput = true; connectTimeout = 15000; readTimeout = 15000
                setRequestProperty("Authorization", "Bearer $tok")
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            if (c.responseCode != 200) return null
            val arr = JSONArray(c.inputStream.bufferedReader().use { it.readText() })
            if (arr.length() != texts.size) return null
            return List(texts.size) { i ->
                arr.optJSONObject(i)?.optJSONArray("translations")?.optJSONObject(0)?.optString("text", "")?.trim().orEmpty().ifEmpty { texts[i] }
            }
        } catch (_: Exception) { return null }
    }

    private fun gtxTranslate(text: String, target: String): String {
        try {
            val srcLang = if (target == "hi") "en" else "hi"
            val q = URLEncoder.encode(text, "UTF-8")
            val c = (URL("https://api.mymemory.translated.net/get?q=$q&langpair=$srcLang|$target").openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000; readTimeout = 10000; setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            if (c.responseCode == 200) {
                val out = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                    .optJSONObject("responseData")?.optString("translatedText", "")?.trim() ?: ""
                if (out.isNotEmpty() && !out.startsWith("MYMEMORY WARNING")) return out
            }
        } catch (_: Exception) {}
        return text
    }

    suspend fun translateCues(cues: List<Cue>, target: String, onProgress: (Int, Int, Int) -> Unit): List<Cue> {
        val total = cues.size
        val result = ArrayList<Cue>(total)
        onProgress(0, 0, total)
        var idx = 0
        while (idx < total) {
            val batch = mutableListOf<Cue>()
            var chars = 0
            while (idx < total && batch.size < 20 && chars + cues[idx].text.length < 2400) {
                batch.add(cues[idx]); chars += cues[idx].text.length + 2; idx++
            }
            if (batch.isEmpty()) { batch.add(cues[idx]); idx++ }
            val clean = batch.map { it.text.replace("\n", " ").trim() }
            val out = bingBatch(clean, target)
            if (out != null) {
                for (i in batch.indices) result.add(Cue(batch[i].timing, out[i]))
            } else {
                for (i in batch.indices) {
                    result.add(Cue(batch[i].timing, gtxTranslate(clean[i], target)))
                    delay(120L)
                }
            }
            onProgress(min(100, (result.size * 100) / max(1, total)), result.size, total)
            delay(100L)
        }
        return result
    }

    fun saveSrt(cues: List<Cue>, file: File) {
        file.bufferedWriter(Charsets.UTF_8).use { w ->
            cues.forEachIndexed { idx, cue -> w.write("${idx + 1}\n${cue.timing}\n${cue.text}\n\n") }
        }
    }

    private fun findFfmpegBinary(context: Context): Pair<File, String>? {
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val ydlRoot = File(context.noBackupFilesDir, "youtubedl-android")
        val libPaths = mutableListOf(nativeDir.absolutePath)
        ydlRoot.walkTopDown().filter { it.isDirectory && it.name == "lib" }.forEach { libPaths.add(it.absolutePath) }
        val candidates = listOf(
            File(ydlRoot, "packages/ffmpeg/usr/bin/ffmpeg"),
            File(nativeDir, "libffmpeg.so")
        )
        for (c in candidates) {
            if (c.exists() && c.isFile) {
                c.setExecutable(true)
                return c to libPaths.joinToString(":")
            }
        }
        val found = ydlRoot.walkTopDown().firstOrNull { it.isFile && it.name == "ffmpeg" }
        if (found != null) {
            found.setExecutable(true)
            return found to libPaths.joinToString(":")
        }
        return null
    }

    fun mergeWithFfmpeg(
        context: Context,
        video: File,
        hiSrt: File,
        enSrt: File,
        outFile: File,
        onLog: (String) -> Unit
    ): Boolean {
        val pair = findFfmpegBinary(context) ?: return false
        val (bin, ldPath) = pair
        val cmd = listOf(
            bin.absolutePath, "-y", "-loglevel", "error",
            "-i", video.absolutePath, "-i", hiSrt.absolutePath, "-i", enSrt.absolutePath,
            "-map", "0:v", "-map", "0:a?", "-map", "1:0", "-map", "2:0",
            "-c", "copy", "-c:s", "srt",
            "-metadata:s:s:0", "language=hin", "-metadata:s:s:0", "title=Hindi",
            "-disposition:s:0", "default",
            "-metadata:s:s:1", "language=eng", "-metadata:s:s:1", "title=English",
            "-disposition:s:1", "0",
            outFile.absolutePath
        )
        val pb = ProcessBuilder(cmd)
        pb.environment()["LD_LIBRARY_PATH"] = ldPath
        pb.redirectErrorStream(true)
        val proc = pb.start()
        val errOut = proc.inputStream.bufferedReader().readText()
        val exit = proc.waitFor()
        if (exit != 0 && errOut.isNotBlank()) onLog("FFmpeg: ${errOut.take(150)}")
        return exit == 0
    }

    fun saveToDownloads(context: Context, src: File, displayName: String): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                put(MediaStore.Downloads.MIME_TYPE, "video/x-matroska")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/SubTube")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Failed to create file in Downloads.")
            resolver.openOutputStream(uri)?.use { out -> FileInputStream(src).use { inp -> inp.copyTo(out) } }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "SubTube")
            dir.mkdirs()
            val dst = File(dir, displayName)
            FileInputStream(src).use { inp -> FileOutputStream(dst).use { out -> inp.copyTo(out) } }
            Uri.fromFile(dst)
        }
    }

    fun sanitizeFileName(name: String): String {
        return name.replace(Regex("[\\\\/:*?\"<>|]"), " ").replace(Regex("\\s+"), " ").trim()
            .take(85).ifBlank { "SubTube_Video" }
    }

    fun formatSize(b: Long): String {
        var v = b.toDouble()
        for (u in listOf("B", "KB", "MB", "GB")) {
            if (v < 1024.0) return String.format(Locale.US, "%.1f %s", v, u)
            v /= 1024.0
        }
        return String.format(Locale.US, "%.1f TB", v)
    }

    fun formatSizeShort(b: Long): String {
        val mb = b / (1024.0 * 1024.0)
        return when {
            mb >= 1024.0 -> String.format(Locale.US, "%.1fGB", mb / 1024.0)
            mb >= 10.0 -> String.format(Locale.US, "%.0fMB", mb)
            else -> String.format(Locale.US, "%.1fMB", mb)
        }
    }
}

package com.immohit07.subtube

import android.content.Context
import android.net.Uri
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

data class QualityOption(
    val qualityP: Int,
    val rawHeight: Int,
    val formatId: String,
    val isVideoOnly: Boolean,
    val fps: Int,
    val label: String
)

data class UiState(
    val engineReady: Boolean = false,
    val busy: Boolean = false,
    val fetchingQualities: Boolean = false,
    val status: String = "Setting up engine...",
    val title: String = "",
    val qualities: List<QualityOption> = emptyList(),
    val audioInfo: String = "Audio: Best Opus",
    val videoProgress: Int = 0,
    val videoDetail: String = "0%",
    val audioProgress: Int = 0,
    val audioDetail: String = "0%",
    val subLabel: String = "Subtitles Translate",
    val subProgress: Int = 0,
    val subDetail: String = "0%",
    val savedUri: Uri? = null,
    val logs: String = "Saved folder: Downloads/SubTube/"
)

object SubTubeEngine {
    private const val PROCESS_ID = "subtube_dl"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null
    private var cachedUrl: String = ""
    private var cachedInfo: JSONObject? = null

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    init {
        scope.launch {
            val res = SubTubeApp.initDeferred.await()
            if (res.isSuccess) {
                _state.update { it.copy(engineReady = true, status = "Ready! Paste or share a YouTube link.") }
            } else {
                _state.update { it.copy(engineReady = false, status = "Engine init failed: ${res.exceptionOrNull()?.message}") }
            }
        }
    }

    private fun log(line: String) {
        _state.update { cur -> cur.copy(logs = (cur.logs.lines() + line).takeLast(14).joinToString("\n")) }
    }

    fun extractUrl(rawInput: String): String =
        Regex("https?://\\S+").find(rawInput)?.value?.trim() ?: rawInput.trim()

    fun isYouTubeUrl(url: String): Boolean =
        url.contains("youtube.com/") || url.contains("youtu.be/")

    fun clearQualities() {
        if (_state.value.busy) return
        cachedUrl = ""
        cachedInfo = null
        _state.update {
            it.copy(
                title = "", qualities = emptyList(), audioInfo = "Audio: Best Opus",
                status = if (it.engineReady) "Ready! Paste or share a YouTube link." else it.status
            )
        }
    }

    fun updateEngine(context: Context) {
        if (_state.value.busy) return
        activeJob = scope.launch {
            _state.update { it.copy(busy = true, status = "Updating yt-dlp...") }
            log("Checking yt-dlp updates...")
            try {
                SubTubeApp.initDeferred.await().getOrThrow()
                val res = YoutubeDL.getInstance().updateYoutubeDL(context.applicationContext)
                val msg = "Update status: ${res?.name ?: "DONE"}"
                log(msg)
                _state.update { it.copy(busy = false, status = msg) }
            } catch (e: Exception) {
                log("Update error: ${e.message}")
                _state.update { it.copy(busy = false, status = "Update failed: ${e.message}") }
            }
        }
    }

    fun cancel() {
        try {
            YoutubeDL.getInstance().destroyProcessById(PROCESS_ID)
            synchronized(activeProcTags) {
                activeProcTags.forEach { tag ->
                    try { YoutubeDL.getInstance().destroyProcessById(tag) } catch (_: Exception) {}
                }
                activeProcTags.clear()
            }
        } catch (_: Exception) {}
        activeJob?.cancel()
        activeJob = null
        _state.update { it.copy(busy = false, fetchingQualities = false, status = "Cancelled.") }
        log("Cancelled by user.")
    }

    fun fetchQualities(rawInput: String) {
        if (_state.value.busy && !_state.value.fetchingQualities) return
        val url = extractUrl(rawInput)
        if (url.isBlank()) {
            _state.update { it.copy(status = "Please enter a YouTube link first.") }
            return
        }
        if (url == cachedUrl && cachedInfo != null && _state.value.qualities.isNotEmpty()) return

        activeJob?.cancel()
        activeJob = scope.launch {
            try {
                _state.update {
                    it.copy(
                        busy = true, fetchingQualities = true,
                        status = "Checking available qualities...",
                        qualities = emptyList(), savedUri = null, logs = "Checking: $url"
                    )
                }
                SubTubeApp.initDeferred.await().getOrThrow()
                refreshYtDlpIfNeeded()
                val info = executeInfoWithFallback(url)
                val title = info.optString("title", "YouTube_Video")
                val (options, audioLabel) = parseAvailableQualities(info)
                if (options.isEmpty()) throw IllegalStateException("No playable quality found.")

                cachedUrl = url
                cachedInfo = info
                log("Title: $title")
                log("Found ${options.size} qualities  | $audioLabel")
                _state.update {
                    it.copy(
                        busy = false, fetchingQualities = false, title = title,
                        qualities = options, audioInfo = audioLabel,
                        status = "Select a quality and tap Download."
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("Info error: ${e.message}")
                _state.update {
                    it.copy(busy = false, fetchingQualities = false, status = "Failed to load qualities: ${e.message}")
                }
            }
        }
    }


    private var lastYtDlpRefreshMs = 0L

    private fun refreshYtDlpIfNeeded(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastYtDlpRefreshMs < 6 * 60 * 60 * 1000L) return
        try {
            com.yausername.youtubedl_android.YoutubeDL.getInstance().updateYoutubeDL(SubTubeApp.appContext)
            lastYtDlpRefreshMs = now
        } catch (_: Exception) {}
    }

    private val activeProcTags = java.util.Collections.synchronizedList(mutableListOf<String>())

    private suspend fun executeInfoWithFallback(
        url: String,
        allowRetry: Boolean = true
    ): JSONObject {
        val clients = listOf("android", "ios", "web_safari", "tv_embedded", "web", "android_vr")
        var lastErr: Exception? = null

        fun isBotWall(msg: String?): Boolean {
            val m = msg.orEmpty().lowercase()
            return "sign in" in m || "bot" in m || "confirm you’re not a bot" in m || "confirm you're not a bot" in m
        }

        for (client in clients) {
            val procTag = "${PROCESS_ID}_${client}_${System.nanoTime()}"
            activeProcTags.add(procTag)
            try {
                val req = YoutubeDLRequest(url).apply {
                    addOption("--dump-single-json")
                    addOption("--no-playlist")
                    addOption("--skip-download")
                    addOption("--no-warnings")
                    addOption("--ignore-config")
                    addOption("--extractor-retries", "2")
                    addOption("--compat-options", "no-live-chat")
                    addOption("--extractor-args", "youtube:player_client=$client")
                }
                val res = YoutubeDL.getInstance().execute(req, procTag)
                val jsonText = res.out.trim().lines().lastOrNull { it.trim().startsWith("{") }
                    ?: throw IllegalStateException("Could not fetch video info.")
                return JSONObject(jsonText)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastErr = e
                log("Client $client failed: ${e.message}")
            } finally {
                activeProcTags.remove(procTag)
                try { YoutubeDL.getInstance().destroyProcessById(procTag) } catch (_: Exception) {}
            }
        }

        fun isRetryableExtractErr(msg: String?): Boolean {
            val m = msg.orEmpty().lowercase()
            return isBotWall(m) || "requested format is not available" in m || "format is not available" in m
        }
        if (allowRetry && isRetryableExtractErr(lastErr?.message)) {
            log("Bot/sign-in wall hit; retrying fallback chain once...")
            try {
                SubTubeApp.initDeferred.await().getOrThrow()
                refreshYtDlpIfNeeded(force = true)
                return executeInfoWithFallback(url, allowRetry = false)
            } catch (re: CancellationException) {
                throw re
            } catch (re: Exception) {
                lastErr = re
            }
        }

        throw (lastErr ?: IllegalStateException("Could not fetch video info."))
    }

    private fun parseAvailableQualities(info: JSONObject): Pair<List<QualityOption>, String> {
        val formats = info.optJSONArray("formats") ?: return emptyList<QualityOption>() to "Audio: Best Opus"
        val duration = info.optDouble("duration", 0.0)
        var bestOpusAbr = -1.0
        var bestOpusBytes = 0L
        var bestAnyAbr = -1.0
        var bestAnyBytes = 0L
        var bestAnyCodec = ""

        data class VideoCand(
            val qualityP: Int, val rawHeight: Int, val formatId: String,
            val isVideoOnly: Boolean, val fps: Int, val codecScore: Int, val tbr: Double, val bytes: Long
        )
        val buckets = mutableMapOf<Int, VideoCand>()

        for (i in 0 until formats.length()) {
            val f = formats.optJSONObject(i) ?: continue
            val fid = f.optString("format_id", "").trim()
            if (fid.isEmpty()) continue
            val vcodec = f.optString("vcodec", "none").lowercase(Locale.US)
            val acodec = f.optString("acodec", "none").lowercase(Locale.US)
            val ext = f.optString("ext", "").lowercase(Locale.US)
            val proto = f.optString("protocol", "").lowercase(Locale.US)
            if (ext == "mhtml" || vcodec == "images") continue

            val exact = f.optLong("filesize", 0L)
            val approx = f.optLong("filesize_approx", 0L)
            val tbr = f.optDouble("tbr", 0.0)
            val abr = f.optDouble("abr", tbr)
            val estBytes = when {
                exact > 0L -> exact
                approx > 0L -> approx
                tbr > 0.0 && duration > 0.0 -> ((tbr * 1000.0 / 8.0) * duration * (if (proto.startsWith("m3u8")) 0.42 else 1.0)).toLong()
                else -> 0L
            }

            if ((vcodec == "none" || vcodec.isEmpty()) && acodec != "none" && acodec.isNotEmpty()) {
                if (acodec.startsWith("opus") && abr > bestOpusAbr) {
                    bestOpusAbr = abr; bestOpusBytes = estBytes
                }
                if (abr > bestAnyAbr) {
                    bestAnyAbr = abr; bestAnyBytes = estBytes; bestAnyCodec = acodec
                }
                continue
            }

            if (vcodec != "none" && vcodec.isNotEmpty()) {
                val w = f.optInt("width", 0)
                val h = f.optInt("height", 0)
                val noteP = Regex("(\\d{3,4})p").find(f.optString("format_note", ""))?.groupValues?.get(1)?.toIntOrNull()
                val qualityP = when {
                    noteP != null && noteP in 144..4320 -> noteP
                    w > 0 && h > 0 -> min(w, h)
                    h > 0 -> h
                    else -> 0
                }
                if (qualityP < 144) continue
                val isVideoOnly = (acodec == "none" || acodec.isEmpty())
                val fps = f.optDouble("fps", 30.0).roundToInt()
                val codecScore = when {
                    vcodec.startsWith("vp9") || vcodec.startsWith("vp09") -> 3
                    vcodec.startsWith("av01") || vcodec.startsWith("avc1") -> 2
                    else -> 1
                } + if (proto.startsWith("m3u8")) -1 else 0

                val cand = VideoCand(qualityP, if (h > 0) h else qualityP, fid, isVideoOnly, fps, codecScore, tbr, estBytes)
                val ex = buckets[qualityP]
                val candScore = cand.tbr + (cand.codecScore * 120.0)
                val exScore = ex?.let { it.tbr + (it.codecScore * 120.0) } ?: -1.0
                val better = ex == null ||
                    (cand.isVideoOnly && !ex.isVideoOnly) ||
                    (cand.isVideoOnly == ex.isVideoOnly && cand.fps > ex.fps) ||
                    (cand.isVideoOnly == ex.isVideoOnly && cand.fps == ex.fps && candScore > exScore)
                if (better) buckets[qualityP] = cand
            }
        }

        val audioBytes = if (bestOpusAbr > 0) bestOpusBytes else bestAnyBytes
        val audioLabel = when {
            bestOpusAbr > 0 -> "Audio: Opus ~${bestOpusAbr.roundToInt()} kbps"
            bestAnyAbr > 0 -> "Audio: ${bestAnyCodec.substringBefore('.').uppercase(Locale.US)} ~${bestAnyAbr.roundToInt()} kbps"
            else -> "Audio: Best Opus"
        }

        val opts = buckets.values.sortedBy { it.qualityP }.map { c ->
            val base = when {
                c.qualityP >= 2160 -> "4K"
                c.qualityP >= 1440 -> "2K"
                else -> "${c.qualityP}p"
            }
            val fpsTag = if (c.fps >= 50) "60" else ""
            val totalB = if (c.bytes > 0L) c.bytes + if (c.isVideoOnly) audioBytes else 0L else 0L
            val sz = if (totalB > 0L) " (${SubtitleHelper.formatSizeShort(totalB)})" else ""
            QualityOption(c.qualityP, c.rawHeight, c.formatId, c.isVideoOnly, c.fps, "$base$fpsTag$sz")
        }
        return opts to audioLabel
    }

    fun startDownload(context: Context, rawInput: String, selected: QualityOption?) {
        if (_state.value.busy) return
        val url = extractUrl(rawInput)
        if (url.isBlank()) {
            _state.update { it.copy(status = "Please enter a YouTube link first.") }
            return
        }
        val appCtx = context.applicationContext
        activeJob = scope.launch {
            val workDir = File(appCtx.cacheDir, "subtube_${System.currentTimeMillis()}")
            workDir.mkdirs()
            try {
                _state.update {
                    it.copy(
                        busy = true, status = "Starting download...",
                        videoProgress = 0, videoDetail = "0%", audioProgress = 0, audioDetail = "0%",
                        subLabel = "Subtitles Translate", subProgress = 0, subDetail = "0%",
                        savedUri = null, logs = "Downloading: ${selected?.label ?: "Best"}"
                    )
                }
                SubTubeApp.initDeferred.await().getOrThrow()

                val info = if (url == cachedUrl && cachedInfo != null) cachedInfo!! else {
                    executeInfoWithFallback(url).also { cachedUrl = url; cachedInfo = it }
                }

                val title = info.optString("title", "YouTube_Video")
                val safeTitle = SubtitleHelper.sanitizeFileName(title)
                _state.update { it.copy(title = title, status = "Downloading video...") }
                log("Title: $title")

                val fmt = if (selected != null) {
                    val h = selected.rawHeight.takeIf { it in 144..4320 } ?: selected.qualityP
                    if (selected.isVideoOnly) {
                        "${selected.formatId}+ba[acodec^=opus]/${selected.formatId}+ba/bv*[height<=$h]+ba[acodec^=opus]/bv*[height<=$h]+ba/bv*+ba/b"
                    } else {
                        "${selected.formatId}+ba[acodec^=opus]/${selected.formatId}/bv*[height<=$h]+ba/b/bv*+ba/b"
                    }
                } else "bv*+ba[acodec^=opus]/bv*+ba/bv*+ba/b"

                val expectTwo = selected?.isVideoOnly ?: true
                val dlReq = YoutubeDLRequest(url).apply {
                    addOption("-f", fmt)
                    addOption("--merge-output-format", "mkv")
                    addOption("--no-playlist")
                    addOption("--force-overwrites")
                    addOption("--newline")
                    addOption("-o", File(workDir, "media.%(ext)s").absolutePath)
                }

                var streamIdx = 0
                var lastPct = -1
                YoutubeDL.getInstance().execute(dlReq, PROCESS_ID) { progress, _, line ->
                    if (line.contains("[download] Destination:")) {
                        streamIdx++; lastPct = -1
                        if (streamIdx >= 2) {
                            _state.update {
                                it.copy(status = "Downloading best Opus audio...", videoProgress = 100, videoDetail = "100% Done!")
                            }
                        }
                    } else if (line.contains("[Merger]") || line.contains("Merging formats")) {
                        _state.update {
                            it.copy(
                                status = "Merging video and Opus audio...",
                                videoProgress = 100, videoDetail = "100% Done!",
                                audioProgress = 100, audioDetail = "100% Done!"
                            )
                        }
                    }
                    if (progress >= 0f) {
                        val pct = progress.roundToInt().coerceIn(0, 100)
                        if (streamIdx == 0) streamIdx = 1
                        if (expectTwo && streamIdx == 1 && lastPct >= 95 && pct <= 15) {
                            streamIdx = 2
                            _state.update {
                                it.copy(status = "Downloading best Opus audio...", videoProgress = 100, videoDetail = "100% Done!")
                            }
                        }
                        lastPct = pct
                        val spd = Regex("""\d+(?:\.\d+)?\s*[KMG]i?B/s""").find(line)?.value ?: ""
                        val detail = if (spd.isNotBlank()) "$pct%  $spd" else "$pct%"
                        if (streamIdx <= 1) _state.update { it.copy(videoProgress = pct, videoDetail = detail) }
                        else _state.update { it.copy(audioProgress = pct, audioDetail = detail) }
                    }
                }

                _state.update {
                    it.copy(
                        videoProgress = 100, videoDetail = "100% Done!",
                        audioProgress = 100, audioDetail = if (expectTwo) "100% Done!" else "Included!"
                    )
                }

                val videoFile = workDir.listFiles()
                    ?.filter { it.isFile && it.name.startsWith("media.") && !it.name.endsWith(".part") }
                    ?.maxByOrNull { it.length() }
                    ?: throw IllegalStateException("Downloaded video file not found.")

                log("Media ready (${SubtitleHelper.formatSize(videoFile.length())})")
                _state.update { it.copy(status = "Looking for subtitles...") }

                var (hiCues, enCues, origCues) = SubtitleHelper.getTracksFromInfo(info, ::log)
                if (hiCues == null && enCues == null && origCues == null) {
                    val fb = SubtitleHelper.fetchSubsViaYtDlp(url, workDir, PROCESS_ID)
                    hiCues = fb.first; enCues = fb.second; origCues = fb.third
                }

                var finalFile = videoFile
                if (hiCues == null && enCues == null && origCues == null) {
                    log("No subtitles found. Saving video and audio only.")
                } else {
                    if (enCues != null && !SubtitleHelper.isMostlyLatin(enCues)) {
                        origCues = enCues; enCues = null
                    }
                    if (enCues == null) {
                        val src = hiCues ?: origCues!!
                        _state.update { it.copy(status = "Translating English subtitles...", subLabel = "English Translate") }
                        enCues = SubtitleHelper.translateCues(src, "en") { pct, d, t ->
                            _state.update { it.copy(subProgress = pct, subDetail = "$pct%  ($d/$t)") }
                        }
                    }
                    if (hiCues == null) {
                        val src = enCues ?: origCues!!
                        _state.update { it.copy(status = "Translating Hindi subtitles...", subLabel = "Hindi Translate") }
                        hiCues = SubtitleHelper.translateCues(src, "hi") { pct, d, t ->
                            _state.update { it.copy(subProgress = pct, subDetail = "$pct%  ($d/$t)") }
                        }
                    }
                    val hiSrt = File(workDir, "hi.srt")
                    val enSrt = File(workDir, "en.srt")
                    SubtitleHelper.saveSrt(hiCues!!, hiSrt)
                    SubtitleHelper.saveSrt(enCues!!, enSrt)

                    _state.update { it.copy(status = "Merging Hindi & English subtitles...") }
                    val mergedFile = File(workDir, "merged.mkv")
                    if (SubtitleHelper.mergeWithFfmpeg(appCtx, videoFile, hiSrt, enSrt, mergedFile, ::log) &&
                        mergedFile.exists() && mergedFile.length() > 0L) {
                        finalFile = mergedFile
                        log("Merge complete!")
                    } else log("FFmpeg merge failed, original video saving.")
                }

                _state.update { it.copy(status = "Saving to Downloads/SubTube...") }
                val ext = finalFile.extension.ifBlank { "mkv" }
                val savedUri = SubtitleHelper.saveToDownloads(appCtx, finalFile, "$safeTitle.$ext")
                log("Saved: Downloads/SubTube/$safeTitle.$ext")
                _state.update {
                    it.copy(
                        busy = false, status = "Done! Saved to Downloads/SubTube.",
                        subProgress = if (hiCues != null || enCues != null) 100 else it.subProgress,
                        savedUri = savedUri
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("Error: ${e.message}")
                _state.update { it.copy(busy = false, status = "Error: ${e.message}") }
            } finally {
                workDir.deleteRecursively()
            }
        }
    }
}

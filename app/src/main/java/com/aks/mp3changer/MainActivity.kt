package com.aks.mp3changer

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var selectedUri: Uri? = null
    private var selectedName: String = ""
    private var selectedSize: Long = 0L
    private var selectedDurationSec: Double = 0.0

    private var activeSessionId: Long? = null
    private var isProcessing: Boolean = false
    private var mediaPlayer: MediaPlayer? = null

    private val openDocLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        try {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: Exception) {}

        ioScope.launch {
            val (name, size) = queryFileMeta(uri)
            var durSec = getDurationFromUri(uri)
            if (durSec <= 0.0) {
                try {
                    val safProbe = FFmpegKitConfig.getSafParameterForRead(this@MainActivity, uri)
                    val info = FFprobeKit.getMediaInformation(safProbe)
                    durSec = info.mediaInformation?.duration?.toDoubleOrNull() ?: 0.0
                } catch (_: Exception) {}
            }

            selectedUri = uri
            selectedName = name
            selectedSize = size
            selectedDurationSec = durSec

            val payload = JSONObject().apply {
                put("name", name)
                put("size", formatSize(size))
                put("duration", formatDuration(durSec))
                put("isMp3", name.lowercase(Locale.US).endsWith(".mp3"))
            }
            callJs("window.onFilePicked", payload.toString())
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            webViewClient = WebViewClient()
            addJavascriptInterface(AppBridge(), "AndroidBridge")
            loadUrl("file:///android_asset/index.html")
        }
        setContentView(webView)
    }

    override fun onDestroy() {
        super.onDestroy()
        stopAudioInternal()
        FFmpegKit.cancel()
        ioScope.cancel()
    }

    private fun callJs(fnName: String, jsonStr: String) {
        val quoted = JSONObject.quote(jsonStr)
        runOnUiThread {
            webView.evaluateJavascript("$fnName($quoted);", null)
        }
    }

    private fun setKeepScreenOn(enable: Boolean) {
        runOnUiThread {
            if (enable) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun queryFileMeta(uri: Uri): Pair<String, Long> {
        var name = "media_file"
        var size = 0L
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0) name = cursor.getString(nameIdx) ?: name
                if (sizeIdx >= 0) size = cursor.getLong(sizeIdx)
            }
        }
        return Pair(name, size)
    }

    private fun getDurationFromUri(uri: Uri): Double {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(this, uri)
            val ms = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            ms / 1000.0
        } catch (_: Exception) {
            0.0
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
    }

    private fun getDurationFromFile(file: File): Double {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            val ms = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            ms / 1000.0
        } catch (_: Exception) {
            0.0
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
    }

    private fun parseTimeToSec(t: String): Double {
        val s = t.trim()
        if (s.isEmpty()) return 0.0
        if (!s.contains(":")) return s.toDoubleOrNull() ?: 0.0
        val parts = s.split(":").map { it.trim().toDoubleOrNull() ?: 0.0 }
        return when (parts.size) {
            2 -> parts[0] * 60.0 + parts[1]
            3 -> parts[0] * 3600.0 + parts[1] * 60.0 + parts[2]
            else -> 0.0
        }
    }

    private fun formatDuration(sec: Double): String {
        val s = sec.toLong().coerceAtLeast(0L)
        val h = s / 3600
        val m = (s % 3600) / 60
        val r = s % 60
        return if (h > 0) String.format(Locale.US, "%02d:%02d:%02d", h, m, r)
        else String.format(Locale.US, "%02d:%02d", m, r)
    }

    private fun formatSize(bytes: Long): String {
        return when {
            bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            bytes < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
            else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
        }
    }

    private fun sanitizeName(raw: String): String {
        val noExt = raw.substringBeforeLast('.')
        val cleaned = noExt.replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_").trim('_')
        return if (cleaned.isNotEmpty()) cleaned.take(50) else "aks_audio"
    }

    private fun emitProgress(pct: Int, msg: String, cur: String, tot: String, speed: String) {
        val obj = JSONObject().apply {
            put("progress", pct.coerceIn(0, 100))
            put("message", msg)
            put("currentTime", cur)
            put("totalTime", tot)
            put("speed", speed)
        }
        callJs("window.onJobProgress", obj.toString())
    }

    private suspend fun runFFmpeg(
        args: List<String>,
        totalSec: Double,
        startPct: Int,
        endPct: Int,
        stageLabel: String
    ): Pair<Boolean, String> {
        val deferred = CompletableDeferred<Pair<Boolean, String>>()
        var lastEmit = 0L
        emitProgress(startPct, stageLabel, "00:00", formatDuration(totalSec), "...")

        val session = FFmpegKit.executeWithArgumentsAsync(
            args.toTypedArray(),
            { completed ->
                val rc = completed.returnCode
                when {
                    ReturnCode.isSuccess(rc) -> deferred.complete(Pair(true, ""))
                    ReturnCode.isCancel(rc) -> deferred.complete(Pair(false, "လုပ်ဆောင်မှုကို ရပ်တန့်လိုက်ပါပြီ"))
                    else -> {
                        val err = completed.output ?: "FFmpeg processing failed"
                        deferred.complete(Pair(false, err.takeLast(280)))
                    }
                }
            },
            { _ -> },
            { stats ->
                val now = System.currentTimeMillis()
                if (now - lastEmit >= 250L) {
                    lastEmit = now
                    val curSec = stats.time.toDouble() / 1000.0
                    val spd = stats.speed.toDouble()
                    val spdStr = if (spd > 0.0) String.format(Locale.US, "%.1fx", spd) else "..."
                    val ratio = if (totalSec > 0.0) (curSec / totalSec).coerceIn(0.0, 1.0) else 0.0
                    val pct = (startPct + ratio * (endPct - startPct)).toInt()
                    emitProgress(pct, stageLabel, formatDuration(curSec), formatDuration(totalSec), spdStr)
                }
            }
        )
        activeSessionId = session.sessionId
        return deferred.await()
    }

    private fun saveMp3ToDownloads(file: File, folderName: String): Uri? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, file.name)
                    put(MediaStore.Downloads.MIME_TYPE, "audio/mpeg")
                    put(
                        MediaStore.Downloads.RELATIVE_PATH,
                        "${Environment.DIRECTORY_DOWNLOADS}/AKS_MP3_Changer/$folderName"
                    )
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return null
                contentResolver.openOutputStream(uri)?.use { out ->
                    file.inputStream().use { inp -> inp.copyTo(out) }
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
                uri
            } else {
                val values = ContentValues().apply {
                    put(MediaStore.Audio.Media.DISPLAY_NAME, file.name)
                    put(MediaStore.Audio.Media.MIME_TYPE, "audio/mpeg")
                }
                val uri = contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return null
                contentResolver.openOutputStream(uri)?.use { out ->
                    file.inputStream().use { inp -> inp.copyTo(out) }
                }
                uri
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun saveJobToHistory(folderName: String, totalSize: String, filesArr: JSONArray) {
        val prefs = getSharedPreferences("aks_mp3_history", Context.MODE_PRIVATE)
        val existing = try {
            JSONArray(prefs.getString("jobs", "[]"))
        } catch (_: Exception) {
            JSONArray()
        }
        val entry = JSONObject().apply {
            put("folder", folderName)
            put("totalSize", totalSize)
            put("count", filesArr.length())
            put("files", filesArr)
        }
        val updated = JSONArray()
        updated.put(entry)
        val maxKeep = minOf(existing.length(), 25)
        for (i in 0 until maxKeep) {
            updated.put(existing.get(i))
        }
        prefs.edit().putString("jobs", updated.toString()).apply()
    }

    private fun stopAudioInternal() {
        try {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        } catch (_: Exception) {}
        mediaPlayer = null
    }

    private fun processJob(cfg: JSONObject) {
        val uri = selectedUri
        if (uri == null) {
            callJs("window.onJobError", JSONObject().put("message", "ဖိုင်အရင်ရွေးပေးပါ").toString())
            return
        }
        if (isProcessing) {
            callJs("window.onJobError", JSONObject().put("message", "လက်ရှိအလုပ်မပြီးသေးပါ").toString())
            return
        }

        isProcessing = true
        setKeepScreenOn(true)

        ioScope.launch {
            val workDir = File(cacheDir, "work_${System.currentTimeMillis()}").apply { mkdirs() }
            try {
                val mode = cfg.optString("mode", "convert")
                val bitrate = cfg.optString("bitrate", "64k")
                val channels = cfg.optString("channels", "1")
                val sampleRate = if (bitrate == "32k") "22050" else "44100"
                val splitType = cfg.optString("splitType", "none")
                val splitVal = cfg.optDouble("splitVal", 0.0)
                val keepFull = cfg.optBoolean("keepFull", true)
                val fastCopy = cfg.optBoolean("fastCopy", true)

                val isMp3 = selectedName.lowercase(Locale.US).endsWith(".mp3")
                val baseName = sanitizeName(selectedName)
                val stamp = SimpleDateFormat("MMdd_HHmmss", Locale.US).format(Date())
                val folderName = "${baseName}_$stamp"

                val producedFiles = mutableListOf<File>()

                if (mode == "cut_range") {
                    val startSec = parseTimeToSec(cfg.optString("startTime", "0"))
                    val endSec = parseTimeToSec(cfg.optString("endTime", "0"))
                    if (endSec <= startSec) {
                        throw IllegalArgumentException("End Time သည် Start Time ထက် ကြီးရပါမည်")
                    }
                    val clipDur = endSec - startSec
                    val outFile = File(workDir, "${baseName}_cut.mp3")
                    val safIn = FFmpegKitConfig.getSafParameterForRead(this@MainActivity, uri)

                    val args = if (isMp3 && fastCopy) {
                        listOf("-y", "-ss", startSec.toString(), "-i", safIn, "-t", clipDur.toString(), "-c", "copy", outFile.absolutePath)
                    } else {
                        listOf(
                            "-y", "-ss", startSec.toString(), "-i", safIn, "-t", clipDur.toString(),
                            "-vn", "-map", "0:a:0",
                            "-c:a", "libmp3lame", "-b:a", bitrate, "-ac", channels, "-ar", sampleRate,
                            "-threads", "0", outFile.absolutePath
                        )
                    }
                    val (ok, err) = runFFmpeg(args, clipDur, 5, 92, "အပိုင်းဖြတ်နေသည်...")
                    if (!ok) throw RuntimeException(err)
                    producedFiles.add(outFile)
                } else {
                    val fastDirectSplit = (mode == "split_only" && isMp3 && fastCopy && splitType != "none")
                    var fullMp3File: File? = null

                    if (!fastDirectSplit) {
                        fullMp3File = File(workDir, "${baseName}_full.mp3")
                        val safIn = FFmpegKitConfig.getSafParameterForRead(this@MainActivity, uri)
                        val endPct = if (splitType != "none") 80 else 92
                        val args = listOf(
                            "-y", "-i", safIn, "-vn", "-map", "0:a:0",
                            "-c:a", "libmp3lame", "-b:a", bitrate, "-ac", channels, "-ar", sampleRate,
                            "-threads", "0", fullMp3File.absolutePath
                        )
                        val (ok, err) = runFFmpeg(args, selectedDurationSec, 3, endPct, "MP3 ပြောင်းနေသည်...")
                        if (!ok) throw RuntimeException(err)
                        if (splitType == "none" || keepFull) {
                            producedFiles.add(fullMp3File)
                        }
                    }

                    if (splitType == "duration" || splitType == "parts") {
                        val actualDur = if (fullMp3File != null && fullMp3File.exists()) {
                            val d = getDurationFromFile(fullMp3File)
                            if (d > 0.0) d else selectedDurationSec
                        } else {
                            selectedDurationSec
                        }

                        val segSec = if (splitType == "duration") {
                            splitVal
                        } else {
                            val parts = splitVal.toInt().coerceAtLeast(2)
                            if (actualDur > 0.0) ceil((actualDur / parts) * 100.0) / 100.0 else 300.0
                        }
                        if (segSec < 5.0) {
                            throw IllegalArgumentException("တစ်ပိုင်းလျှင် အနည်းဆုံး 5 စက္ကန့် ဖြစ်ရမည်")
                        }

                        val inputParam = if (fastDirectSplit) {
                            FFmpegKitConfig.getSafParameterForRead(this@MainActivity, uri)
                        } else {
                            fullMp3File!!.absolutePath
                        }

                        val pattern = File(workDir, "${baseName}_part_%03d.mp3").absolutePath
                        val splitArgs = listOf(
                            "-y", "-i", inputParam,
                            "-f", "segment", "-segment_time", segSec.toString(),
                            "-segment_start_number", "1", "-reset_timestamps", "1",
                            "-c", "copy", pattern
                        )
                        val startP = if (fastDirectSplit) 5 else 81
                        val (ok, err) = runFFmpeg(splitArgs, actualDur, startP, 93, "အပိုင်းခွဲနေသည်...")
                        if (!ok) throw RuntimeException(err)

                        val parts = workDir.listFiles { f ->
                            f.name.startsWith("${baseName}_part_") && f.name.endsWith(".mp3")
                        }?.sortedBy { it.name } ?: emptyList()
                        producedFiles.addAll(parts)
                    }
                }

                emitProgress(95, "Download/AKS_MP3_Changer ထဲ သိမ်းနေသည်...", "", "", "")
                val resultArr = JSONArray()
                var totalBytes = 0L

                for (f in producedFiles) {
                    if (!f.exists()) continue
                    val sz = f.length()
                    totalBytes += sz
                    val dur = formatDuration(getDurationFromFile(f))
                    val savedUri = saveMp3ToDownloads(f, folderName)
                    if (savedUri != null) {
                        resultArr.put(JSONObject().apply {
                            put("name", f.name)
                            put("uri", savedUri.toString())
                            put("size", formatSize(sz))
                            put("duration", dur)
                        })
                    }
                }

                val totalSizeStr = formatSize(totalBytes)
                saveJobToHistory(folderName, totalSizeStr, resultArr)

                val donePayload = JSONObject().apply {
                    put("folder", "Download/AKS_MP3_Changer/$folderName")
                    put("totalSize", totalSizeStr)
                    put("files", resultArr)
                }
                callJs("window.onJobDone", donePayload.toString())
            } catch (e: Exception) {
                callJs("window.onJobError", JSONObject().put("message", e.message ?: "Error ဖြစ်သွားပါသည်").toString())
            } finally {
                workDir.deleteRecursively()
                activeSessionId = null
                isProcessing = false
                setKeepScreenOn(false)
            }
        }
    }

    inner class AppBridge {
        @JavascriptInterface
        fun pickFile() {
            runOnUiThread {
                openDocLauncher.launch(arrayOf("video/*", "audio/*"))
            }
        }

        @JavascriptInterface
        fun startJob(jsonConfig: String) {
            try {
                processJob(JSONObject(jsonConfig))
            } catch (e: Exception) {
                callJs("window.onJobError", JSONObject().put("message", e.message ?: "Invalid config").toString())
            }
        }

        @JavascriptInterface
        fun cancelJob() {
            val sid = activeSessionId
            if (sid != null) FFmpegKit.cancel(sid) else FFmpegKit.cancel()
        }

        @JavascriptInterface
        fun playAudio(uriStr: String) {
            runOnUiThread {
                stopAudioInternal()
                try {
                    mediaPlayer = MediaPlayer().apply {
                        setDataSource(this@MainActivity, Uri.parse(uriStr))
                        setOnCompletionListener {
                            callJs("window.onAudioEnded", "{}")
                        }
                        prepare()
                        start()
                    }
                } catch (_: Exception) {
                    callJs("window.onAudioEnded", "{}")
                }
            }
        }

        @JavascriptInterface
        fun stopAudio() {
            runOnUiThread { stopAudioInternal() }
        }

        @JavascriptInterface
        fun shareFile(uriStr: String) {
            runOnUiThread {
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "audio/mpeg"
                    putExtra(Intent.EXTRA_STREAM, Uri.parse(uriStr))
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(intent, "MP3 ပို့မယ် (Telegram / CapCut)"))
            }
        }

        @JavascriptInterface
        fun shareMultiple(jsonUris: String) {
            runOnUiThread {
                try {
                    val arr = JSONArray(jsonUris)
                    val uris = ArrayList<Uri>()
                    for (i in 0 until arr.length()) {
                        uris.add(Uri.parse(arr.getString(i)))
                    }
                    if (uris.isEmpty()) return@runOnUiThread
                    val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                        type = "audio/mpeg"
                        putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(intent, "MP3 အားလုံးပို့မယ် (${uris.size} ဖိုင်)"))
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun getHistory(): String {
            val prefs = getSharedPreferences("aks_mp3_history", Context.MODE_PRIVATE)
            return prefs.getString("jobs", "[]") ?: "[]"
        }
    }
}

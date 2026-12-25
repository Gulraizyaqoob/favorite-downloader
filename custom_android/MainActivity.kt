package com.favorite.favorite_downloader

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel
import java.io.File
import java.util.concurrent.Executors

class MainActivity : FlutterActivity() {
    private val METHOD_CHANNEL = "com.favorite.downloader/methods"
    private val PROGRESS_CHANNEL = "com.favorite.downloader/progress"
    private val AUDIO_PROGRESS_CHANNEL = "com.favorite.downloader/audio_progress"
    private val PREFS_NAME = "favorite_downloader_prefs"

    private val executor = Executors.newCachedThreadPool()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioLock = Any()

    private var downloadEventSink: EventChannel.EventSink? = null
    private var audioEventSink: EventChannel.EventSink? = null
    private var currentProcessId: String? = null

    private var mediaPlayer: MediaPlayer? = null
    private var previewEndMs: Int? = null
    private var isAudioPolling = false

    private val pctRegex = Regex("(\\d+(?:\\.\\d+)?)%")
    private val sizeRegex = Regex("of\\s+~?\\s*([0-9.]+[KMGTP]?i?B)")
    private val speedRegex = Regex("at\\s+([0-9.]+[KMGTP]?i?B/s)")
    private val etaRegex = Regex("ETA\\s+([0-9:]+)")

    private val audioPollRunnable = object : Runnable {
        override fun run() {
            var pos = 0
            var dur = 0
            var playing = false

            synchronized(audioLock) {
                val mp = mediaPlayer
                if (mp != null) {
                    try {
                        dur = mp.duration
                        pos = mp.currentPosition
                        playing = mp.isPlaying

                        val limit = previewEndMs
                        if (playing && limit != null && pos >= limit) {
                            mp.pause()
                            mp.seekTo(limit)
                            pos = limit
                            playing = false
                            previewEndMs = null
                        }
                    } catch (_: Throwable) {
                        playing = false
                    }
                }
            }

            audioEventSink?.success(
                mapOf(
                    "position" to pos,
                    "duration" to dur,
                    "isPlaying" to playing
                )
            )

            if (playing && isAudioPolling) {
                mainHandler.postDelayed(this, 100)
            } else {
                isAudioPolling = false
            }
        }
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)

        EventChannel(flutterEngine.dartExecutor.binaryMessenger, PROGRESS_CHANNEL)
            .setStreamHandler(object : EventChannel.StreamHandler {
                override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                    downloadEventSink = events
                }

                override fun onCancel(arguments: Any?) {
                    downloadEventSink = null
                }
            })

        EventChannel(flutterEngine.dartExecutor.binaryMessenger, AUDIO_PROGRESS_CHANNEL)
            .setStreamHandler(object : EventChannel.StreamHandler {
                override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                    audioEventSink = events
                }

                override fun onCancel(arguments: Any?) {
                    audioEventSink = null
                }
            })

        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, METHOD_CHANNEL)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "getLanguage" -> {
                        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        result.success(prefs.getString("lang", "en") ?: "en")
                    }

                    "setLanguage" -> {
                        val lang = call.argument<String>("lang") ?: "en"
                        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        prefs.edit().putString("lang", lang).apply()
                        result.success(true)
                    }

                    "hasStoragePermission" -> {
                        result.success(hasPublicStorageAccess())
                    }

                    "requestPermission" -> {
                        requestStoragePermission()
                        result.success(true)
                    }

                    "initEngine" -> {
                        executor.execute {
                            try {
                                YoutubeDL.getInstance().init(applicationContext)
                                FFmpeg.getInstance().init(applicationContext)
                                runOnUiThread { result.success(true) }
                            } catch (e: Throwable) {
                                runOnUiThread {
                                    result.error(
                                        "INIT_ERROR",
                                        "${e.javaClass.simpleName}: ${e.localizedMessage ?: e.toString()}",
                                        null
                                    )
                                }
                            }
                        }
                    }

                    "download" -> {
                        val url = call.argument<String>("url") ?: ""
                        val mode = call.argument<String>("mode") ?: "video"
                        val quality = call.argument<String>("quality") ?: "1080"
                        val audioBitrate = call.argument<String>("audioBitrate") ?: "192"
                        startDownload(url, mode, quality, audioBitrate, result)
                    }

                    "cancelDownload" -> {
                        try {
                            currentProcessId?.let {
                                YoutubeDL.getInstance().destroyProcessById(it)
                            }
                        } catch (_: Throwable) {
                        }
                        result.success(true)
                    }

                    "listFiles" -> {
                        try {
                            val files = getOutputDirectory()
                                .listFiles()
                                ?.filter { it.isFile }
                                ?.sortedByDescending { it.lastModified() }
                                ?.map {
                                    mapOf(
                                        "name" to it.name,
                                        "path" to it.absolutePath,
                                        "size" to formatFileSize(it.length())
                                    )
                                }
                                ?: emptyList()
                            result.success(files)
                        } catch (_: Throwable) {
                            result.success(emptyList<Map<String, String>>())
                        }
                    }

                    "audioLoad" -> {
                        val path = call.argument<String>("path") ?: ""
                        loadAudio(path, result)
                    }

                    "audioPlay" -> {
                        val fromMs = call.argument<Int>("fromMs")
                        val endMs = call.argument<Int>("endMs")
                        playAudio(fromMs, endMs)
                        result.success(true)
                    }

                    "audioPause" -> {
                        pauseAudio()
                        result.success(true)
                    }

                    "audioStop" -> {
                        stopAudio()
                        result.success(true)
                    }

                    "audioSeek" -> {
                        val pos = call.argument<Int>("positionMs") ?: 0
                        seekAudio(pos)
                        result.success(true)
                    }

                    "cutAudio" -> {
                        val inputPath = call.argument<String>("inputPath") ?: ""
                        val startTime = call.argument<String>("startTime") ?: "00:00"
                        val endTime = call.argument<String>("endTime") ?: "00:30"
                        val outputName = call.argument<String>("outputName") ?: "ringtone_cut"
                        cutWithFfmpeg(inputPath, startTime, endTime, outputName, result)
                    }

                    "updateYtdlp" -> {
                        executor.execute {
                            try {
                                val status = YoutubeDL.getInstance()
                                    .updateYoutubeDL(applicationContext)
                                runOnUiThread { result.success(status?.name ?: "DONE") }
                            } catch (e: Throwable) {
                                runOnUiThread {
                                    result.error(
                                        "UPDATE_ERROR",
                                        "${e.javaClass.simpleName}: ${e.localizedMessage ?: e.toString()}",
                                        null
                                    )
                                }
                            }
                        }
                    }

                    else -> result.notImplemented()
                }
            }
    }

    override fun onDestroy() {
        isAudioPolling = false
        mainHandler.removeCallbacks(audioPollRunnable)
        synchronized(audioLock) {
            try {
                mediaPlayer?.release()
            } catch (_: Throwable) {
            }
            mediaPlayer = null
        }
        super.onDestroy()
    }

    private fun formatFileSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format("%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format("%.1f MB", mb)
        val gb = mb / 1024.0
        return String.format("%.2f GB", gb)
    }

    private fun hasPublicStorageAccess(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Environment.isExternalStorageManager()
            } else {
                ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                ) == PackageManager.PERMISSION_GRANTED
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun requestStoragePermission() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (!Environment.isExternalStorageManager()) {
                    try {
                        val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                        intent.data = Uri.parse("package:$packageName")
                        startActivity(intent)
                    } catch (_: Throwable) {
                        try {
                            val intent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                            startActivity(intent)
                        } catch (_: Throwable) {
                        }
                    }
                }
            } else {
                val perms = arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                )
                if (ContextCompat.checkSelfPermission(
                        this,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    ActivityCompat.requestPermissions(this, perms, 101)
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun getOutputDirectory(): File {
        val baseDir = if (hasPublicStorageAccess()) {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        } else {
            getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
        }

        val appDir = File(baseDir, "FavoriteDownloader")
        if (!appDir.exists()) appDir.mkdirs()
        return appDir
    }

    private fun loadAudio(path: String, result: MethodChannel.Result) {
        executor.execute {
            try {
                isAudioPolling = false
                mainHandler.removeCallbacks(audioPollRunnable)

                val duration: Int
                synchronized(audioLock) {
                    try {
                        mediaPlayer?.stop()
                    } catch (_: Throwable) {
                    }
                    try {
                        mediaPlayer?.release()
                    } catch (_: Throwable) {
                    }
                    mediaPlayer = null
                    previewEndMs = null

                    val mp = MediaPlayer()
                    mp.setDataSource(path)
                    mp.prepare()
                    mp.setOnCompletionListener {
                        isAudioPolling = false
                        mainHandler.removeCallbacks(audioPollRunnable)
                        previewEndMs = null
                        audioEventSink?.success(
                            mapOf(
                                "position" to mp.duration,
                                "duration" to mp.duration,
                                "isPlaying" to false
                            )
                        )
                    }
                    mediaPlayer = mp
                    duration = mp.duration
                }

                runOnUiThread {
                    audioEventSink?.success(
                        mapOf(
                            "position" to 0,
                            "duration" to duration,
                            "isPlaying" to false
                        )
                    )
                    result.success(duration)
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    result.error(
                        "AUDIO_LOAD_ERROR",
                        "${e.javaClass.simpleName}: ${e.localizedMessage ?: "Failed to load audio"}",
                        null
                    )
                }
            }
        }
    }

    private fun playAudio(fromMs: Int?, endMs: Int?) {
        try {
            synchronized(audioLock) {
                val mp = mediaPlayer ?: return
                previewEndMs = endMs
                if (fromMs != null) {
                    val safePos = fromMs.coerceIn(0, mp.duration.coerceAtLeast(0))
                    mp.seekTo(safePos)
                }
                if (!mp.isPlaying) {
                    mp.start()
                }
            }
            if (!isAudioPolling) {
                isAudioPolling = true
                mainHandler.removeCallbacks(audioPollRunnable)
                mainHandler.post(audioPollRunnable)
            }
        } catch (_: Throwable) {
        }
    }

    private fun pauseAudio() {
        isAudioPolling = false
        mainHandler.removeCallbacks(audioPollRunnable)
        var pos = 0
        var dur = 0
        try {
            synchronized(audioLock) {
                val mp = mediaPlayer ?: return
                previewEndMs = null
                if (mp.isPlaying) {
                    mp.pause()
                }
                pos = mp.currentPosition
                dur = mp.duration
            }
            audioEventSink?.success(
                mapOf(
                    "position" to pos,
                    "duration" to dur,
                    "isPlaying" to false
                )
            )
        } catch (_: Throwable) {
        }
    }

    private fun stopAudio() {
        isAudioPolling = false
        mainHandler.removeCallbacks(audioPollRunnable)
        var dur = 0
        try {
            synchronized(audioLock) {
                val mp = mediaPlayer ?: return
                previewEndMs = null
                if (mp.isPlaying) {
                    mp.pause()
                }
                mp.seekTo(0)
                dur = mp.duration
            }
            audioEventSink?.success(
                mapOf(
                    "position" to 0,
                    "duration" to dur,
                    "isPlaying" to false
                )
            )
        } catch (_: Throwable) {
        }
    }

    private fun seekAudio(positionMs: Int) {
        var pos = 0
        var dur = 0
        var playing = false
        try {
            synchronized(audioLock) {
                val mp = mediaPlayer ?: return
                dur = mp.duration
                pos = positionMs.coerceIn(0, dur.coerceAtLeast(0))
                mp.seekTo(pos)
                playing = mp.isPlaying
            }
            audioEventSink?.success(
                mapOf(
                    "position" to pos,
                    "duration" to dur,
                    "isPlaying" to playing
                )
            )
        } catch (_: Throwable) {
        }
    }

    private fun startDownload(
        url: String,
        mode: String,
        quality: String,
        audioBitrate: String,
        result: MethodChannel.Result
    ) {
        executor.execute {
            try {
                val outDir = getOutputDirectory()
                val beforeFiles = outDir.listFiles()?.map { it.absolutePath }?.toSet() ?: emptySet()

                val request = YoutubeDLRequest(url)
                request.addOption("--newline")
                request.addOption("--progress")
                request.addOption("--no-playlist")
                request.addOption("--no-mtime")
                request.addOption("--no-warnings")
                request.addOption("--force-ipv4")
                request.addOption("--socket-timeout", "15")
                request.addOption("--concurrent-fragments", "4")

                // Speed up YouTube link extraction by preferring mobile clients (avoids slow JS decryption)
                val lowerUrl = url.lowercase()
                if (lowerUrl.contains("youtube.com") || lowerUrl.contains("youtu.be")) {
                    request.addOption("--extractor-args", "youtube:player_client=android_vr,android,web")
                }

                request.addOption("-o", "${outDir.absolutePath}/%(title).80s.%(ext)s")

                if (mode == "audio") {
                    request.addOption("-x")
                    request.addOption("--audio-format", "mp3")
                    request.addOption("--audio-quality", "${audioBitrate}K")
                } else {
                    val formatSelector = if (quality == "best") {
                        "bestvideo[ext=mp4]+bestaudio[ext=m4a]/bestvideo+bestaudio/best"
                    } else {
                        "bestvideo[height<=${quality}][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=${quality}]+bestaudio/best[height<=${quality}]/best"
                    }
                    request.addOption("-f", formatSelector)
                    request.addOption("--merge-output-format", "mp4")
                }

                val processId = "dl_${System.currentTimeMillis()}"
                currentProcessId = processId

                var lastDetectedFile: String? = null

                YoutubeDL.getInstance().execute(request, processId) { progress, eta, line ->
                    val trimmed = line.trim()

                    when {
                        trimmed.startsWith("[Merger] Merging formats into \"") -> {
                            lastDetectedFile = trimmed
                                .removePrefix("[Merger] Merging formats into \"")
                                .removeSuffix("\"")
                        }
                        trimmed.startsWith("[ExtractAudio] Destination: ") -> {
                            lastDetectedFile = trimmed.removePrefix("[ExtractAudio] Destination: ").trim()
                        }
                        trimmed.startsWith("[download] Destination: ") -> {
                            lastDetectedFile = trimmed.removePrefix("[download] Destination: ").trim()
                        }
                        trimmed.contains("has already been downloaded") && trimmed.startsWith("[download] ") -> {
                            lastDetectedFile = trimmed
                                .removePrefix("[download] ")
                                .substringBefore(" has already been downloaded")
                                .trim()
                        }
                    }

                    val parsedPct = pctRegex.find(trimmed)?.groupValues?.get(1)?.toDoubleOrNull()
                    val finalPct = when {
                        progress >= 0f -> progress.toDouble()
                        parsedPct != null -> parsedPct
                        else -> -1.0
                    }

                    val speed = speedRegex.find(trimmed)?.groupValues?.get(1) ?: ""
                    val totalSize = sizeRegex.find(trimmed)?.groupValues?.get(1) ?: ""
                    val etaStr = etaRegex.find(trimmed)?.groupValues?.get(1) ?: ""

                    val phase = when {
                        trimmed.startsWith("[Merger]") ||
                            trimmed.startsWith("[ExtractAudio]") ||
                            trimmed.startsWith("[Fixup") ||
                            trimmed.startsWith("[VideoRemuxer]") -> "processing"
                        finalPct >= 0.0 || speed.isNotEmpty() -> "downloading"
                        else -> "fetching"
                    }

                    runOnUiThread {
                        downloadEventSink?.success(
                            mapOf(
                                "progress" to finalPct,
                                "eta" to eta,
                                "etaText" to etaStr,
                                "speed" to speed,
                                "totalSize" to totalSize,
                                "phase" to phase,
                                "line" to trimmed
                            )
                        )
                    }
                }

                val savedPath = when {
                    lastDetectedFile != null && File(lastDetectedFile!!).isFile -> lastDetectedFile!!
                    else -> {
                        val newestNew = outDir.listFiles()
                            ?.filter { it.isFile && !beforeFiles.contains(it.absolutePath) }
                            ?.maxByOrNull { it.lastModified() }
                        newestNew?.absolutePath
                            ?: outDir.listFiles()
                                ?.filter { it.isFile }
                                ?.maxByOrNull { it.lastModified() }
                                ?.absolutePath
                            ?: outDir.absolutePath
                    }
                }

                if (File(savedPath).isFile) {
                    MediaScannerConnection.scanFile(
                        applicationContext,
                        arrayOf(savedPath),
                        null,
                        null
                    )
                }

                runOnUiThread { result.success(savedPath) }
            } catch (e: Throwable) {
                runOnUiThread {
                    result.error(
                        "DOWNLOAD_ERROR",
                        "${e.javaClass.simpleName}: ${e.localizedMessage ?: "Download failed"}",
                        null
                    )
                }
            } finally {
                currentProcessId = null
            }
        }
    }

    private fun findFfmpegBinary(): File? {
        val nativeBin = File(applicationInfo.nativeLibraryDir, "libffmpeg.so")
        if (nativeBin.exists()) return nativeBin

        val pkgBin = File(noBackupFilesDir, "youtubedl-android/packages/ffmpeg/usr/bin/ffmpeg")
        if (pkgBin.exists()) return pkgBin

        return null
    }

    private fun buildNativeLibraryPath(): String {
        val libDirs = LinkedHashSet<String>()
        libDirs.add(applicationInfo.nativeLibraryDir)

        val packagesRoot = File(noBackupFilesDir, "youtubedl-android/packages")
        // Explicitly include ffmpeg and python lib folders (libc++_shared.so lives inside python/usr/lib!)
        val explicitDirs = listOf(
            File(packagesRoot, "ffmpeg/usr/lib"),
            File(packagesRoot, "python/usr/lib"),
            File(packagesRoot, "aria2c/usr/lib")
        )
        for (dir in explicitDirs) {
            if (dir.isDirectory) {
                libDirs.add(dir.absolutePath)
            }
        }

        // Also dynamically scan all package subfolders containing .so files so no dependency is ever missed
        if (packagesRoot.isDirectory) {
            packagesRoot.walkTopDown().maxDepth(5).forEach { f ->
                if (f.isFile && (f.name.endsWith(".so") || f.name.contains(".so."))) {
                    f.parentFile?.absolutePath?.let { libDirs.add(it) }
                }
            }
        }

        return libDirs.joinToString(File.pathSeparator)
    }

    private fun cutWithFfmpeg(
        inputPath: String,
        startTime: String,
        endTime: String,
        outputName: String,
        result: MethodChannel.Result
    ) {
        executor.execute {
            try {
                val ffmpegBin = findFfmpegBinary()
                    ?: throw Exception("FFmpeg binary not found. Please wait for engine init.")

                val safeName = outputName.replace(Regex("[^a-zA-Z0-9_\\-]"), "_")
                    .ifEmpty { "ringtone_${System.currentTimeMillis()}" }
                val outFile = File(getOutputDirectory(), "${safeName}.mp3")

                val pb = ProcessBuilder(
                    ffmpegBin.absolutePath,
                    "-y",
                    "-i", inputPath,
                    "-ss", startTime,
                    "-to", endTime,
                    "-vn",
                    "-acodec", "libmp3lame",
                    "-b:a", "192k",
                    outFile.absolutePath
                )

                val env = pb.environment()
                env["LD_LIBRARY_PATH"] = buildNativeLibraryPath()
                pb.redirectErrorStream(true)

                val process = pb.start()
                val logs = process.inputStream.bufferedReader().readText()
                val exitCode = process.waitFor()

                if (exitCode == 0 && outFile.exists()) {
                    MediaScannerConnection.scanFile(
                        applicationContext,
                        arrayOf(outFile.absolutePath),
                        null,
                        null
                    )
                    runOnUiThread { result.success(outFile.absolutePath) }
                } else {
                    runOnUiThread {
                        result.error("FFMPEG_ERROR", "Exit $exitCode: ${logs.takeLast(300)}", null)
                    }
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    result.error(
                        "CUT_ERROR",
                        "${e.javaClass.simpleName}: ${e.localizedMessage ?: "Cut failed"}",
                        null
                    )
                }
            }
        }
    }
}

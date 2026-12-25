package com.favorite.favorite_downloader

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.MediaPlayer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class NativeStreamItem(
    val url: String,
    val mimeType: String,
    val height: Int,
    val bitrate: Long,
    val contentLength: Long,
    val isVideo: Boolean,
    val isAudio: Boolean,
    val isMuxed: Boolean
)

data class NativeYouTubeInfo(
    val videoId: String,
    val title: String,
    val author: String,
    val durationSec: Long,
    val userAgent: String,
    val streams: List<NativeStreamItem>,
    val fetchedAtMs: Long
)

class DownloadNotificationService : Service() {

    companion object {
        const val CHANNEL_ID = "favorite_downloader_progress_channel"
        const val DONE_CHANNEL_ID = "favorite_downloader_done_channel"
        const val FOREGROUND_NOTIF_ID = 7001
        const val COMPLETE_NOTIF_ID = 7002

        const val ACTION_START = "com.favorite.downloader.ACTION_START"
        const val ACTION_UPDATE = "com.favorite.downloader.ACTION_UPDATE"
        const val ACTION_FINISH = "com.favorite.downloader.ACTION_FINISH"
        const val ACTION_STOP = "com.favorite.downloader.ACTION_STOP"

        const val EXTRA_TITLE = "title"
        const val EXTRA_TEXT = "text"
        const val EXTRA_PROGRESS = "progress"
        const val EXTRA_INDETERMINATE = "indeterminate"
        const val EXTRA_SUCCESS = "success"

        fun ensureChannels(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

                val progressChannel = NotificationChannel(
                    CHANNEL_ID,
                    "Download Progress",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Shows live download progress, speed, and remaining percentage"
                    setShowBadge(false)
                    enableVibration(false)
                    setSound(null, null)
                }

                val doneChannel = NotificationChannel(
                    DONE_CHANNEL_ID,
                    "Download Alerts",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "Notifies when a download finishes or fails"
                }

                nm.createNotificationChannel(progressChannel)
                nm.createNotificationChannel(doneChannel)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannels(this)
        val action = intent?.action ?: ACTION_START

        when (action) {
            ACTION_START -> {
                val title = intent?.getStringExtra(EXTRA_TITLE) ?: "Favorite Downloader"
                val text = intent?.getStringExtra(EXTRA_TEXT) ?: "Starting download..."
                val notif = buildProgressNotification(title, text, 0, true)
                startForegroundSafe(notif)
            }

            ACTION_UPDATE -> {
                val title = intent?.getStringExtra(EXTRA_TITLE) ?: "Downloading..."
                val text = intent?.getStringExtra(EXTRA_TEXT) ?: ""
                val progress = intent?.getIntExtra(EXTRA_PROGRESS, 0) ?: 0
                val indeterminate = intent?.getBooleanExtra(EXTRA_INDETERMINATE, false) ?: false
                val notif = buildProgressNotification(title, text, progress, indeterminate)
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(FOREGROUND_NOTIF_ID, notif)
            }

            ACTION_FINISH -> {
                val title = intent?.getStringExtra(EXTRA_TITLE) ?: "Download Complete"
                val text = intent?.getStringExtra(EXTRA_TEXT) ?: ""
                val success = intent?.getBooleanExtra(EXTRA_SUCCESS, true) ?: true
                stopForegroundSafe()
                showCompletionNotification(title, text, success)
                stopSelf()
            }

            ACTION_STOP -> {
                stopForegroundSafe()
                stopSelf()
            }
        }

        return START_NOT_STICKY
    }

    private fun startForegroundSafe(notification: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    FOREGROUND_NOTIF_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(FOREGROUND_NOTIF_ID, notification)
            }
        } catch (_: Throwable) {
            try {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(FOREGROUND_NOTIF_ID, notification)
            } catch (_: Throwable) {
            }
        }
    }

    private fun stopForegroundSafe() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Throwable) {
        }
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(FOREGROUND_NOTIF_ID)
        } catch (_: Throwable) {
        }
    }

    private fun createOpenAppIntent(): PendingIntent {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getActivity(this, 100, openIntent, piFlags)
    }

    private fun buildProgressNotification(
        title: String,
        text: String,
        progress: Int,
        indeterminate: Boolean
    ): Notification {
        val clamped = progress.coerceIn(0, 100)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setProgress(100, clamped, indeterminate)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(createOpenAppIntent())
            .build()
    }

    private fun showCompletionNotification(title: String, text: String, success: Boolean) {
        try {
            val icon = if (success) {
                android.R.drawable.stat_sys_download_done
            } else {
                android.R.drawable.stat_notify_error
            }
            val notif = NotificationCompat.Builder(this, DONE_CHANNEL_ID)
                .setSmallIcon(icon)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setContentIntent(createOpenAppIntent())
                .build()
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(COMPLETE_NOTIF_ID, notif)
        } catch (_: Throwable) {
        }
    }
}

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
    @Volatile
    private var downloadCancelledByUser = false
    @Volatile
    private var lastNotifUpdateMs = 0L

    private val prefetchCache = ConcurrentHashMap<String, NativeYouTubeInfo>()

    private var mediaPlayer: MediaPlayer? = null
    private var previewEndMs: Int? = null
    private var isAudioPolling = false

    private val pctRegex = Regex("(\\d+(?:\\.\\d+)?)%")
    private val sizeRegex = Regex("of\\s+~?\\s*([0-9.]+[KMGTP]?i?B)")
    private val speedRegex = Regex("at\\s+([0-9.]+[KMGTP]?i?B/s)")
    private val etaRegex = Regex("ETA\\s+([0-9:]+)")
    private val ytIdRegex = Regex("(?:youtube\\.com/(?:watch\\?.*v=|shorts/|embed/|live/)|youtu\\.be/)([A-Za-z0-9_-]{11})")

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
        DownloadNotificationService.ensureChannels(applicationContext)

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

                    "requestNotificationPermission" -> {
                        requestNotificationPermission()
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

                    "prefetchUrl" -> {
                        val url = call.argument<String>("url") ?: ""
                        executor.execute {
                            try {
                                val videoId = extractYouTubeVideoId(url)
                                if (videoId == null) {
                                    runOnUiThread { result.success(null) }
                                    return@execute
                                }
                                val info = fetchNativeYouTubeInfo(videoId)
                                if (info != null) {
                                    val availableHeights = info.streams
                                        .filter { it.isVideo && it.height > 0 }
                                        .map { it.height }
                                        .distinct()
                                        .sorted()
                                    runOnUiThread {
                                        result.success(
                                            mapOf(
                                                "title" to info.title,
                                                "author" to info.author,
                                                "durationSec" to info.durationSec,
                                                "heights" to availableHeights
                                            )
                                        )
                                    }
                                } else {
                                    runOnUiThread { result.success(null) }
                                }
                            } catch (_: Throwable) {
                                runOnUiThread { result.success(null) }
                            }
                        }
                    }

                    "download" -> {
                        val url = call.argument<String>("url") ?: ""
                        val mode = call.argument<String>("mode") ?: "video"
                        val quality = call.argument<String>("quality") ?: "1080"
                        val audioBitrate = call.argument<String>("audioBitrate") ?: "192"
                        requestNotificationPermission()
                        startHybridDownload(url, mode, quality, audioBitrate, result)
                    }

                    "cancelDownload" -> {
                        downloadCancelledByUser = true
                        try {
                            currentProcessId?.let {
                                YoutubeDL.getInstance().destroyProcessById(it)
                            }
                        } catch (_: Throwable) {
                        }
                        stopDownloadNotification()
                        result.success(true)
                    }

                    "listFiles" -> {
                        try {
                            val files = getOutputDirectory()
                                .listFiles()
                                ?.filter { it.isFile && !it.name.endsWith(".tmp") && !it.name.endsWith(".part") }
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

                    "cutMedia", "cutAudio" -> {
                        val inputPath = call.argument<String>("inputPath") ?: ""
                        val startTime = call.argument<String>("startTime") ?: "00:00"
                        val endTime = call.argument<String>("endTime") ?: "00:30"
                        val outputName = call.argument<String>("outputName") ?: "trimmed_clip"
                        val outputMode = call.argument<String>("outputMode") ?: "audio"
                        cutWithFfmpeg(inputPath, startTime, endTime, outputName, outputMode, result)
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

    // ==================== NATIVE FAST YOUTUBE EXTRACTOR (INNERTUBE) ====================

    private fun extractYouTubeVideoId(url: String): String? {
        return ytIdRegex.find(url)?.groupValues?.get(1)
    }

    private fun fetchNativeYouTubeInfo(videoId: String, forceRefresh: Boolean = false): NativeYouTubeInfo? {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            val cached = prefetchCache[videoId]
            if (cached != null && (now - cached.fetchedAtMs) < 15 * 60 * 1000L) {
                return cached
            }
        }

        val clients = listOf(
            Triple(
                "ANDROID_VR",
                "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
                JSONObject().apply {
                    put("clientName", "ANDROID_VR")
                    put("clientVersion", "1.60.19")
                    put("deviceMake", "Oculus")
                    put("deviceModel", "Quest 3")
                    put("osName", "Android")
                    put("osVersion", "12L")
                    put("androidSdkVersion", 32)
                    put("hl", "en")
                    put("gl", "US")
                }
            ),
            Triple(
                "IOS",
                "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
                JSONObject().apply {
                    put("clientName", "IOS")
                    put("clientVersion", "20.10.4")
                    put("deviceMake", "Apple")
                    put("deviceModel", "iPhone16,2")
                    put("osName", "iPhone")
                    put("osVersion", "18.3.2.22D82")
                    put("hl", "en")
                    put("gl", "US")
                }
            )
        )

        for ((_, userAgent, clientJson) in clients) {
            try {
                val payload = JSONObject().apply {
                    put("videoId", videoId)
                    put("contentCheckOk", true)
                    put("racyCheckOk", true)
                    put("context", JSONObject().apply {
                        put("client", clientJson)
                    })
                }

                val conn = (URL("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
                    .openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 8000
                    readTimeout = 10000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("User-Agent", userAgent)
                    setRequestProperty("Origin", "https://www.youtube.com")
                }

                conn.outputStream.use { os ->
                    os.write(payload.toString().toByteArray(Charsets.UTF_8))
                }

                if (conn.responseCode != 200) {
                    conn.disconnect()
                    continue
                }

                val responseText = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                conn.disconnect()

                val root = JSONObject(responseText)
                val status = root.optJSONObject("playabilityStatus")?.optString("status") ?: ""
                if (status != "OK") continue

                val videoDetails = root.optJSONObject("videoDetails")
                val title = videoDetails?.optString("title")?.takeIf { it.isNotBlank() } ?: "YouTube_$videoId"
                val author = videoDetails?.optString("author") ?: ""
                val durationSec = videoDetails?.optString("lengthSeconds")?.toLongOrNull() ?: 0L

                val streamingData = root.optJSONObject("streamingData") ?: continue
                val parsedStreams = mutableListOf<NativeStreamItem>()

                fun parseArray(arrName: String, muxed: Boolean) {
                    val arr = streamingData.optJSONArray(arrName) ?: return
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val streamUrl = item.optString("url", "")
                        if (streamUrl.isBlank()) continue
                        val mime = item.optString("mimeType", "")
                        val height = item.optInt("height", 0)
                        val bitrate = item.optLong("bitrate", 0L)
                        val contentLen = item.optString("contentLength", "0").toLongOrNull() ?: 0L
                        val isVideo = mime.startsWith("video/")
                        val isAudio = mime.startsWith("audio/") || muxed
                        parsedStreams.add(
                            NativeStreamItem(
                                url = streamUrl,
                                mimeType = mime,
                                height = height,
                                bitrate = bitrate,
                                contentLength = contentLen,
                                isVideo = isVideo,
                                isAudio = isAudio,
                                isMuxed = muxed
                            )
                        )
                    }
                }

                parseArray("adaptiveFormats", false)
                parseArray("formats", true)

                if (parsedStreams.isNotEmpty()) {
                    val info = NativeYouTubeInfo(
                        videoId = videoId,
                        title = title,
                        author = author,
                        durationSec = durationSec,
                        userAgent = userAgent,
                        streams = parsedStreams,
                        fetchedAtMs = System.currentTimeMillis()
                    )
                    prefetchCache[videoId] = info
                    return info
                }
            } catch (_: Throwable) {
                continue
            }
        }
        return null
    }

    private fun downloadUrlNatively(
        streamUrl: String,
        userAgent: String,
        destFile: File,
        expectedBytes: Long,
        progressBasePct: Double,
        progressWeight: Double,
        totalDisplayBytes: Long,
        alreadyDownloadedOffset: Long,
        modeLabel: String,
        engineLabel: String
    ) {
        if (downloadCancelledByUser) throw InterruptedException("Download cancelled")

        var contentLength = expectedBytes
        var supportsRange = false
        val probeConn = (URL(streamUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10000
            readTimeout = 15000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", userAgent)
            setRequestProperty("Accept-Encoding", "identity")
            setRequestProperty("Range", "bytes=0-0")
        }

        val probeCode = probeConn.responseCode
        if (probeCode == 403 || probeCode == 401 || probeCode >= 400) {
            probeConn.disconnect()
            throw Exception("HTTP Error $probeCode")
        }

        if (probeCode == 206) {
            supportsRange = true
            val contentRange = probeConn.getHeaderField("Content-Range") ?: ""
            val totalFromRange = contentRange.substringAfter("/", "").toLongOrNull()
            if (totalFromRange != null && totalFromRange > 0) {
                contentLength = totalFromRange
            }
        } else {
            val headerLen = probeConn.contentLengthLong
            if (headerLen > 0) contentLength = headerLen
        }
        probeConn.disconnect()

        val downloadedAtomic = AtomicLong(0L)
        val startMs = System.currentTimeMillis()
        var lastEmitMs = 0L

        fun emitNativeProgress(force: Boolean = false) {
            val now = System.currentTimeMillis()
            if (!force && (now - lastEmitMs) < 250L) return
            lastEmitMs = now

            val cur = downloadedAtomic.get()
            val denom = if (contentLength > 0) contentLength else maxOf(cur, 1L)
            val streamFrac = (cur.toDouble() / denom.toDouble()).coerceIn(0.0, 1.0)
            val overallPct = (progressBasePct + streamFrac * progressWeight).coerceIn(0.0, 100.0)
            val elapsedSec = maxOf((now - startMs) / 1000.0, 0.2)
            val bytesPerSec = cur / elapsedSec
            val speedStr = formatSpeed(bytesPerSec)

            val effectiveTotal = if (totalDisplayBytes > 0) totalDisplayBytes else contentLength
            val sizeStr = if (effectiveTotal > 0) formatFileSize(effectiveTotal) else formatFileSize(alreadyDownloadedOffset + cur)

            val remainingBytes = maxOf(0L, denom - cur)
            val etaSec = if (bytesPerSec > 100.0 && contentLength > 0) (remainingBytes / bytesPerSec).toLong() else -1L
            val etaStr = if (etaSec >= 0) formatEtaSeconds(etaSec) else ""

            val remPct = (100.0 - overallPct).coerceIn(0.0, 100.0)
            val notifTitle = String.format(Locale.US, "Downloading %s (%.1f%%)", modeLabel, overallPct)
            val notifParts = mutableListOf<String>()
            notifParts.add(String.format(Locale.US, "Done: %.1f%% | Left: %.1f%%", overallPct, remPct))
            notifParts.add("Speed: $speedStr")
            if (sizeStr.isNotEmpty()) notifParts.add("Size: $sizeStr")
            if (etaStr.isNotEmpty()) notifParts.add("ETA: $etaStr")

            if (!downloadCancelledByUser) {
                updateDownloadNotification(
                    title = notifTitle,
                    text = notifParts.joinToString(" • "),
                    progress = overallPct.toInt(),
                    indeterminate = false,
                    force = force
                )
            }

            runOnUiThread {
                downloadEventSink?.success(
                    mapOf(
                        "progress" to overallPct,
                        "eta" to etaSec,
                        "etaText" to etaStr,
                        "speed" to speedStr,
                        "totalSize" to sizeStr,
                        "phase" to "downloading",
                        "line" to "$engineLabel • $speedStr"
                    )
                )
            }
        }

        if (supportsRange && contentLength >= 2L * 1024L * 1024L) {
            val threadCount = 4
            RandomAccessFile(destFile, "rw").use { raf ->
                raf.setLength(contentLength)
            }

            val chunkSize = contentLength / threadCount
            val latch = CountDownLatch(threadCount)
            val failed = AtomicBoolean(false)
            val failureRef = AtomicReference<Throwable?>(null)

            for (i in 0 until threadCount) {
                val rangeStart = i * chunkSize
                val rangeEnd = if (i == threadCount - 1) contentLength - 1 else (rangeStart + chunkSize - 1)
                executor.execute {
                    try {
                        var currentOffset = rangeStart
                        var retries = 0
                        while (currentOffset <= rangeEnd && !downloadCancelledByUser && !failed.get()) {
                            try {
                                val conn = (URL(streamUrl).openConnection() as HttpURLConnection).apply {
                                    requestMethod = "GET"
                                    connectTimeout = 12000
                                    readTimeout = 20000
                                    instanceFollowRedirects = true
                                    setRequestProperty("User-Agent", userAgent)
                                    setRequestProperty("Accept-Encoding", "identity")
                                    setRequestProperty("Range", "bytes=$currentOffset-$rangeEnd")
                                }
                                val code = conn.responseCode
                                if (code != 206 && code != 200) {
                                    conn.disconnect()
                                    throw Exception("HTTP Error $code")
                                }
                                RandomAccessFile(destFile, "rw").use { raf ->
                                    raf.seek(currentOffset)
                                    conn.inputStream.use { input ->
                                        val buf = ByteArray(65536)
                                        while (!downloadCancelledByUser && !failed.get()) {
                                            val n = input.read(buf)
                                            if (n <= 0) break
                                            raf.write(buf, 0, n)
                                            currentOffset += n
                                            downloadedAtomic.addAndGet(n.toLong())
                                            emitNativeProgress(false)
                                        }
                                    }
                                }
                                conn.disconnect()
                            } catch (e: Throwable) {
                                retries++
                                if (retries >= 3 || downloadCancelledByUser || failed.get()) {
                                    throw e
                                }
                                Thread.sleep(300)
                            }
                        }
                    } catch (e: Throwable) {
                        if (failed.compareAndSet(false, true)) {
                            failureRef.set(e)
                        }
                    } finally {
                        latch.countDown()
                    }
                }
            }

            latch.await()
            if (downloadCancelledByUser) throw InterruptedException("Download cancelled")
            val err = failureRef.get()
            if (err != null) throw err
            emitNativeProgress(true)
        } else {
            val conn = (URL(streamUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 12000
                readTimeout = 20000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", userAgent)
                setRequestProperty("Accept-Encoding", "identity")
            }
            val code = conn.responseCode
            if (code >= 400) {
                conn.disconnect()
                throw Exception("HTTP Error $code")
            }
            if (contentLength <= 0 && conn.contentLengthLong > 0) {
                contentLength = conn.contentLengthLong
            }

            FileOutputStream(destFile).use { fos ->
                conn.inputStream.use { input ->
                    val buf = ByteArray(65536)
                    while (!downloadCancelledByUser) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                        downloadedAtomic.addAndGet(n.toLong())
                        emitNativeProgress(false)
                    }
                }
            }
            conn.disconnect()
            if (downloadCancelledByUser) throw InterruptedException("Download cancelled")
            emitNativeProgress(true)
        }
    }

    private fun tryNativeYouTubeDownload(
        url: String,
        mode: String,
        quality: String,
        audioBitrate: String,
        modeLabel: String,
        outDir: File
    ): String? {
        val videoId = extractYouTubeVideoId(url) ?: return null
        val info = fetchNativeYouTubeInfo(videoId) ?: return null

        val safeTitle = info.title
            .replace(Regex("[\\\\/:*?\"<>|\\n\\r]"), "_")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(75)
            .ifEmpty { "YouTube_$videoId" }

        val ffmpegBin = findFfmpegBinary() ?: return null

        val audioStreams = info.streams.filter { it.isAudio && !it.isVideo }
        val bestAudio = audioStreams
            .filter { it.mimeType.contains("audio/mp4") }
            .maxByOrNull { it.bitrate }
            ?: audioStreams.maxByOrNull { it.bitrate }

        val tempPrefix = "fd_${System.currentTimeMillis()}"
        val tempAudio = File(cacheDir, "${tempPrefix}_audio.tmp")
        val tempVideo = File(cacheDir, "${tempPrefix}_video.tmp")

        try {
            if (mode == "audio") {
                val chosenAudio = bestAudio ?: info.streams.firstOrNull { it.isMuxed } ?: return null
                downloadUrlNatively(
                    streamUrl = chosenAudio.url,
                    userAgent = info.userAgent,
                    destFile = tempAudio,
                    expectedBytes = chosenAudio.contentLength,
                    progressBasePct = 0.0,
                    progressWeight = 95.0,
                    totalDisplayBytes = chosenAudio.contentLength,
                    alreadyDownloadedOffset = 0L,
                    modeLabel = modeLabel,
                    engineLabel = "Fast Native Engine"
                )

                emitProcessingState("Converting to MP3...")
                val outFile = uniqueFile(outDir, safeTitle, "mp3")
                runFfmpegCommand(
                    ffmpegBin,
                    listOf(
                        ffmpegBin.absolutePath,
                        "-y",
                        "-i", tempAudio.absolutePath,
                        "-vn",
                        "-acodec", "libmp3lame",
                        "-b:a", "${audioBitrate}k",
                        outFile.absolutePath
                    )
                )
                return outFile.absolutePath
            } else {
                val targetHeight = quality.toIntOrNull() ?: 1080
                val videoOnlyStreams = info.streams.filter { it.isVideo && !it.isMuxed }
                val mp4Videos = videoOnlyStreams.filter { it.mimeType.contains("video/mp4") }

                val chosenVideo = mp4Videos
                    .filter { it.height in 1..targetHeight }
                    .sortedWith(compareByDescending<NativeStreamItem> { it.height }.thenByDescending { it.bitrate })
                    .firstOrNull()
                    ?: videoOnlyStreams
                        .filter { it.height in 1..targetHeight }
                        .sortedWith(compareByDescending<NativeStreamItem> { it.height }.thenByDescending { it.bitrate })
                        .firstOrNull()
                    ?: mp4Videos.minByOrNull { it.height }
                    ?: videoOnlyStreams.minByOrNull { it.height }

                if (chosenVideo != null && bestAudio != null) {
                    val estTotal = (if (chosenVideo.contentLength > 0) chosenVideo.contentLength else 0L) +
                        (if (bestAudio.contentLength > 0) bestAudio.contentLength else 0L)

                    downloadUrlNatively(
                        streamUrl = chosenVideo.url,
                        userAgent = info.userAgent,
                        destFile = tempVideo,
                        expectedBytes = chosenVideo.contentLength,
                        progressBasePct = 0.0,
                        progressWeight = 82.0,
                        totalDisplayBytes = estTotal,
                        alreadyDownloadedOffset = 0L,
                        modeLabel = modeLabel,
                        engineLabel = "Fast Native Engine"
                    )

                    downloadUrlNatively(
                        streamUrl = bestAudio.url,
                        userAgent = info.userAgent,
                        destFile = tempAudio,
                        expectedBytes = bestAudio.contentLength,
                        progressBasePct = 82.0,
                        progressWeight = 14.0,
                        totalDisplayBytes = estTotal,
                        alreadyDownloadedOffset = tempVideo.length(),
                        modeLabel = modeLabel,
                        engineLabel = "Fast Native Engine"
                    )

                    emitProcessingState("Merging HD Video & Audio...")
                    val outFile = uniqueFile(outDir, safeTitle, "mp4")
                    val videoCodecArgs = if (chosenVideo.mimeType.contains("video/mp4") &&
                        bestAudio.mimeType.contains("audio/mp4")
                    ) {
                        listOf("-c", "copy")
                    } else {
                        listOf("-c:v", "copy", "-c:a", "aac", "-b:a", "192k")
                    }

                    val cmd = mutableListOf(
                        ffmpegBin.absolutePath,
                        "-y",
                        "-i", tempVideo.absolutePath,
                        "-i", tempAudio.absolutePath,
                        "-map", "0:v:0",
                        "-map", "1:a:0"
                    )
                    cmd.addAll(videoCodecArgs)
                    cmd.addAll(listOf("-movflags", "+faststart", outFile.absolutePath))

                    runFfmpegCommand(ffmpegBin, cmd)
                    return outFile.absolutePath
                } else {
                    val muxed = info.streams
                        .filter { it.isMuxed }
                        .maxByOrNull { it.height } ?: return null
                    val outFile = uniqueFile(outDir, safeTitle, "mp4")
                    downloadUrlNatively(
                        streamUrl = muxed.url,
                        userAgent = info.userAgent,
                        destFile = outFile,
                        expectedBytes = muxed.contentLength,
                        progressBasePct = 0.0,
                        progressWeight = 100.0,
                        totalDisplayBytes = muxed.contentLength,
                        alreadyDownloadedOffset = 0L,
                        modeLabel = modeLabel,
                        engineLabel = "Fast Native Engine"
                    )
                    return outFile.absolutePath
                }
            }
        } finally {
            try { tempAudio.delete() } catch (_: Throwable) {}
            try { tempVideo.delete() } catch (_: Throwable) {}
        }
    }

    private fun uniqueFile(dir: File, baseName: String, ext: String): File {
        var candidate = File(dir, "$baseName.$ext")
        var counter = 1
        while (candidate.exists()) {
            candidate = File(dir, "${baseName}_$counter.$ext")
            counter++
        }
        return candidate
    }

    private fun emitProcessingState(message: String) {
        updateDownloadNotification(
            title = "Favorite Downloader • Finalizing",
            text = message,
            progress = 100,
            indeterminate = true,
            force = true
        )
        runOnUiThread {
            downloadEventSink?.success(
                mapOf(
                    "progress" to 98.0,
                    "eta" to 0,
                    "etaText" to "00:01",
                    "speed" to "",
                    "totalSize" to "",
                    "phase" to "processing",
                    "line" to message
                )
            )
        }
    }

    private fun formatSpeed(bytesPerSec: Double): String {
        if (bytesPerSec < 1024) return String.format(Locale.US, "%.0f B/s", bytesPerSec)
        val kb = bytesPerSec / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB/s", kb)
        val mb = kb / 1024.0
        return String.format(Locale.US, "%.2f MB/s", mb)
    }

    private fun formatEtaSeconds(seconds: Long): String {
        val m = seconds / 60
        val s = seconds % 60
        return String.format(Locale.US, "%02d:%02d", m, s)
    }

    // ==================== HYBRID DOWNLOAD ORCHESTRATOR ====================

    private fun startHybridDownload(
        url: String,
        mode: String,
        quality: String,
        audioBitrate: String,
        result: MethodChannel.Result
    ) {
        downloadCancelledByUser = false
        val modeLabel = if (mode == "audio") {
            "Audio (MP3)"
        } else {
            val qLabel = if (quality == "2160") "4K" else "${quality}p"
            "Video ($qLabel)"
        }

        startDownloadNotification(
            title = "Favorite Downloader • $modeLabel",
            text = "Starting fast download..."
        )

        executor.execute {
            try {
                val outDir = getOutputDirectory()
                val lowerUrl = url.lowercase()
                val isYouTube = lowerUrl.contains("youtube.com") || lowerUrl.contains("youtu.be")

                if (isYouTube) {
                    try {
                        val nativeSaved = tryNativeYouTubeDownload(
                            url = url,
                            mode = mode,
                            quality = quality,
                            audioBitrate = audioBitrate,
                            modeLabel = modeLabel,
                            outDir = outDir
                        )
                        if (downloadCancelledByUser) {
                            stopDownloadNotification()
                            runOnUiThread { result.error("CANCELLED", "Download cancelled", null) }
                            return@execute
                        }
                        if (nativeSaved != null && File(nativeSaved).isFile) {
                            MediaScannerConnection.scanFile(
                                applicationContext,
                                arrayOf(nativeSaved),
                                null,
                                null
                            )
                            val savedName = File(nativeSaved).name
                            finishDownloadNotification(
                                title = "Download Complete (100%)",
                                text = savedName,
                                success = true
                            )
                            runOnUiThread { result.success(nativeSaved) }
                            return@execute
                        }
                    } catch (_: Throwable) {
                        if (downloadCancelledByUser) {
                            stopDownloadNotification()
                            runOnUiThread { result.error("CANCELLED", "Download cancelled", null) }
                            return@execute
                        }
                        extractYouTubeVideoId(url)?.let { prefetchCache.remove(it) }
                        runOnUiThread {
                            downloadEventSink?.success(
                                mapOf(
                                    "progress" to 0.0,
                                    "eta" to -1,
                                    "etaText" to "",
                                    "speed" to "",
                                    "totalSize" to "",
                                    "phase" to "fetching",
                                    "line" to "Switching to Universal Engine..."
                                )
                            )
                        }
                    }
                }

                runYtDlpDownload(url, mode, quality, audioBitrate, modeLabel, outDir, result)
            } catch (e: Throwable) {
                if (downloadCancelledByUser) {
                    stopDownloadNotification()
                } else {
                    finishDownloadNotification(
                        title = "Download Failed",
                        text = e.localizedMessage?.take(120) ?: "Could not download file",
                        success = false
                    )
                }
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

    private fun buildDownloadRequest(
        url: String,
        outDir: File,
        mode: String,
        quality: String,
        audioBitrate: String,
        playerClient: String?,
        forceSingleStream: Boolean
    ): YoutubeDLRequest {
        val request = YoutubeDLRequest(url)
        request.addOption("--newline")
        request.addOption("--progress")
        request.addOption("--no-playlist")
        request.addOption("--no-mtime")
        request.addOption("--no-warnings")
        request.addOption("--no-cache-dir")
        request.addOption("--force-ipv4")
        request.addOption("--socket-timeout", "20")
        request.addOption("--retries", "3")
        request.addOption("--fragment-retries", "3")

        if (!playerClient.isNullOrBlank()) {
            request.addOption("--extractor-args", "youtube:player_client=$playerClient")
        }

        request.addOption("-o", "${outDir.absolutePath}/%(title).80s.%(ext)s")

        if (mode == "audio") {
            request.addOption("-x")
            request.addOption("--audio-format", "mp3")
            request.addOption("--audio-quality", "${audioBitrate}K")
        } else {
            val formatSelector = when {
                forceSingleStream && quality != "best" ->
                    "best[height<=${quality}]/best"
                forceSingleStream ->
                    "best"
                quality == "best" ->
                    "bestvideo+bestaudio/best"
                else ->
                    "bestvideo[height<=${quality}]+bestaudio/best[height<=${quality}]/best"
            }
            request.addOption("-f", formatSelector)
            if (quality != "best" && !forceSingleStream) {
                request.addOption("-S", "res:${quality},ext:mp4:m4a")
            }
            request.addOption("--merge-output-format", "mp4")
        }

        return request
    }

    private fun runYtDlpDownload(
        url: String,
        mode: String,
        quality: String,
        audioBitrate: String,
        modeLabel: String,
        outDir: File,
        result: MethodChannel.Result
    ) {
        val beforeFiles = outDir.listFiles()?.map { it.absolutePath }?.toSet() ?: emptySet()
        val lowerUrl = url.lowercase()
        val isYouTube = lowerUrl.contains("youtube.com") || lowerUrl.contains("youtu.be")

        val attempts = if (isYouTube && mode == "video") {
            listOf(
                Triple<String?, Boolean, String>(null, false, "Connecting..."),
                Triple<String?, Boolean, String>("tv,ios,mweb", false, "Switching stream client..."),
                Triple<String?, Boolean, String>("tv,android_vr", true, "Switching to direct video stream...")
            )
        } else {
            listOf(Triple<String?, Boolean, String>(null, false, "Connecting..."))
        }

        var lastDetectedFile: String? = null
        var lastError: Throwable? = null
        var succeeded = false

        for ((index, attempt) in attempts.withIndex()) {
            if (downloadCancelledByUser) break

            if (index > 0) {
                updateDownloadNotification(
                    title = "Favorite Downloader • $modeLabel",
                    text = attempt.third,
                    progress = 0,
                    indeterminate = true,
                    force = true
                )
                runOnUiThread {
                    downloadEventSink?.success(
                        mapOf(
                            "progress" to 0.0,
                            "eta" to -1,
                            "etaText" to "",
                            "speed" to "",
                            "totalSize" to "",
                            "phase" to "fetching",
                            "line" to attempt.third
                        )
                    )
                }
            }

            val request = buildDownloadRequest(
                url = url,
                outDir = outDir,
                mode = mode,
                quality = quality,
                audioBitrate = audioBitrate,
                playerClient = attempt.first,
                forceSingleStream = attempt.second
            )

            val processId = "dl_${System.currentTimeMillis()}_$index"
            currentProcessId = processId

            try {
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

                    if (!downloadCancelledByUser) {
                        when (phase) {
                            "processing" -> {
                                updateDownloadNotification(
                                    title = "Favorite Downloader • Finalizing",
                                    text = "Merging & saving file...",
                                    progress = 100,
                                    indeterminate = true,
                                    force = true
                                )
                            }
                            "downloading" -> {
                                val pctClamped = finalPct.coerceIn(0.0, 100.0)
                                val remClamped = (100.0 - pctClamped).coerceIn(0.0, 100.0)
                                val parts = mutableListOf<String>()
                                parts.add(
                                    String.format(
                                        Locale.US,
                                        "Done: %.1f%% | Left: %.1f%%",
                                        pctClamped,
                                        remClamped
                                    )
                                )
                                if (speed.isNotEmpty()) parts.add("Speed: $speed")
                                if (totalSize.isNotEmpty()) parts.add("Size: $totalSize")
                                if (etaStr.isNotEmpty()) parts.add("ETA: $etaStr")
                                val notifTitle = String.format(
                                    Locale.US,
                                    "Downloading %s (%.1f%%)",
                                    modeLabel,
                                    pctClamped
                                )
                                updateDownloadNotification(
                                    title = notifTitle,
                                    text = parts.joinToString(" • "),
                                    progress = pctClamped.toInt(),
                                    indeterminate = false
                                )
                            }
                        }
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

                succeeded = true
                break
            } catch (e: Throwable) {
                lastError = e
                val errMsg = (e.localizedMessage ?: e.toString()).lowercase()
                val is403 = errMsg.contains("403") || errMsg.contains("forbidden")
                val isCanceled = downloadCancelledByUser ||
                    errMsg.contains("canceled") ||
                    errMsg.contains("destroyed") ||
                    errMsg.contains("interrupt")
                if (isCanceled || !is403 || index == attempts.lastIndex) {
                    throw e
                }
            }
        }

        if (downloadCancelledByUser) {
            stopDownloadNotification()
            runOnUiThread { result.error("CANCELLED", "Download cancelled", null) }
            return
        }

        if (!succeeded && lastError != null) {
            throw lastError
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

        val savedName = File(savedPath).name.ifEmpty { "Media file" }
        finishDownloadNotification(
            title = "Download Complete (100%)",
            text = savedName,
            success = true
        )

        runOnUiThread { result.success(savedPath) }
    }

    // ==================== NOTIFICATIONS, PERMISSIONS & AUDIO ====================

    private fun startDownloadNotification(title: String, text: String) {
        try {
            val intent = Intent(applicationContext, DownloadNotificationService::class.java).apply {
                action = DownloadNotificationService.ACTION_START
                putExtra(DownloadNotificationService.EXTRA_TITLE, title)
                putExtra(DownloadNotificationService.EXTRA_TEXT, text)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(applicationContext, intent)
            } else {
                applicationContext.startService(intent)
            }
            lastNotifUpdateMs = System.currentTimeMillis()
        } catch (_: Throwable) {
        }
    }

    private fun updateDownloadNotification(
        title: String,
        text: String,
        progress: Int,
        indeterminate: Boolean,
        force: Boolean = false
    ) {
        val now = System.currentTimeMillis()
        if (!force && (now - lastNotifUpdateMs) < 550L) return
        lastNotifUpdateMs = now

        try {
            val intent = Intent(applicationContext, DownloadNotificationService::class.java).apply {
                action = DownloadNotificationService.ACTION_UPDATE
                putExtra(DownloadNotificationService.EXTRA_TITLE, title)
                putExtra(DownloadNotificationService.EXTRA_TEXT, text)
                putExtra(DownloadNotificationService.EXTRA_PROGRESS, progress)
                putExtra(DownloadNotificationService.EXTRA_INDETERMINATE, indeterminate)
            }
            applicationContext.startService(intent)
        } catch (_: Throwable) {
        }
    }

    private fun finishDownloadNotification(title: String, text: String, success: Boolean) {
        try {
            val intent = Intent(applicationContext, DownloadNotificationService::class.java).apply {
                action = DownloadNotificationService.ACTION_FINISH
                putExtra(DownloadNotificationService.EXTRA_TITLE, title)
                putExtra(DownloadNotificationService.EXTRA_TEXT, text)
                putExtra(DownloadNotificationService.EXTRA_SUCCESS, success)
            }
            applicationContext.startService(intent)
        } catch (_: Throwable) {
        }
    }

    private fun stopDownloadNotification() {
        try {
            val intent = Intent(applicationContext, DownloadNotificationService::class.java).apply {
                action = DownloadNotificationService.ACTION_STOP
            }
            applicationContext.startService(intent)
        } catch (_: Throwable) {
        }
    }

    private fun requestNotificationPermission() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(
                        this,
                        Manifest.permission.POST_NOTIFICATIONS
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    ActivityCompat.requestPermissions(
                        this,
                        arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                        102
                    )
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun formatFileSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2f GB", gb)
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
                    try { mediaPlayer?.stop() } catch (_: Throwable) {}
                    try { mediaPlayer?.release() } catch (_: Throwable) {}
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

    // ==================== FFMPEG LOSSLESS MP4 VIDEO & MP3 AUDIO CUTTER ====================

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

        if (packagesRoot.isDirectory) {
            packagesRoot.walkTopDown().maxDepth(5).forEach { f ->
                if (f.isFile && (f.name.endsWith(".so") || f.name.contains(".so."))) {
                    f.parentFile?.absolutePath?.let { libDirs.add(it) }
                }
            }
        }

        return libDirs.joinToString(File.pathSeparator)
    }

    private fun runFfmpegCommand(ffmpegBin: File, command: List<String>) {
        val pb = ProcessBuilder(command)
        pb.environment()["LD_LIBRARY_PATH"] = buildNativeLibraryPath()
        pb.redirectErrorStream(true)
        val process = pb.start()
        val logs = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        if (exitCode != 0) {
            throw Exception("FFmpeg exit $exitCode: ${logs.takeLast(300)}")
        }
    }

    private fun parseTimeToSeconds(timeStr: String): Double {
        val parts = timeStr.trim().split(":")
        return when (parts.size) {
            2 -> {
                val m = parts[0].toDoubleOrNull() ?: 0.0
                val s = parts[1].toDoubleOrNull() ?: 0.0
                m * 60.0 + s
            }
            3 -> {
                val h = parts[0].toDoubleOrNull() ?: 0.0
                val m = parts[1].toDoubleOrNull() ?: 0.0
                val s = parts[2].toDoubleOrNull() ?: 0.0
                h * 3600.0 + m * 60.0 + s
            }
            else -> timeStr.trim().toDoubleOrNull() ?: 0.0
        }
    }

    private fun cutWithFfmpeg(
        inputPath: String,
        startTime: String,
        endTime: String,
        outputName: String,
        outputMode: String,
        result: MethodChannel.Result
    ) {
        executor.execute {
            try {
                val ffmpegBin = findFfmpegBinary()
                    ?: throw Exception("FFmpeg binary not found. Please wait for engine init.")

                val startSec = parseTimeToSeconds(startTime)
                val endSec = parseTimeToSeconds(endTime)
                val durationSec = endSec - startSec
                if (durationSec <= 0.5) {
                    throw Exception("End time must be greater than start time.")
                }
                val durationFormatted = String.format(Locale.US, "%.2f", durationSec)

                val safeName = outputName.replace(Regex("[^a-zA-Z0-9_\\-]"), "_")
                    .ifEmpty { "clip_${System.currentTimeMillis()}" }

                val isVideoOutput = outputMode == "video"
                val outExt = if (isVideoOutput) "mp4" else "mp3"
                val outFile = uniqueFile(getOutputDirectory(), safeName, outExt)

                val cmd = if (isVideoOutput) {
                    listOf(
                        ffmpegBin.absolutePath,
                        "-y",
                        "-ss", startTime,
                        "-i", inputPath,
                        "-t", durationFormatted,
                        "-map", "0:v:0?",
                        "-map", "0:a:0?",
                        "-c", "copy",
                        "-avoid_negative_ts", "make_zero",
                        "-movflags", "+faststart",
                        outFile.absolutePath
                    )
                } else {
                    listOf(
                        ffmpegBin.absolutePath,
                        "-y",
                        "-ss", startTime,
                        "-i", inputPath,
                        "-t", durationFormatted,
                        "-vn",
                        "-acodec", "libmp3lame",
                        "-b:a", "192k",
                        outFile.absolutePath
                    )
                }

                runFfmpegCommand(ffmpegBin, cmd)

                if (outFile.exists()) {
                    MediaScannerConnection.scanFile(
                        applicationContext,
                        arrayOf(outFile.absolutePath),
                        null,
                        null
                    )
                    runOnUiThread { result.success(outFile.absolutePath) }
                } else {
                    runOnUiThread {
                        result.error("FFMPEG_ERROR", "Output file was not created", null)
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

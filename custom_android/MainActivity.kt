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
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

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

                    "download" -> {
                        val url = call.argument<String>("url") ?: ""
                        val mode = call.argument<String>("mode") ?: "video"
                        val quality = call.argument<String>("quality") ?: "1080"
                        val audioBitrate = call.argument<String>("audioBitrate") ?: "192"
                        requestNotificationPermission()
                        startDownload(url, mode, quality, audioBitrate, result)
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

    private fun startDownload(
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
            text = "Fetching stream link..."
        )

        executor.execute {
            try {
                val outDir = getOutputDirectory()
                val beforeFiles = outDir.listFiles()?.map { it.absolutePath }?.toSet() ?: emptySet()
                val lowerUrl = url.lowercase()
                val isYouTube = lowerUrl.contains("youtube.com") || lowerUrl.contains("youtu.be")

                // Automatic 3-step YouTube Video 403 recovery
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
                    runOnUiThread {
                        result.error("CANCELLED", "Download cancelled", null)
                    }
                    return@execute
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

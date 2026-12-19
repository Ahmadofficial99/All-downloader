package com.downloader.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.view.Surface
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import com.pedro.common.ConnectChecker
import com.pedro.rtmp.rtmp.RtmpClient
import com.yausername.ffmpeg.FFmpeg
import java.util.concurrent.TimeUnit
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.sin
import kotlin.random.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class DownloadService : Service() {

    private class DownloadCancelledException : Exception("Download cancelled by user")

    interface Listener {
        fun onStateChanged(downloading: Boolean, progress: Int, status: String)
        fun onFinished(message: String, isError: Boolean)
        fun onPrefetchReady(url: String)
    }

    private data class PrefetchEntry(
        val url: String,
        val quality: String,
        val mediaUrl: String,
        val fileName: String,
        val isAudio: Boolean,
        val videoId: String,
        val createdAt: Long
    )

    companion object {
        const val ACTION_START = "com.downloader.app.ACTION_START"
        const val ACTION_MAKE_SNOW_VIDEO = "com.downloader.app.ACTION_MAKE_SNOW_VIDEO"
        const val ACTION_MAKE_M_SHORTS = "com.downloader.app.ACTION_MAKE_M_SHORTS"
        const val ACTION_START_YT_LIVE = "com.downloader.app.ACTION_START_YT_LIVE"
        const val ACTION_CANCEL = "com.downloader.app.ACTION_CANCEL"
        const val EXTRA_INPUT = "extra_input"
        const val EXTRA_STREAM_KEY = "extra_stream_key"
        const val EXTRA_AUDIO_PATH = "extra_audio_path"
        const val EXTRA_QUALITY = "extra_quality"
        const val EXTRA_NEXT30 = "extra_next30"
        const val EXTRA_IMAGE_PATH = "extra_image_path"
        const val EXTRA_IS_VERTICAL = "extra_is_vertical"
        const val EXTRA_STYLE_INDEX = "extra_style_index"
        const val EXTRA_MUTE_AUDIO = "extra_mute_audio"

        private const val CHANNEL_ID = "video_downloader_channel"
        private const val NOTIF_ID = 1001
        private const val DONE_NOTIF_ID = 1002

        @Volatile
        var isDownloading: Boolean = false

        @Volatile
        var currentProgress: Int = 0

        @Volatile
        var currentStatus: String = "Ready (Turbo Mode). Copy or paste link(s)."

        @Volatile
        var listener: Listener? = null

        @Volatile
        var engineInitialized: Boolean = false

        private val mainHandler = Handler(Looper.getMainLooper())
        private val prefetchExecutor = Executors.newSingleThreadExecutor()

        @Volatile
        private var cachedPrefetch: PrefetchEntry? = null

        @Volatile
        private var activePrefetchUrl: String? = null

        @Volatile
        private var activePrefetchQuality: String? = null

        @Volatile
        private var activePrefetchFuture: Future<*>? = null

        fun prefetchInBackground(appContext: Context, url: String, quality: String) {
            val cleanUrl = url.trim()
            if (cleanUrl.isEmpty() || cleanUrl.contains('\n') || isDownloading) return
            val isTikTok = cleanUrl.contains("tiktok.com", ignoreCase = true)
            val isTikTokProfile = isTikTok && !cleanUrl.contains("/video/", ignoreCase = true) &&
                !cleanUrl.contains("vt.tiktok.com", ignoreCase = true) &&
                !cleanUrl.contains("vm.tiktok.com", ignoreCase = true) &&
                cleanUrl.contains("/@")
            val isYtUrl = cleanUrl.contains("youtube.com", true) || cleanUrl.contains("youtu.be", true)
            val isYouTubePlaylist = isYtUrl && (
                cleanUrl.contains("/playlist", ignoreCase = true) ||
                (cleanUrl.contains("list=", ignoreCase = true) &&
                    !cleanUrl.contains("watch?v=", ignoreCase = true) &&
                    !cleanUrl.contains("youtu.be/", ignoreCase = true))
            )
            if (isTikTokProfile || isYouTubePlaylist) return

            val existing = cachedPrefetch
            if (existing != null &&
                existing.url == cleanUrl &&
                existing.quality == quality &&
                System.currentTimeMillis() - existing.createdAt < 10 * 60 * 1000L
            ) {
                mainHandler.post { listener?.onPrefetchReady(cleanUrl) }
                return
            }

            if (activePrefetchUrl == cleanUrl && activePrefetchQuality == quality && activePrefetchFuture?.isDone == false) {
                return
            }

            activePrefetchUrl = cleanUrl
            activePrefetchQuality = quality
            activePrefetchFuture = prefetchExecutor.submit {
                try {
                    if (!engineInitialized) {
                        YoutubeDL.getInstance().init(appContext)
                        FFmpeg.getInstance().init(appContext)
                        engineInitialized = true
                    }

                    val isAudio = quality == "Audio Only (MP3)"
                    if (isTikTok) {
                        val apiUrl = "https://www.tikwm.com/api/?url=${URLEncoder.encode(cleanUrl, "UTF-8")}&hd=1"
                        val json = JSONObject(httpGetStatic(apiUrl))
                        if (json.optInt("code", -1) == 0) {
                            val data = json.optJSONObject("data")
                            val mediaUrl = if (isAudio) {
                                data?.optString("music").orEmpty()
                            } else {
                                data?.optString("hdplay").orEmpty().ifEmpty { data?.optString("play").orEmpty() }
                            }
                            if (mediaUrl.isNotBlank()) {
                                val id = data?.optString("id").orEmpty().ifEmpty { System.currentTimeMillis().toString() }
                                val ext = if (isAudio) "mp3" else "mp4"
                                cachedPrefetch = PrefetchEntry(
                                    url = cleanUrl,
                                    quality = quality,
                                    mediaUrl = mediaUrl,
                                    fileName = "tiktok_$id.$ext",
                                    isAudio = isAudio,
                                    videoId = id,
                                    createdAt = System.currentTimeMillis()
                                )
                                mainHandler.post { listener?.onPrefetchReady(cleanUrl) }
                            }
                        }
                        return@submit
                    }

                    // Only pre-fetch direct single-stream formats (Fastest, 720p, 480p) to guarantee instant 0ms start
                    if (isAudio || quality == "1080p Full HD" || quality == "Best Quality (MP4)") return@submit

                    val request = YoutubeDLRequest(cleanUrl)
                    request.addOption("--no-playlist")
                    request.addOption("--geo-bypass")
                    request.addOption("--no-check-certificates")
                    request.addOption("--no-warnings")
                    request.addOption("--socket-timeout", "10")
                    val isYouTube = cleanUrl.contains("youtube.com", true) || cleanUrl.contains("youtu.be", true)
                    if (isYouTube) {
                        request.addOption("--extractor-args", "youtube:player_client=android_vr")
                    }
                    val fmt = when (quality) {
                        "720p HD" -> "22/best[height<=720][ext=mp4]/best[height<=720]"
                        "480p" -> "best[height<=480][ext=mp4]/best[height<=480]"
                        else -> "22/18/best[ext=mp4]/best"
                    }
                    request.addOption("-f", fmt)

                    val info = YoutubeDL.getInstance().getInfo(request)
                    val directUrl = info.url.orEmpty()
                    if (directUrl.startsWith("http") && !directUrl.contains(".m3u8", ignoreCase = true)) {
                        val safeTitle = (info.title ?: "video")
                            .replace(Regex("[^A-Za-z0-9._-]"), "_")
                            .take(50)
                            .ifBlank { "video" }
                        val ext = info.ext?.takeIf { it.isNotBlank() } ?: "mp4"
                        val vidId = info.id.orEmpty()
                        cachedPrefetch = PrefetchEntry(
                            url = cleanUrl,
                            quality = quality,
                            mediaUrl = directUrl,
                            fileName = "${safeTitle}_${vidId}.$ext",
                            isAudio = false,
                            videoId = vidId,
                            createdAt = System.currentTimeMillis()
                        )
                        mainHandler.post { listener?.onPrefetchReady(cleanUrl) }
                    }
                } catch (_: Exception) {
                    // Silent pre-fetch failure; normal download path handles fallbacks
                }
            }
        }

        private fun httpGetStatic(urlStr: String): String {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10000
                readTimeout = 12000
                setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
                )
            }
            return try {
                conn.inputStream.bufferedReader().use { it.readText() }
            } finally {
                conn.disconnect()
            }
        }
    }

    private val workerExecutor = Executors.newSingleThreadExecutor()
    private val cancelExecutor = Executors.newSingleThreadExecutor()
    private val chunkPool = Executors.newFixedThreadPool(4)

    @Volatile
    private var cancelRequested = false

    @Volatile
    private var lastNotifUpdate = 0L

    private lateinit var notificationManager: NotificationManager

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                cancelRequested = true
                emitProgress(currentProgress, "Cancelling download...", forceNotif = true)
                cancelExecutor.execute {
                    try {
                        YoutubeDL.getInstance().destroyProcessById("dl_job")
                    } catch (_: Exception) {}
                }
            }

            ACTION_START -> {
                if (isDownloading) return START_NOT_STICKY
                val rawInput = intent.getStringExtra(EXTRA_INPUT)?.trim().orEmpty()
                val selectedQuality = intent.getStringExtra(EXTRA_QUALITY) ?: "Fastest (Auto HD)"
                val next30 = intent.getBooleanExtra(EXTRA_NEXT30, false)
                if (rawInput.isEmpty()) {
                    stopSelf()
                    return START_NOT_STICKY
                }

                cancelRequested = false
                isDownloading = true
                currentProgress = 0
                currentStatus = "Starting..."

                val notif = buildProgressNotification("Starting download...", 0)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                } else {
                    startForeground(NOTIF_ID, notif)
                }

                emitProgress(0, "Starting...", forceNotif = true)
                runDownloadTask(rawInput, selectedQuality, next30)
            }

            ACTION_MAKE_SNOW_VIDEO -> {
                if (isDownloading) return START_NOT_STICKY
                val songUrl = intent.getStringExtra(EXTRA_INPUT)?.trim().orEmpty()
                val imagePath = intent.getStringExtra(EXTRA_IMAGE_PATH)?.trim().orEmpty()
                val isVertical = intent.getBooleanExtra(EXTRA_IS_VERTICAL, false)
                if (songUrl.isEmpty() || imagePath.isEmpty()) {
                    stopSelf()
                    return START_NOT_STICKY
                }

                cancelRequested = false
                isDownloading = true
                currentProgress = 0
                currentStatus = "Preparing Snow Video..."

                val notif = buildProgressNotification("Preparing Snow Video...", 0)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                } else {
                    startForeground(NOTIF_ID, notif)
                }

                emitProgress(0, "Downloading song audio...", forceNotif = true)
                runSnowVideoTask(songUrl, imagePath, isVertical)
            }

            ACTION_MAKE_M_SHORTS -> {
                if (isDownloading) return START_NOT_STICKY
                val shortsUrl = intent.getStringExtra(EXTRA_INPUT)?.trim().orEmpty()
                val styleIdx = intent.getIntExtra(EXTRA_STYLE_INDEX, 0)
                val muteAudio = intent.getBooleanExtra(EXTRA_MUTE_AUDIO, false)
                if (shortsUrl.isEmpty()) {
                    stopSelf()
                    return START_NOT_STICKY
                }

                cancelRequested = false
                isDownloading = true
                currentProgress = 0
                currentStatus = "Downloading Shorts..."

                val notif = buildProgressNotification("Downloading Shorts...", 0)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                } else {
                    startForeground(NOTIF_ID, notif)
                }

                emitProgress(0, "Downloading Shorts (Best Quality)...", forceNotif = true)
                runMShortsTask(shortsUrl, styleIdx, muteAudio)
            }

            ACTION_START_YT_LIVE -> {
                if (isDownloading) return START_NOT_STICKY
                val streamKey = intent.getStringExtra(EXTRA_STREAM_KEY)?.trim().orEmpty()
                val songUrl = intent.getStringExtra(EXTRA_INPUT)?.trim().orEmpty()
                val localAudioPath = intent.getStringExtra(EXTRA_AUDIO_PATH)?.trim().orEmpty()
                val imagePath = intent.getStringExtra(EXTRA_IMAGE_PATH)?.trim().orEmpty()
                if (streamKey.isEmpty() || imagePath.isEmpty() || (songUrl.isEmpty() && localAudioPath.isEmpty())) {
                    stopSelf()
                    return START_NOT_STICKY
                }

                cancelRequested = false
                isDownloading = true
                currentProgress = 0
                currentStatus = "Preparing YT Live stream..."

                val notif = buildProgressNotification("Preparing YT Live stream...", 0)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                } else {
                    startForeground(NOTIF_ID, notif)
                }

                emitProgress(0, "Preparing audio for YT Live...", forceNotif = true)
                runYtLiveTask(streamKey, songUrl, localAudioPath, imagePath)
            }
        }
        return START_NOT_STICKY
    }

    private fun runDownloadTask(rawInput: String, selectedQuality: String, next30: Boolean) {
        workerExecutor.execute {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VideoDownloader::BgDownload")
            wakeLock.acquire(60 * 60 * 1000L)

            val tempDir = File(cacheDir, "dl_${System.currentTimeMillis()}")
            tempDir.mkdirs()

            try {
                if (!engineInitialized) {
                    emitProgress(0, "Initializing engine...", forceNotif = true)
                    YoutubeDL.getInstance().init(applicationContext)
                    FFmpeg.getInstance().init(applicationContext)
                    engineInitialized = true
                }

                val lines = rawInput.lines().map { it.trim() }.filter { it.isNotBlank() }
                val isAudio = selectedQuality == "Audio Only (MP3)"

                if (lines.size > 1) {
                    downloadBulkLinks(lines, tempDir, selectedQuality, isAudio)
                } else {
                    val singleUrl = lines.first()
                    val isTikTok = singleUrl.contains("tiktok.com", ignoreCase = true)
                    val isTikTokProfile = isTikTok && !singleUrl.contains("/video/", ignoreCase = true) &&
                        !singleUrl.contains("vt.tiktok.com", ignoreCase = true) &&
                        !singleUrl.contains("vm.tiktok.com", ignoreCase = true) &&
                        singleUrl.contains("/@")

                    val isYouTube = singleUrl.contains("youtube.com", true) || singleUrl.contains("youtu.be", true)
                    val isYouTubePlaylist = isYouTube && (
                        singleUrl.contains("/playlist", ignoreCase = true) ||
                        (singleUrl.contains("list=", ignoreCase = true) &&
                            !singleUrl.contains("watch?v=", ignoreCase = true) &&
                            !singleUrl.contains("youtu.be/", ignoreCase = true))
                    )

                    when {
                        isTikTokProfile -> downloadTikTokProfile(singleUrl, tempDir, isAudio)
                        isTikTok && next30 -> downloadTikTokNext30(singleUrl, tempDir, isAudio)
                        isYouTubePlaylist -> downloadYouTubePlaylist(singleUrl, tempDir, selectedQuality, isAudio)
                        else -> {
                            val file = downloadSingleItem(singleUrl, tempDir, selectedQuality, isAudio, "Video 1 / 1")
                            saveToPublicDownloads(file, isAudio)
                            completeTask("Saved: ${file.name}", isError = false, progress = 100)
                        }
                    }
                }
            } catch (_: DownloadCancelledException) {
                completeTask("Download cancelled.", isError = false, progress = 0)
            } catch (e: Exception) {
                completeTask("Error: ${e.message}", isError = true, progress = 0)
            } finally {
                tempDir.deleteRecursively()
                if (wakeLock.isHeld) wakeLock.release()
            }
        }
    }

    private fun completeTask(message: String, isError: Boolean, progress: Int) {
        isDownloading = false
        cancelRequested = false
        currentProgress = progress
        currentStatus = message

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }

        showDoneNotification(message)
        mainHandler.post {
            listener?.onStateChanged(false, progress, message)
            listener?.onFinished(message, isError)
        }
        stopSelf()
    }

    private fun emitProgress(progress: Int, status: String, forceNotif: Boolean = false) {
        val pct = progress.coerceIn(0, 100)
        currentProgress = pct
        currentStatus = status
        mainHandler.post {
            listener?.onStateChanged(true, pct, status)
        }
        val now = System.currentTimeMillis()
        if (forceNotif || now - lastNotifUpdate >= 450) {
            lastNotifUpdate = now
            notificationManager.notify(NOTIF_ID, buildProgressNotification(status, pct))
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Video Downloads",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows background video download progress"
                setShowBadge(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun buildProgressNotification(status: String, progress: Int): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = Intent(this, DownloadService::class.java).apply {
            action = ACTION_CANCEL
        }
        val cancelPending = PendingIntent.getService(
            this,
            1,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("All-in-One Downloader")
            .setContentText(status)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progress, progress == 0)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_delete, "Cancel", cancelPending)
            .build()
    }

    private fun showDoneNotification(message: String) {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            2,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("All-in-One Downloader")
            .setContentText(message)
            .setAutoCancel(true)
            .setContentIntent(openPending)
            .build()
        notificationManager.notify(DONE_NOTIF_ID, notif)
    }

    private fun downloadYouTubePlaylist(
        playlistUrl: String,
        tempDir: File,
        selectedQuality: String,
        isAudio: Boolean
    ) {
        emitProgress(0, "Fetching YouTube playlist videos...", forceNotif = true)
        val req = YoutubeDLRequest(playlistUrl)
        req.addOption("--flat-playlist")
        req.addOption("--print", "id")
        req.addOption("--no-warnings")
        req.addOption("--ignore-errors")
        req.addOption("--geo-bypass")
        req.addOption("--no-check-certificates")

        val response = YoutubeDL.getInstance().execute(req, "dl_job")
        if (cancelRequested) throw DownloadCancelledException()

        val videoIds = response.out
            .lines()
            .map { it.trim() }
            .filter { it.isNotBlank() && !it.startsWith("ERROR") && !it.startsWith("WARNING") && it.length in 6..20 }
            .distinct()

        if (videoIds.isEmpty()) {
            throw IllegalStateException("No videos found in this YouTube playlist")
        }

        val total = videoIds.size
        var saved = 0
        var failed = 0

        for ((index, vidId) in videoIds.withIndex()) {
            if (cancelRequested) throw DownloadCancelledException()
            val videoUrl = "https://www.youtube.com/watch?v=$vidId"
            val label = "Playlist ${index + 1} / $total"
            val itemDir = File(tempDir, "pl_$index").apply { mkdirs() }
            try {
                emitProgress(((index * 100) / total), "$label — Preparing...", forceNotif = true)
                val file = downloadWithYtDlp(videoUrl, itemDir, selectedQuality, label)
                if (cancelRequested) throw DownloadCancelledException()
                saveToPublicDownloads(file, isAudio)
                saved++
            } catch (e: DownloadCancelledException) {
                throw e
            } catch (_: Exception) {
                failed++
            } finally {
                itemDir.deleteRecursively()
            }
        }

        if (saved == 0) {
            throw IllegalStateException("Could not download any videos from playlist ($failed failed)")
        }
        val extra = if (failed > 0) " ($failed skipped)" else ""
        completeTask("Playlist: Saved $saved / $total items$extra!", isError = false, progress = 100)
    }

    private fun downloadBulkLinks(
        links: List<String>,
        tempDir: File,
        selectedQuality: String,
        isAudio: Boolean
    ) {
        var successCount = 0
        for ((index, link) in links.withIndex()) {
            if (cancelRequested) throw DownloadCancelledException()
            val label = "Video ${index + 1} / ${links.size}"
            emitProgress(0, "$label — Fetching...", forceNotif = true)
            val file = downloadSingleItem(link, tempDir, selectedQuality, isAudio, label)
            saveToPublicDownloads(file, isAudio)
            tempDir.listFiles()?.forEach { it.delete() }
            successCount++
        }
        completeTask("Completed $successCount / ${links.size} videos!", isError = false, progress = 100)
    }

    private fun downloadTikTokProfile(profileUrl: String, tempDir: File, isAudio: Boolean) {
        val userMatch = Regex("@([A-Za-z0-9._]+)").find(profileUrl)
            ?: throw IllegalArgumentException("Could not find TikTok @username in URL")
        val username = userMatch.groupValues[1]
        val downloadedIds = loadDownloadedIds()

        var cursor = "0"
        var hasMore = true
        var batchNum = 1
        var totalDownloaded = 0
        var resolvedUserId = ""

        try {
            while (hasMore) {
                if (cancelRequested) throw DownloadCancelledException()
                emitProgress(0, "Loading @$username (Batch $batchNum)...", forceNotif = true)

                val json = fetchTikWmProfilePosts(username, resolvedUserId, cursor)
                if (json.optInt("code", -1) != 0 && resolvedUserId.isEmpty()) {
                    try {
                        val infoJson = fetchTikWmJson("https://www.tikwm.com/api/user/info?unique_id=${URLEncoder.encode(username, "UTF-8")}")
                        val uid = infoJson.optJSONObject("data")?.optJSONObject("user")?.optString("id").orEmpty()
                        if (uid.isNotBlank()) {
                            resolvedUserId = uid
                        }
                    } catch (_: Exception) {}
                }
                val finalJson = if (json.optInt("code", -1) != 0 && resolvedUserId.isNotEmpty()) {
                    fetchTikWmProfilePosts(username, resolvedUserId, cursor)
                } else {
                    json
                }
                if (finalJson.optInt("code", -1) != 0) {
                    throw IllegalStateException(finalJson.optString("msg", "Failed to load profile"))
                }

                val data = finalJson.getJSONObject("data")
                val videos = data.optJSONArray("videos") ?: break
                if (videos.length() == 0) break

                for (i in 0 until videos.length()) {
                    if (cancelRequested) throw DownloadCancelledException()
                    val item = videos.getJSONObject(i)
                    val vidId = item.optString("video_id", "")
                    if (vidId.isNotEmpty() && downloadedIds.contains(vidId)) {
                        continue
                    }

                    val mediaUrl = if (isAudio) {
                        item.optString("music")
                    } else {
                        item.optString("hdplay").ifEmpty { item.optString("play") }
                    }
                    if (mediaUrl.isBlank()) continue

                    val label = "Batch $batchNum • Video ${i + 1} / ${videos.length()} (Saved: $totalDownloaded)"
                    emitProgress(0, label, forceNotif = true)

                    val ext = if (isAudio) "mp3" else "mp4"
                    val outFile = File(tempDir, "tiktok_${username}_${vidId.ifEmpty { System.currentTimeMillis().toString() }}.$ext")
                    downloadDirectFile(mediaUrl, outFile, label)
                    saveToPublicDownloads(outFile, isAudio)
                    outFile.delete()

                    if (vidId.isNotEmpty()) {
                        markDownloaded(vidId)
                        downloadedIds.add(vidId)
                    }
                    totalDownloaded++
                }

                hasMore = data.optBoolean("hasMore", false)
                cursor = data.optString("cursor", "0")
                batchNum++
                if (hasMore) Thread.sleep(1100)
            }

            completeTask("Profile @$username: Saved $totalDownloaded new videos!", isError = false, progress = 100)
        } catch (e: DownloadCancelledException) {
            throw e
        } catch (tikErr: Exception) {
            if (totalDownloaded > 0) {
                completeTask("Profile @$username: Saved $totalDownloaded videos!", isError = false, progress = 100)
                return
            }
            try {
                downloadTikTokProfileWithYtDlp(profileUrl, username, tempDir, isAudio)
            } catch (ytErr: Exception) {
                throw IllegalStateException("TikWM: ${tikErr.message} | Engine: ${ytErr.message}")
            }
        }
    }

    private fun downloadTikTokProfileWithYtDlp(
        profileUrl: String,
        username: String,
        tempDir: File,
        isAudio: Boolean
    ) {
        if (cancelRequested) throw DownloadCancelledException()
        emitProgress(0, "Fallback: Loading @$username via engine...", forceNotif = true)

        val archiveFile = File(filesDir, "ytdlp_archive.txt")
        val cookiesFile = File(filesDir, "cookies.txt")
        val request = YoutubeDLRequest(profileUrl)
        request.addOption("-o", "${tempDir.absolutePath}/tiktok_${username}_%(id)s.%(ext)s")
        request.addOption("--max-downloads", "30")
        request.addOption("--download-archive", archiveFile.absolutePath)
        request.addOption("--geo-bypass")
        request.addOption("--no-check-certificates")
        request.addOption("--concurrent-fragments", "4")
        request.addOption("--retries", "3")
        request.addOption("--no-part")
        request.addOption(
            "--user-agent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        )
        if (cookiesFile.exists() && cookiesFile.length() > 0) {
            request.addOption("--cookies", cookiesFile.absolutePath)
        }
        if (isAudio) {
            request.addOption("-x")
            request.addOption("--audio-format", "mp3")
            request.addOption("--audio-quality", "0")
        } else {
            request.addOption("-f", "best[ext=mp4]/best")
        }

        try {
            YoutubeDL.getInstance().execute(request, "dl_job") { progress, etaInSeconds, _ ->
                val pct = progress.toInt().coerceIn(0, 100)
                emitProgress(pct, "@$username — $pct% (ETA ${etaInSeconds}s)")
            }
        } catch (e: Exception) {
            if (cancelRequested) throw DownloadCancelledException()
            val msg = e.message.orEmpty()
            if (!msg.contains("Maximum number of downloads reached", ignoreCase = true) &&
                tempDir.listFiles()?.none { it.isFile } == true
            ) {
                throw e
            }
        }

        val files = tempDir.listFiles()?.filter { it.isFile }.orEmpty()
        var saved = 0
        for (f in files) {
            if (cancelRequested) throw DownloadCancelledException()
            saveToPublicDownloads(f, isAudio)
            f.delete()
            saved++
        }
        if (saved == 0) {
            throw IllegalStateException("No new videos found for @$username (try Browser Login for TikTok)")
        }
        completeTask("Profile @$username: Saved $saved videos!", isError = false, progress = 100)
    }

    private fun downloadTikTokNext30(videoUrl: String, tempDir: File, isAudio: Boolean) {
        emitProgress(0, "Finding video position on creator profile...", forceNotif = true)
        val infoApi = "https://www.tikwm.com/api/?url=${URLEncoder.encode(videoUrl, "UTF-8")}&hd=1"
        val infoJson = JSONObject(httpGetText(infoApi))
        if (infoJson.optInt("code", -1) != 0) {
            throw IllegalStateException("Could not read TikTok video info")
        }

        val infoData = infoJson.getJSONObject("data")
        val targetId = infoData.optString("id", "")
        val author = infoData.optJSONObject("author")
        val username = author?.optString("unique_id", "") ?: ""
        if (targetId.isBlank() || username.isBlank()) {
            throw IllegalStateException("Creator username not found")
        }

        val collected = mutableListOf<JSONObject>()
        var foundTarget = false
        var cursor = "0"
        var hasMore = true
        var pagesScanned = 0

        while (hasMore && collected.size < 30 && pagesScanned < 15) {
            if (cancelRequested) throw DownloadCancelledException()
            pagesScanned++
            emitProgress(0, "Scanning @$username (page $pagesScanned)...", forceNotif = true)

            val listApi = "https://www.tikwm.com/api/user/posts?unique_id=${URLEncoder.encode(username, "UTF-8")}&count=30&cursor=$cursor"
            val listJson = fetchTikWmJson(listApi)
            if (listJson.optInt("code", -1) != 0) break

            val data = listJson.getJSONObject("data")
            val videos = data.optJSONArray("videos") ?: break
            for (i in 0 until videos.length()) {
                val item = videos.getJSONObject(i)
                if (!foundTarget && item.optString("video_id") == targetId) {
                    foundTarget = true
                }
                if (foundTarget) {
                    collected.add(item)
                    if (collected.size >= 30) break
                }
            }

            hasMore = data.optBoolean("hasMore", false)
            cursor = data.optString("cursor", "0")
            if (hasMore && collected.size < 30) Thread.sleep(1150)
        }

        if (collected.isEmpty()) {
            val file = downloadTikTokViaApi(videoUrl, tempDir, isAudio, "Video 1 / 1")
                ?: throw IllegalStateException("Video not found in profile list")
            saveToPublicDownloads(file, isAudio)
            completeTask("Saved: ${file.name}", isError = false, progress = 100)
            return
        }

        var savedCount = 0
        for ((idx, item) in collected.withIndex()) {
            if (cancelRequested) throw DownloadCancelledException()
            val vidId = item.optString("video_id", System.currentTimeMillis().toString())
            val mediaUrl = if (isAudio) {
                item.optString("music")
            } else {
                item.optString("hdplay").ifEmpty { item.optString("play") }
            }
            if (mediaUrl.isBlank()) continue

            val label = "Video ${idx + 1} / ${collected.size}"
            emitProgress(0, "$label — Downloading...", forceNotif = true)

            val ext = if (isAudio) "mp3" else "mp4"
            val outFile = File(tempDir, "tiktok_${username}_${vidId}.$ext")
            downloadDirectFile(mediaUrl, outFile, label)
            saveToPublicDownloads(outFile, isAudio)
            outFile.delete()
            markDownloaded(vidId)
            savedCount++
        }

        completeTask("Saved $savedCount / ${collected.size} videos from @$username!", isError = false, progress = 100)
    }

    private fun downloadSingleItem(
        url: String,
        tempDir: File,
        selectedQuality: String,
        isAudio: Boolean,
        label: String
    ): File {
        // If pre-fetch is currently running for this exact URL & quality, wait for it so we don't duplicate work
        if (activePrefetchUrl == url && activePrefetchQuality == selectedQuality) {
            try {
                activePrefetchFuture?.get()
            } catch (_: Exception) {}
        }

        val cached = cachedPrefetch
        if (cached != null &&
            cached.url == url &&
            cached.quality == selectedQuality &&
            System.currentTimeMillis() - cached.createdAt < 10 * 60 * 1000L
        ) {
            try {
                emitProgress(0, "$label — Instant download...", forceNotif = true)
                val outFile = File(tempDir, cached.fileName)
                downloadDirectFile(cached.mediaUrl, outFile, label)
                if (cached.videoId.isNotBlank()) markDownloaded(cached.videoId)
                cachedPrefetch = null
                return outFile
            } catch (e: DownloadCancelledException) {
                throw e
            } catch (_: Exception) {
                cachedPrefetch = null
            }
        }

        var downloadedFile: File? = null

        if (url.contains("tiktok.com", ignoreCase = true)) {
            downloadedFile = try {
                downloadTikTokViaApi(url, tempDir, isAudio, label)
            } catch (e: DownloadCancelledException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }

        if (downloadedFile == null) {
            downloadedFile = try {
                downloadWithYtDlp(url, tempDir, selectedQuality, label)
            } catch (e: DownloadCancelledException) {
                throw e
            } catch (ytErr: Exception) {
                if (url.contains("instagram.com", ignoreCase = true) && !isAudio) {
                    downloadInstagramEmbedFallback(url, tempDir, label) ?: throw ytErr
                } else {
                    throw ytErr
                }
            }
        }

        return downloadedFile ?: throw IllegalStateException("Download failed")
    }

    private fun downloadTikTokViaApi(url: String, tempDir: File, isAudio: Boolean, label: String): File? {
        if (cancelRequested) throw DownloadCancelledException()
        emitProgress(0, "$label — Fetching TikTok (No Watermark)...")
        val apiUrl = "https://www.tikwm.com/api/?url=${URLEncoder.encode(url, "UTF-8")}&hd=1"
        val jsonText = httpGetText(apiUrl)
        val json = JSONObject(jsonText)
        if (json.optInt("code", -1) != 0) return null

        val data = json.optJSONObject("data") ?: return null
        val mediaUrl = if (isAudio) {
            data.optString("music")
        } else {
            data.optString("hdplay").ifEmpty { data.optString("play") }
        }
        if (mediaUrl.isBlank()) return null

        val ext = if (isAudio) "mp3" else "mp4"
        val id = data.optString("id", System.currentTimeMillis().toString())
        val outFile = File(tempDir, "tiktok_${id}.$ext")
        downloadDirectFile(mediaUrl, outFile, label)
        markDownloaded(id)
        return outFile
    }

    private fun downloadInstagramEmbedFallback(url: String, tempDir: File, label: String): File? {
        if (cancelRequested) throw DownloadCancelledException()
        val match = Regex("/(?:reel|p|tv)/([A-Za-z0-9_-]+)").find(url) ?: return null
        val code = match.groupValues[1]
        emitProgress(0, "$label — Trying Instagram fallback...")

        val embedUrl = "https://www.instagram.com/p/$code/embed/captioned/"
        val html = httpGetText(embedUrl)

        val videoMatch = Regex("\"video_url\":\"(https:[^\"]+)\"").find(html)
            ?: Regex("<video[^>]+src=\"(https:[^\"]+)\"").find(html)
            ?: return null

        val rawUrl = videoMatch.groupValues[1]
            .replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("&amp;", "&")

        val outFile = File(tempDir, "instagram_${code}.mp4")
        downloadDirectFile(rawUrl, outFile, label)
        return outFile
    }

    private fun downloadWithYtDlp(url: String, tempDir: File, selectedQuality: String, label: String): File {
        val isYouTube = url.contains("youtube.com", true) || url.contains("youtu.be", true)
        val strategies = if (isYouTube) {
            listOf("android_vr", "web_safari,mweb", "ios")
        } else {
            listOf("", "AUTO_FORMAT")
        }

        val cookiesFile = File(filesDir, "cookies.txt")
        var lastError: Exception? = null

        for ((idx, client) in strategies.withIndex()) {
            if (cancelRequested) throw DownloadCancelledException()
            tempDir.listFiles()?.forEach { it.delete() }
            try {
                val request = YoutubeDLRequest(url)
                request.addOption("-o", "${tempDir.absolutePath}/%(title).60s_%(id)s.%(ext)s")
                request.addOption("--no-playlist")
                request.addOption("--geo-bypass")
                request.addOption("--no-check-certificates")
                request.addOption("--concurrent-fragments", "4")
                request.addOption("--buffer-size", "64K")
                request.addOption("--retries", "3")
                request.addOption("--fragment-retries", "3")
                request.addOption("--socket-timeout", "12")
                request.addOption("--no-part")
                request.addOption("--no-warnings")
                request.addOption("--no-mtime")
                request.addOption(
                    "--user-agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
                )

                val allowCookies = !isYouTube || client.contains("web")
                if (allowCookies && cookiesFile.exists() && cookiesFile.length() > 0) {
                    request.addOption("--cookies", cookiesFile.absolutePath)
                }

                if (client.isNotEmpty() && client != "AUTO_FORMAT") {
                    request.addOption("--extractor-args", "youtube:player_client=$client")
                }

                if (client == "AUTO_FORMAT") {
                    if (selectedQuality == "Audio Only (MP3)") {
                        request.addOption("-x")
                        request.addOption("--audio-format", "mp3")
                        request.addOption("--audio-quality", "0")
                    } else {
                        request.addOption("--merge-output-format", "mp4")
                    }
                } else when (selectedQuality) {
                    "Fastest (Auto HD)" -> {
                        request.addOption("-f", "22/18/best[ext=mp4]/best")
                    }
                    "Audio Only (MP3)" -> {
                        request.addOption("-x")
                        request.addOption("--audio-format", "mp3")
                        request.addOption("--audio-quality", "0")
                    }
                    "1080p Full HD" -> {
                        request.addOption("-f", "bestvideo[height<=1080][ext=mp4]+bestaudio[ext=m4a]/best[height<=1080]/best")
                        request.addOption("--merge-output-format", "mp4")
                    }
                    "720p HD" -> {
                        request.addOption("-f", "bestvideo[height<=720][ext=mp4]+bestaudio[ext=m4a]/best[height<=720]/best")
                        request.addOption("--merge-output-format", "mp4")
                    }
                    "480p" -> {
                        request.addOption("-f", "bestvideo[height<=480][ext=mp4]+bestaudio[ext=m4a]/best[height<=480]/best")
                        request.addOption("--merge-output-format", "mp4")
                    }
                    else -> {
                        val fmt = if (isYouTube && idx == strategies.lastIndex) {
                            "18/best[ext=mp4]/best"
                        } else {
                            "bestvideo[ext=mp4]+bestaudio[ext=m4a]/bestvideo+bestaudio/best[ext=mp4]/best"
                        }
                        request.addOption("-f", fmt)
                        request.addOption("--merge-output-format", "mp4")
                    }
                }

                emitProgress(0, "$label — Fetching video info...", forceNotif = true)
                var lastUiUpdate = 0L
                YoutubeDL.getInstance().execute(request, "dl_job") { progress, etaInSeconds, _ ->
                    val now = System.currentTimeMillis()
                    if (now - lastUiUpdate >= 150 || progress >= 99f) {
                        lastUiUpdate = now
                        val pct = progress.toInt().coerceIn(0, 100)
                        val msg = if (pct <= 0) {
                            "$label — Connecting stream..."
                        } else {
                            "$label — $pct% (ETA ${etaInSeconds}s)"
                        }
                        emitProgress(pct, msg)
                    }
                }

                if (cancelRequested) throw DownloadCancelledException()
                val file = tempDir.listFiles()?.firstOrNull { it.isFile }
                if (file != null) return file
            } catch (e: Exception) {
                if (cancelRequested) throw DownloadCancelledException()
                lastError = e
            }
        }
        val isPinterest = url.contains("pinterest.com", true) || url.contains("pin.it", true)
        if (isPinterest) {
            try {
                val pinFile = downloadPinterestFallback(url, tempDir, label)
                if (pinFile != null) return pinFile
            } catch (e: Exception) {
                if (cancelRequested) throw DownloadCancelledException()
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("No output file produced")
    }

    private fun downloadPinterestFallback(url: String, tempDir: File, label: String): File? {
        emitProgress(5, "$label — Checking Pinterest media...", forceNotif = true)
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 12000
            readTimeout = 15000
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
            )
        }
        val html = conn.inputStream.bufferedReader().use { it.readText() }
        val videoMatch = Regex("""https://v\d*\.pinimg\.com/videos/[^"'\s<>]+\.mp4""").find(html)
            ?: Regex("""<meta[^>]+property=["']og:video["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(html)
                ?.groupValues?.getOrNull(1)?.let { Regex(""".*""").find(it) }
        val videoUrl = videoMatch?.value?.replace("\u002F", "/")
        if (!videoUrl.isNullOrBlank() && videoUrl.startsWith("http")) {
            val outFile = File(tempDir, "pinterest_${System.currentTimeMillis()}.mp4")
            downloadDirectFile(videoUrl, outFile, label)
            return outFile
        }
        val imgMatch = Regex("""https://i\.pinimg\.com/originals/[^"'\s<>]+\.(?:jpg|jpeg|png|webp)""", RegexOption.IGNORE_CASE).find(html)
            ?: Regex("""<meta[^>]+property=["']og:image["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(html)
        val imgUrl = if (imgMatch != null && imgMatch.groupValues.size > 1) imgMatch.groupValues[1] else imgMatch?.value
        if (!imgUrl.isNullOrBlank() && imgUrl.startsWith("http")) {
            val ext = imgUrl.substringAfterLast('.', "jpg").substringBefore('?').lowercase().let {
                if (it in listOf("jpg", "jpeg", "png", "webp")) it else "jpg"
            }
            val outFile = File(tempDir, "pinterest_${System.currentTimeMillis()}.$ext")
            downloadDirectFile(imgUrl, outFile, label)
            return outFile
        }
        return null
    }

    private fun loadDownloadedIds(): MutableSet<String> {
        val file = File(filesDir, "downloaded_ids.txt")
        if (!file.exists()) return mutableSetOf()
        return file.readLines().map { it.trim() }.filter { it.isNotEmpty() }.toMutableSet()
    }

    private fun markDownloaded(id: String) {
        if (id.isBlank()) return
        File(filesDir, "downloaded_ids.txt").appendText("$id\n")
    }

    private fun fetchTikWmProfilePosts(username: String, userId: String, cursor: String): JSONObject {
        val url = if (userId.isNotBlank()) {
            "https://www.tikwm.com/api/user/posts?user_id=${URLEncoder.encode(userId, "UTF-8")}&count=30&cursor=$cursor"
        } else {
            "https://www.tikwm.com/api/user/posts?unique_id=${URLEncoder.encode(username, "UTF-8")}&count=30&cursor=$cursor"
        }
        val first = fetchTikWmJson(url)
        if (first.optInt("code", -1) == 0 || userId.isNotBlank()) return first
        Thread.sleep(1200)
        val altUrl = "https://www.tikwm.com/api/user/posts?unique_id=${URLEncoder.encode("@$username", "UTF-8")}&count=30&cursor=$cursor"
        return fetchTikWmJson(altUrl)
    }

    private fun fetchTikWmJson(urlStr: String): JSONObject {
        var lastErr: Exception? = null
        val ua = "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        for (attempt in 0 until 3) {
            if (cancelRequested) throw DownloadCancelledException()
            try {
                val cfCookie = try {
                    CookieManager.getInstance().getCookie("https://www.tikwm.com").orEmpty()
                } catch (_: Exception) { "" }

                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 12000
                    readTimeout = 15000
                    setRequestProperty("User-Agent", ua)
                    setRequestProperty("Accept", "application/json, text/plain, */*")
                    setRequestProperty("Referer", "https://www.tikwm.com/")
                    setRequestProperty("Origin", "https://www.tikwm.com")
                    if (cfCookie.isNotBlank()) {
                        setRequestProperty("Cookie", cfCookie)
                    }
                }
                val code = conn.responseCode
                val body = try {
                    if (code >= 400) {
                        val errBody = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                        if (code == 403 || errBody.contains("Just a moment", ignoreCase = true)) {
                            val webBody = fetchJsonViaWebView(urlStr, ua)
                            if (webBody != null) {
                                return JSONObject(webBody)
                            }
                        }
                        throw IllegalStateException("HTTP $code: ${errBody.take(120)}")
                    }
                    conn.inputStream.bufferedReader().use { it.readText() }
                } finally {
                    conn.disconnect()
                }
                val json = JSONObject(body)
                if (json.optInt("code", -1) != 0) {
                    val msg = json.optString("msg", "")
                    if ((msg.contains("limit", true) || msg.contains("second", true) || msg.contains("busy", true)) && attempt < 2) {
                        Thread.sleep(1500)
                        continue
                    }
                }
                return json
            } catch (e: Exception) {
                if (cancelRequested) throw DownloadCancelledException()
                lastErr = e
                if (attempt < 2) Thread.sleep(1500)
            }
        }
        throw lastErr ?: IllegalStateException("TikWM request failed")
    }

    private fun fetchJsonViaWebView(urlStr: String, userAgent: String): String? {
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<String?>(null)
        val webViewRef = AtomicReference<WebView?>(null)

        mainHandler.post {
            try {
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)
                val wv = WebView(applicationContext).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.userAgentString = userAgent
                    webViewClient = WebViewClient()
                }
                cm.setAcceptThirdPartyCookies(wv, true)
                webViewRef.set(wv)
                wv.loadUrl(urlStr)

                var checks = 0
                val poller = object : Runnable {
                    override fun run() {
                        if (cancelRequested || checks >= 16) {
                            latch.countDown()
                            return
                        }
                        checks++
                        wv.evaluateJavascript("(function(){return document.body ? document.body.innerText : '';})()") { raw ->
                            val text = try {
                                JSONObject("{\"v\":$raw}").optString("v", "").trim()
                            } catch (_: Exception) { "" }

                            if (text.startsWith("{") && text.endsWith("}")) {
                                CookieManager.getInstance().flush()
                                resultRef.set(text)
                                latch.countDown()
                            } else {
                                mainHandler.postDelayed(this, 1000L)
                            }
                        }
                    }
                }
                mainHandler.postDelayed(poller, 1500L)
            } catch (_: Exception) {
                latch.countDown()
            }
        }

        latch.await(20, TimeUnit.SECONDS)
        mainHandler.post {
            try {
                webViewRef.get()?.apply {
                    stopLoading()
                    destroy()
                }
            } catch (_: Exception) {}
        }
        return resultRef.get()
    }

    private fun httpGetText(urlStr: String, retries: Int = 1): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 12000
            readTimeout = 15000
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
            )
            setRequestProperty("Accept", "application/json, text/plain, */*")
        }
        return try {
            val code = conn.responseCode
            if (code == 429 && retries > 0) {
                conn.disconnect()
                Thread.sleep(1500)
                return httpGetText(urlStr, retries - 1)
            }
            if (code >= 400) {
                val errBody = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                throw IllegalStateException("HTTP $code: ${errBody.take(120)}")
            }
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun openDirectConnection(fileUrl: String, rangeHeader: String? = null): HttpURLConnection {
        return (URL(fileUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 30000
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
            )
            if (rangeHeader != null) {
                setRequestProperty("Range", rangeHeader)
            }
        }
    }

    private fun formatSpeed(bytesPerSec: Double): String {
        val mb = bytesPerSec / (1024.0 * 1024.0)
        return if (mb >= 1.0) String.format(Locale.US, "%.1f MB/s", mb) else String.format(Locale.US, "%.0f KB/s", bytesPerSec / 1024.0)
    }

    private fun downloadDirectFile(fileUrl: String, outFile: File, label: String) {
        val conn = openDirectConnection(fileUrl, "bytes=0-")
        val code = conn.responseCode
        val total = conn.contentLengthLong
        val startTime = System.currentTimeMillis()
        val downloaded = AtomicLong(0L)
        val lastUiUpdate = AtomicLong(0L)

        fun updateProgressUi() {
            if (total <= 0) return
            val now = System.currentTimeMillis()
            val prev = lastUiUpdate.get()
            if (now - prev >= 150 && lastUiUpdate.compareAndSet(prev, now)) {
                val done = downloaded.get()
                val pct = ((done * 100) / total).toInt().coerceIn(0, 100)
                val elapsedSec = ((now - startTime).coerceAtLeast(1L)) / 1000.0
                val speed = formatSpeed(done / elapsedSec)
                emitProgress(pct, "$label — $pct% ($speed)")
            }
        }

        if (code == HttpURLConnection.HTTP_PARTIAL && total > 1_500_000L) {
            val threadCount = 4
            val chunkSize = total / threadCount
            val firstEnd = chunkSize - 1
            val errorRef = AtomicReference<Throwable?>(null)
            val latch = CountDownLatch(threadCount - 1)

            for (t in 1 until threadCount) {
                val rangeStart = t * chunkSize
                val rangeEnd = if (t == threadCount - 1) total - 1 else (t + 1) * chunkSize - 1
                chunkPool.execute {
                    var partConn: HttpURLConnection? = null
                    try {
                        partConn = openDirectConnection(fileUrl, "bytes=$rangeStart-$rangeEnd")
                        BufferedInputStream(partConn.inputStream, 65536).use { input ->
                            RandomAccessFile(outFile, "rw").use { raf ->
                                raf.seek(rangeStart)
                                val buffer = ByteArray(65536)
                                var remaining = rangeEnd - rangeStart + 1
                                while (remaining > 0) {
                                    if (cancelRequested) throw DownloadCancelledException()
                                    val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                                    val read = input.read(buffer, 0, toRead)
                                    if (read == -1) break
                                    raf.write(buffer, 0, read)
                                    remaining -= read
                                    downloaded.addAndGet(read.toLong())
                                    updateProgressUi()
                                }
                            }
                        }
                    } catch (e: Throwable) {
                        errorRef.compareAndSet(null, e)
                    } finally {
                        partConn?.disconnect()
                        latch.countDown()
                    }
                }
            }

            try {
                BufferedInputStream(conn.inputStream, 65536).use { input ->
                    RandomAccessFile(outFile, "rw").use { raf ->
                        raf.seek(0L)
                        val buffer = ByteArray(65536)
                        var remaining = firstEnd + 1
                        while (remaining > 0) {
                            if (cancelRequested) throw DownloadCancelledException()
                            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                            val read = input.read(buffer, 0, toRead)
                            if (read == -1) break
                            raf.write(buffer, 0, read)
                            remaining -= read
                            downloaded.addAndGet(read.toLong())
                            updateProgressUi()
                        }
                    }
                }
            } finally {
                conn.disconnect()
                latch.await()
            }

            errorRef.get()?.let {
                if (it is DownloadCancelledException) throw it
                throw RuntimeException(it.message ?: "Parallel download failed", it)
            }
        } else {
            try {
                BufferedInputStream(conn.inputStream, 65536).use { input ->
                    BufferedOutputStream(FileOutputStream(outFile), 65536).use { output ->
                        val buffer = ByteArray(65536)
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            if (cancelRequested) throw DownloadCancelledException()
                            output.write(buffer, 0, read)
                            downloaded.addAndGet(read.toLong())
                            updateProgressUi()
                        }
                    }
                }
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun saveToPublicDownloads(sourceFile: File, isAudio: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val lowerName = sourceFile.name.lowercase(Locale.US)
            val mimeType = when {
                isAudio -> "audio/mpeg"
                lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg") -> "image/jpeg"
                lowerName.endsWith(".png") -> "image/png"
                lowerName.endsWith(".webp") -> "image/webp"
                else -> "video/mp4"
            }
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, sourceFile.name)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/VideoDownloader")
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Failed to create MediaStore entry")

            contentResolver.openOutputStream(uri)?.use { out ->
                sourceFile.inputStream().use { input ->
                    input.copyTo(out, 65536)
                }
            }
        } else {
            val downloadsDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "VideoDownloader"
            )
            downloadsDir.mkdirs()
            val dest = File(downloadsDir, sourceFile.name)
            sourceFile.copyTo(dest, overwrite = true)
        }
    }

    private fun runSnowVideoTask(songUrl: String, imagePath: String, isVertical: Boolean = false) {
        workerExecutor.execute {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VideoDownloader::SnowRender")
            wakeLock.acquire(60 * 60 * 1000L)

            val tempDir = File(cacheDir, "snow_${System.currentTimeMillis()}")
            tempDir.mkdirs()

            try {
                if (!engineInitialized) {
                    emitProgress(0, "Initializing engine...", forceNotif = true)
                    YoutubeDL.getInstance().init(applicationContext)
                    FFmpeg.getInstance().init(applicationContext)
                    engineInitialized = true
                }

                val audioDir = File(tempDir, "audio").apply { mkdirs() }
                val audioFile = downloadAudioM4a(songUrl, audioDir)
                if (cancelRequested) throw DownloadCancelledException()

                val thumbFile = File(imagePath)
                if (!thumbFile.exists()) throw IllegalStateException("Thumbnail image not found")

                val orientTag = if (isVertical) "9x16" else "16x9"
                val orientLabel = if (isVertical) "Vertical 9:16" else "Horizontal 16:9"
                val outName = "SnowVideo_${orientTag}_${System.currentTimeMillis()}.mp4"
                val outFile = File(tempDir, outName)

                emitProgress(40, "Rendering 720p $orientLabel Snow Video...", forceNotif = true)
                renderSnowVideo720p(thumbFile, audioFile, outFile, isVertical)
                if (cancelRequested) throw DownloadCancelledException()

                emitProgress(99, "Saving to Downloads...", forceNotif = true)
                saveToPublicDownloads(outFile, isAudio = false)
                completeTask("Saved 720p $orientLabel Snow Video: $outName", isError = false, progress = 100)
            } catch (_: DownloadCancelledException) {
                completeTask("Snow video cancelled.", isError = false, progress = 0)
            } catch (e: Exception) {
                completeTask("Error: ${e.message}", isError = true, progress = 0)
            } finally {
                tempDir.deleteRecursively()
                if (wakeLock.isHeld) wakeLock.release()
            }
        }
    }

    private fun downloadAudioM4a(url: String, audioDir: File): File {
        val isYouTube = url.contains("youtube.com", true) || url.contains("youtu.be", true)
        val strategies = if (isYouTube) listOf("android_vr", "web_safari,mweb", "ios") else listOf("")
        val cookiesFile = File(filesDir, "cookies.txt")
        var lastError: Exception? = null

        for (client in strategies) {
            if (cancelRequested) throw DownloadCancelledException()
            audioDir.listFiles()?.forEach { it.delete() }
            try {
                val request = YoutubeDLRequest(url)
                request.addOption("-o", "${audioDir.absolutePath}/song_%(id)s.%(ext)s")
                request.addOption("--no-playlist")
                request.addOption("--geo-bypass")
                request.addOption("--no-check-certificates")
                request.addOption("--concurrent-fragments", "4")
                request.addOption("--no-part")
                request.addOption("--no-warnings")
                request.addOption("-x")
                request.addOption("--audio-format", "m4a")
                request.addOption("--audio-quality", "0")
                request.addOption("-f", "bestaudio[ext=m4a][abr>=128]/bestaudio[ext=m4a]/bestaudio/best")
                request.addOption(
                    "--user-agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
                )
                val allowCookies = !isYouTube || client.contains("web")
                if (allowCookies && cookiesFile.exists() && cookiesFile.length() > 0) {
                    request.addOption("--cookies", cookiesFile.absolutePath)
                }
                if (client.isNotEmpty()) {
                    request.addOption("--extractor-args", "youtube:player_client=$client")
                }

                var lastUi = 0L
                YoutubeDL.getInstance().execute(request, "dl_job") { progress, eta, _ ->
                    val now = System.currentTimeMillis()
                    if (now - lastUi >= 150 || progress >= 99f) {
                        lastUi = now
                        val scaled = (progress.coerceIn(0f, 100f) * 0.40f).toInt()
                        emitProgress(scaled, "Downloading song audio — ${progress.toInt().coerceIn(0, 100)}% (ETA ${eta}s)")
                    }
                }
                val file = audioDir.listFiles()?.firstOrNull { it.isFile }
                if (file != null) return file
            } catch (e: Exception) {
                if (cancelRequested) throw DownloadCancelledException()
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("Could not download song audio")
    }

    private data class SnowFlake(
        var x: Float,
        var y: Float,
        val radius: Float,
        val speedY: Float,
        val swayAmp: Float,
        val phase: Float,
        val alpha: Int
    )

    private fun renderSnowVideo720p(imageFile: File, audioFile: File, outFile: File, isVertical: Boolean = false) {
        val width = if (isVertical) 720 else 1280
        val height = if (isVertical) 1280 else 720
        val fps = 30
        val frameDurationUs = 1_000_000L / fps

        val rawBitmap = BitmapFactory.decodeFile(imageFile.absolutePath)
            ?: throw IllegalStateException("Unable to decode image")
        val bgBitmap = createCenterCrop720p(rawBitmap, width, height)
        if (rawBitmap !== bgBitmap) rawBitmap.recycle()

        val audioExtractor = MediaExtractor()
        audioExtractor.setDataSource(audioFile.absolutePath)
        var audioTrackIdx = -1
        var audioFormat: MediaFormat? = null
        for (i in 0 until audioExtractor.trackCount) {
            val fmt = audioExtractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith("audio/")) {
                audioTrackIdx = i
                audioFormat = fmt
                break
            }
        }
        if (audioTrackIdx == -1 || audioFormat == null) {
            bgBitmap.recycle()
            audioExtractor.release()
            throw IllegalStateException("No audio track found in downloaded song")
        }
        audioExtractor.selectTrack(audioTrackIdx)

        val durationUs = if (audioFormat.containsKey(MediaFormat.KEY_DURATION)) {
            audioFormat.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(1_000_000L)
        } else {
            180_000_000L
        }
        val totalFrames = ((durationUs / 1_000_000.0) * fps).toInt().coerceAtLeast(fps)

        val videoFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 4_500_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }

        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val inputSurface = encoder.createInputSurface()
        encoder.start()

        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerVideoTrack = -1
        var muxerAudioTrack = -1
        var muxerStarted = false
        var encodedFrameCount = 0L
        val bufferInfo = MediaCodec.BufferInfo()

        val rng = Random(System.currentTimeMillis())
        val flakes = Array(110) {
            SnowFlake(
                x = rng.nextFloat() * width,
                y = rng.nextFloat() * height,
                radius = 1.8f + rng.nextFloat() * 4.5f,
                speedY = 2.0f + rng.nextFloat() * 4.5f,
                swayAmp = 0.4f + rng.nextFloat() * 1.4f,
                phase = rng.nextFloat() * 6.28f,
                alpha = 110 + rng.nextInt(135)
            )
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        val dstRect = Rect(0, 0, width, height)

        fun drainEncoder(endOfStream: Boolean) {
            if (endOfStream) encoder.signalEndOfInputStream()
            while (true) {
                val outIndex = encoder.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000L else 0L)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (!endOfStream) break
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (muxerStarted) throw IllegalStateException("Format changed twice")
                        muxerVideoTrack = muxer.addTrack(encoder.outputFormat)
                        muxerAudioTrack = muxer.addTrack(audioFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                    outIndex >= 0 -> {
                        val encodedData = encoder.getOutputBuffer(outIndex)
                        if (encodedData != null && bufferInfo.size > 0) {
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxerStarted) {
                                encodedData.position(bufferInfo.offset)
                                encodedData.limit(bufferInfo.offset + bufferInfo.size)
                                bufferInfo.presentationTimeUs = encodedFrameCount * frameDurationUs
                                muxer.writeSampleData(muxerVideoTrack, encodedData, bufferInfo)
                                encodedFrameCount++
                            }
                        }
                        encoder.releaseOutputBuffer(outIndex, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }
        }

        try {
            var lastUi = 0L
            for (frame in 0 until totalFrames) {
                if (cancelRequested) throw DownloadCancelledException()
                val canvas: Canvas = inputSurface.lockHardwareCanvas()
                try {
                    canvas.drawBitmap(bgBitmap, null, dstRect, null)
                    val tSec = frame / fps.toFloat()
                    for (flake in flakes) {
                        flake.y += flake.speedY
                        flake.x += sin((tSec * 2.0f + flake.phase).toDouble()).toFloat() * flake.swayAmp
                        if (flake.y > height + 10f) {
                            flake.y = -10f
                            flake.x = rng.nextFloat() * width
                        }
                        if (flake.x < -10f) flake.x = width + 10f
                        if (flake.x > width + 10f) flake.x = -10f
                        paint.alpha = flake.alpha
                        canvas.drawCircle(flake.x, flake.y, flake.radius, paint)
                    }
                } finally {
                    inputSurface.unlockCanvasAndPost(canvas)
                }
                drainEncoder(false)

                val now = System.currentTimeMillis()
                if (now - lastUi >= 200) {
                    lastUi = now
                    val pct = 40 + ((frame * 55) / totalFrames)
                    emitProgress(pct, "Rendering 720p ${if (isVertical) "9:16" else "16:9"} Snow Video — $pct%")
                }
            }

            drainEncoder(true)

            if (muxerStarted && muxerAudioTrack >= 0) {
                emitProgress(96, "Adding song audio...", forceNotif = true)
                val audioBuf = ByteBuffer.allocateDirect(256 * 1024)
                val audioInfo = MediaCodec.BufferInfo()
                while (true) {
                    if (cancelRequested) throw DownloadCancelledException()
                    val sampleSize = audioExtractor.readSampleData(audioBuf, 0)
                    if (sampleSize < 0) break
                    audioInfo.offset = 0
                    audioInfo.size = sampleSize
                    audioInfo.presentationTimeUs = audioExtractor.sampleTime
                    audioInfo.flags = audioExtractor.sampleFlags
                    muxer.writeSampleData(muxerAudioTrack, audioBuf, audioInfo)
                    audioExtractor.advance()
                }
            }
        } finally {
            bgBitmap.recycle()
            try { encoder.stop() } catch (_: Exception) {}
            try { encoder.release() } catch (_: Exception) {}
            try { inputSurface.release() } catch (_: Exception) {}
            try { audioExtractor.release() } catch (_: Exception) {}
            try {
                if (muxerStarted) muxer.stop()
            } catch (_: Exception) {}
            try { muxer.release() } catch (_: Exception) {}
        }
    }

    private fun createCenterCrop720p(src: Bitmap, targetW: Int, targetH: Int): Bitmap {
        val scale = maxOf(targetW.toFloat() / src.width, targetH.toFloat() / src.height)
        val scaledW = (src.width * scale).toInt().coerceAtLeast(targetW)
        val scaledH = (src.height * scale).toInt().coerceAtLeast(targetH)
        val scaled = Bitmap.createScaledBitmap(src, scaledW, scaledH, true)
        val x = ((scaledW - targetW) / 2).coerceAtLeast(0)
        val y = ((scaledH - targetH) / 2).coerceAtLeast(0)
        val cropped = Bitmap.createBitmap(scaled, x, y, targetW, targetH)
        if (scaled !== cropped && scaled !== src) scaled.recycle()
        return cropped
    }


    private fun runYtLiveTask(streamKey: String, songUrl: String, localAudioPath: String, imagePath: String) {
        workerExecutor.execute {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VideoDownloader::YtLive")
            wakeLock.acquire(4 * 60 * 60 * 1000L)

            val tempDir = File(cacheDir, "ytlive_${System.currentTimeMillis()}")
            tempDir.mkdirs()

            try {
                if (!engineInitialized) {
                    emitProgress(0, "Initializing engine...", forceNotif = true)
                    YoutubeDL.getInstance().init(applicationContext)
                    FFmpeg.getInstance().init(applicationContext)
                    engineInitialized = true
                }

                val rawAudioFile = if (songUrl.isNotEmpty()) {
                    val audioDir = File(tempDir, "audio").apply { mkdirs() }
                    downloadAudioM4a(songUrl, audioDir)
                } else {
                    val f = File(localAudioPath)
                    if (!f.exists()) throw IllegalStateException("Selected local audio file not found")
                    f
                }
                if (cancelRequested) throw DownloadCancelledException()

                val thumbFile = File(imagePath)
                if (!thumbFile.exists()) throw IllegalStateException("Thumbnail image not found")

                val aacAudioFile = ensureAacAudioFile(rawAudioFile, tempDir)
                if (cancelRequested) throw DownloadCancelledException()

                val streamedSec = streamSnowLive720p(streamKey, thumbFile, aacAudioFile)
                completeTask("YT Live ended (${formatLiveDuration(streamedSec)}).", isError = false, progress = 100)
            } catch (_: DownloadCancelledException) {
                completeTask("YT Live stream stopped.", isError = false, progress = 0)
            } catch (e: Exception) {
                completeTask("Live Error: ${e.message}", isError = true, progress = 0)
            } finally {
                tempDir.deleteRecursively()
                if (wakeLock.isHeld) wakeLock.release()
            }
        }
    }

    private fun ensureAacAudioFile(inputAudio: File, tempDir: File): File {
        var needsTranscode = true
        val probe = MediaExtractor()
        try {
            probe.setDataSource(inputAudio.absolutePath)
            for (i in 0 until probe.trackCount) {
                val fmt = probe.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
                    val sr = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0
                    val ch = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 0
                    if ((sr == 44100 || sr == 48000) && ch in 1..2) {
                        needsTranscode = false
                    }
                    break
                }
            }
        } catch (_: Exception) {
            needsTranscode = true
        } finally {
            try { probe.release() } catch (_: Exception) {}
        }

        if (!needsTranscode) return inputAudio

        emitProgress(42, "Converting audio to AAC for Live...", forceNotif = true)
        val outAac = File(tempDir, "live_audio.m4a")
        transcodeAudioToAac(inputAudio, outAac)
        if (!outAac.exists() || outAac.length() == 0L) {
            throw IllegalStateException("Failed to prepare AAC audio for live stream")
        }
        return outAac
    }

    private fun transcodeAudioToAac(inputFile: File, outM4a: File) {
        val extractor = MediaExtractor()
        extractor.setDataSource(inputFile.absolutePath)
        var trackIdx = -1
        var inFmt: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith("audio/")) {
                trackIdx = i
                inFmt = fmt
                break
            }
        }
        if (trackIdx == -1 || inFmt == null) {
            extractor.release()
            throw IllegalStateException("No audio track found in file")
        }
        extractor.selectTrack(trackIdx)

        val inMime = inFmt.getString(MediaFormat.KEY_MIME)!!
        val sampleRate = if (inFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
            inFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        } else 44100
        val channelCount = if (inFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
            inFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
        } else 2

        val decoder = MediaCodec.createDecoderByType(inMime)
        decoder.configure(inFmt, null, null, 0)
        decoder.start()

        val aacFmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channelCount).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 256_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        encoder.configure(aacFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()

        val muxer = MediaMuxer(outM4a.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerTrack = -1
        var muxerStarted = false

        val decInfo = MediaCodec.BufferInfo()
        val encInfo = MediaCodec.BufferInfo()
        var extractorDone = false
        var decoderDone = false
        var encoderDone = false

        try {
            while (!encoderDone) {
                if (cancelRequested) throw DownloadCancelledException()

                if (!extractorDone) {
                    val inIdx = decoder.dequeueInputBuffer(5_000L)
                    if (inIdx >= 0) {
                        val buf = decoder.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            extractorDone = true
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                if (!decoderDone) {
                    val decOutIdx = decoder.dequeueOutputBuffer(decInfo, 5_000L)
                    if (decOutIdx >= 0) {
                        val pcmBuf = decoder.getOutputBuffer(decOutIdx)
                        val isEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        if (pcmBuf != null && decInfo.size > 0) {
                            pcmBuf.position(decInfo.offset)
                            pcmBuf.limit(decInfo.offset + decInfo.size)
                            var remaining = decInfo.size
                            var offset = decInfo.offset
                            while (remaining > 0) {
                                val encInIdx = encoder.dequeueInputBuffer(10_000L)
                                if (encInIdx >= 0) {
                                    val encInBuf = encoder.getInputBuffer(encInIdx)!!
                                    val chunk = minOf(remaining, encInBuf.capacity())
                                    encInBuf.clear()
                                    pcmBuf.position(offset)
                                    pcmBuf.limit(offset + chunk)
                                    encInBuf.put(pcmBuf)
                                    encoder.queueInputBuffer(encInIdx, 0, chunk, decInfo.presentationTimeUs, 0)
                                    offset += chunk
                                    remaining -= chunk
                                }
                            }
                        }
                        decoder.releaseOutputBuffer(decOutIdx, false)
                        if (isEos) {
                            val encInIdx = encoder.dequeueInputBuffer(10_000L)
                            if (encInIdx >= 0) {
                                encoder.queueInputBuffer(encInIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            }
                            decoderDone = true
                        }
                    }
                }

                while (true) {
                    val encOutIdx = encoder.dequeueOutputBuffer(encInfo, 0L)
                    if (encOutIdx == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    if (encOutIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (!muxerStarted) {
                            muxerTrack = muxer.addTrack(encoder.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                    } else if (encOutIdx >= 0) {
                        val outBuf = encoder.getOutputBuffer(encOutIdx)
                        if (outBuf != null && encInfo.size > 0 && (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxerStarted) {
                            outBuf.position(encInfo.offset)
                            outBuf.limit(encInfo.offset + encInfo.size)
                            muxer.writeSampleData(muxerTrack, outBuf, encInfo)
                        }
                        encoder.releaseOutputBuffer(encOutIdx, false)
                        if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encoderDone = true
                            break
                        }
                    }
                }
            }
        } finally {
            try { decoder.stop() } catch (_: Exception) {}
            try { decoder.release() } catch (_: Exception) {}
            try { encoder.stop() } catch (_: Exception) {}
            try { encoder.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
            try { if (muxerStarted) muxer.stop() } catch (_: Exception) {}
            try { muxer.release() } catch (_: Exception) {}
        }
    }

    private fun formatLiveDuration(totalSec: Int): String {
        val m = totalSec / 60
        val s = totalSec % 60
        return String.format(Locale.US, "%02d:%02d", m, s)
    }

    private fun streamSnowLive720p(streamKey: String, imageFile: File, audioFile: File): Int {
        val width = 1280
        val height = 720
        val fps = 30
        val frameDurationUs = 1_000_000L / fps

        val rawBitmap = BitmapFactory.decodeFile(imageFile.absolutePath)
            ?: throw IllegalStateException("Unable to decode thumbnail image")
        val bgBitmap = createCenterCrop720p(rawBitmap, width, height)
        if (rawBitmap !== bgBitmap) rawBitmap.recycle()

        val audioExtractor = MediaExtractor()
        audioExtractor.setDataSource(audioFile.absolutePath)
        var audioTrackIdx = -1
        var audioFormat: MediaFormat? = null
        for (i in 0 until audioExtractor.trackCount) {
            val fmt = audioExtractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith("audio/")) {
                audioTrackIdx = i
                audioFormat = fmt
                break
            }
        }
        if (audioTrackIdx == -1 || audioFormat == null) {
            bgBitmap.recycle()
            audioExtractor.release()
            throw IllegalStateException("No audio track found for live stream")
        }
        audioExtractor.selectTrack(audioTrackIdx)

        val sampleRate = if (audioFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
            audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        } else 44100
        val channelCount = if (audioFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
            audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        } else 2
        val durationUs = if (audioFormat.containsKey(MediaFormat.KEY_DURATION)) {
            audioFormat.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(1_000_000L)
        } else {
            180_000_000L
        }
        val totalFrames = ((durationUs / 1_000_000.0) * fps).toInt().coerceAtLeast(fps)
        val totalSec = (durationUs / 1_000_000L).toInt().coerceAtLeast(1)

        val connectLatch = CountDownLatch(1)
        val connectErrorRef = AtomicReference<String?>(null)
        val streamLost = AtomicBoolean(false)
        val liveBitrateKbps = AtomicLong(0L)

        val connectChecker = object : ConnectChecker {
            override fun onConnectionStarted(url: String) {}
            override fun onConnectionSuccess() {
                connectLatch.countDown()
            }
            override fun onNewBitrate(bitrate: Long) {
                liveBitrateKbps.set(bitrate / 1000L)
            }
            override fun onConnectionFailed(reason: String) {
                connectErrorRef.compareAndSet(null, reason)
                streamLost.set(true)
                connectLatch.countDown()
            }
            override fun onDisconnect() {
                streamLost.set(true)
                connectLatch.countDown()
            }
            override fun onAuthError() {
                connectErrorRef.compareAndSet(null, "Invalid Stream Key (Auth Error)")
                streamLost.set(true)
                connectLatch.countDown()
            }
            override fun onAuthSuccess() {}
        }

        val rtmpClient = RtmpClient(connectChecker)
        rtmpClient.setAudioInfo(sampleRate, channelCount > 1)
        rtmpClient.setVideoResolution(width, height)
        rtmpClient.setFps(fps)

        emitProgress(45, "Connecting to YouTube Live...", forceNotif = true)
        rtmpClient.connect("rtmp://a.rtmp.youtube.com/live2/$streamKey")
        val connectedInTime = connectLatch.await(15, TimeUnit.SECONDS)
        val connErr = connectErrorRef.get()
        if (connErr != null) {
            bgBitmap.recycle()
            audioExtractor.release()
            try { rtmpClient.disconnect() } catch (_: Exception) {}
            throw IllegalStateException(connErr)
        }
        if (!connectedInTime || streamLost.get()) {
            bgBitmap.recycle()
            audioExtractor.release()
            try { rtmpClient.disconnect() } catch (_: Exception) {}
            throw IllegalStateException("Could not connect to YouTube RTMP server")
        }

        val videoFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 3_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }

        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val inputSurface = encoder.createInputSurface()
        encoder.start()

        val bufferInfo = MediaCodec.BufferInfo()
        val audioBuf = ByteBuffer.allocateDirect(64 * 1024)
        val audioInfo = MediaCodec.BufferInfo()
        var videoInfoSent = false
        var lastStreamedSec = 0

        val rng = Random(System.currentTimeMillis())
        val flakes = Array(110) {
            SnowFlake(
                x = rng.nextFloat() * width,
                y = rng.nextFloat() * height,
                radius = 1.8f + rng.nextFloat() * 4.5f,
                speedY = 2.0f + rng.nextFloat() * 4.5f,
                swayAmp = 0.4f + rng.nextFloat() * 1.4f,
                phase = rng.nextFloat() * 6.28f,
                alpha = 110 + rng.nextInt(135)
            )
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        val dstRect = Rect(0, 0, width, height)

        fun drainLiveEncoder(ptsUs: Long) {
            while (true) {
                val outIndex = encoder.dequeueOutputBuffer(bufferInfo, 0L)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = encoder.outputFormat
                        val sps = outFmt.getByteBuffer("csd-0")
                        val pps = outFmt.getByteBuffer("csd-1")
                        if (sps != null && !videoInfoSent) {
                            rtmpClient.setVideoInfo(sps, pps, null)
                            videoInfoSent = true
                        }
                    }
                    outIndex >= 0 -> {
                        val encodedData = encoder.getOutputBuffer(outIndex)
                        if (encodedData != null && bufferInfo.size > 0) {
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && videoInfoSent) {
                                encodedData.position(bufferInfo.offset)
                                encodedData.limit(bufferInfo.offset + bufferInfo.size)
                                bufferInfo.presentationTimeUs = ptsUs
                                rtmpClient.sendVideo(encodedData, bufferInfo)
                            }
                        }
                        encoder.releaseOutputBuffer(outIndex, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }
        }

        try {
            val streamStartNs = System.nanoTime()
            var lastUi = 0L

            for (frame in 0 until totalFrames) {
                if (cancelRequested) throw DownloadCancelledException()
                if (streamLost.get()) throw IllegalStateException(connectErrorRef.get() ?: "Stream disconnected")

                val ptsUs = frame * frameDurationUs
                val targetNs = streamStartNs + ptsUs * 1000L
                val sleepMs = (targetNs - System.nanoTime()) / 1_000_000L
                if (sleepMs > 2L) {
                    Thread.sleep(sleepMs)
                }

                val canvas: Canvas = inputSurface.lockHardwareCanvas()
                try {
                    canvas.drawBitmap(bgBitmap, null, dstRect, null)
                    val tSec = frame / fps.toFloat()
                    for (flake in flakes) {
                        flake.y += flake.speedY
                        flake.x += sin((tSec * 2.0f + flake.phase).toDouble()).toFloat() * flake.swayAmp
                        if (flake.y > height + 10f) {
                            flake.y = -10f
                            flake.x = rng.nextFloat() * width
                        }
                        if (flake.x < -10f) flake.x = width + 10f
                        if (flake.x > width + 10f) flake.x = -10f
                        paint.alpha = flake.alpha
                        canvas.drawCircle(flake.x, flake.y, flake.radius, paint)
                    }
                } finally {
                    inputSurface.unlockCanvasAndPost(canvas)
                }

                drainLiveEncoder(ptsUs)

                while (true) {
                    val sampleTime = audioExtractor.sampleTime
                    if (sampleTime < 0 || sampleTime > ptsUs) break
                    audioBuf.clear()
                    val sampleSize = audioExtractor.readSampleData(audioBuf, 0)
                    if (sampleSize < 0) break
                    audioBuf.position(0)
                    audioBuf.limit(sampleSize)
                    audioInfo.set(0, sampleSize, sampleTime, audioExtractor.sampleFlags)
                    rtmpClient.sendAudio(audioBuf, audioInfo)
                    audioExtractor.advance()
                }

                lastStreamedSec = (ptsUs / 1_000_000L).toInt()
                val now = System.currentTimeMillis()
                if (now - lastUi >= 1000L) {
                    lastUi = now
                    val pct = 45 + ((frame * 55) / totalFrames)
                    val br = liveBitrateKbps.get()
                    val bitrateStr = if (br > 0) " • ${br} kbps" else ""
                    emitProgress(
                        pct,
                        "LIVE ${formatLiveDuration(lastStreamedSec)} / ${formatLiveDuration(totalSec)}$bitrateStr",
                        forceNotif = true
                    )
                }
            }
            return totalSec
        } finally {
            bgBitmap.recycle()
            try { encoder.stop() } catch (_: Exception) {}
            try { encoder.release() } catch (_: Exception) {}
            try { inputSurface.release() } catch (_: Exception) {}
            try { audioExtractor.release() } catch (_: Exception) {}
            try { rtmpClient.disconnect() } catch (_: Exception) {}
        }
    }

    private fun runMShortsTask(shortsUrl: String, styleIdx: Int, muteAudio: Boolean) {
        workerExecutor.execute {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VideoDownloader::MShorts")
            wakeLock.acquire(60 * 60 * 1000L)

            val tempDir = File(cacheDir, "mshorts_${System.currentTimeMillis()}")
            tempDir.mkdirs()

            try {
                if (!engineInitialized) {
                    emitProgress(0, "Initializing engine...", forceNotif = true)
                    YoutubeDL.getInstance().init(applicationContext)
                    FFmpeg.getInstance().init(applicationContext)
                    engineInitialized = true
                }

                val dlDir = File(tempDir, "raw").apply { mkdirs() }
                val rawFile = downloadWithYtDlp(shortsUrl, dlDir, "Best Quality (MP4)", "M Shorts")
                if (cancelRequested) throw DownloadCancelledException()

                val outName = "MShorts_${System.currentTimeMillis()}.mp4"
                val outFile = File(tempDir, outName)

                emitProgress(45, "Applying color & hue effect...", forceNotif = true)
                renderMShortsVideo(rawFile, outFile, styleIdx, muteAudio)
                if (cancelRequested) throw DownloadCancelledException()

                emitProgress(99, "Saving to Downloads...", forceNotif = true)
                saveToPublicDownloads(outFile, isAudio = false)
                completeTask("Saved M Shorts: $outName", isError = false, progress = 100)
            } catch (_: DownloadCancelledException) {
                completeTask("M Shorts cancelled.", isError = false, progress = 0)
            } catch (e: Exception) {
                completeTask("Error: ${e.message}", isError = true, progress = 0)
            } finally {
                tempDir.deleteRecursively()
                if (wakeLock.isHeld) wakeLock.release()
            }
        }
    }

    private fun renderMShortsVideo(inputFile: File, outFile: File, styleIdx: Int, muteAudio: Boolean) {
        val videoExtractor = MediaExtractor()
        videoExtractor.setDataSource(inputFile.absolutePath)

        var videoTrackIdx = -1
        var audioTrackIdx = -1
        var inputVideoFormat: MediaFormat? = null
        var inputAudioFormat: MediaFormat? = null

        for (i in 0 until videoExtractor.trackCount) {
            val fmt = videoExtractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
            if (videoTrackIdx == -1 && mime.startsWith("video/")) {
                videoTrackIdx = i
                inputVideoFormat = fmt
            } else if (audioTrackIdx == -1 && mime.startsWith("audio/")) {
                audioTrackIdx = i
                inputAudioFormat = fmt
            }
        }

        if (videoTrackIdx == -1 || inputVideoFormat == null) {
            videoExtractor.release()
            throw IllegalStateException("No video track found")
        }

        val rawW = inputVideoFormat.getInteger(MediaFormat.KEY_WIDTH)
        val rawH = inputVideoFormat.getInteger(MediaFormat.KEY_HEIGHT)
        val outW = (rawW and 1.inv()).coerceAtLeast(2)
        val outH = (rawH and 1.inv()).coerceAtLeast(2)
        val rotation = if (inputVideoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
            inputVideoFormat.getInteger(MediaFormat.KEY_ROTATION)
        } else {
            0
        }
        val durationUs = if (inputVideoFormat.containsKey(MediaFormat.KEY_DURATION)) {
            inputVideoFormat.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(1_000_000L)
        } else {
            30_000_000L
        }
        val videoMime = inputVideoFormat.getString(MediaFormat.KEY_MIME) ?: MediaFormat.MIMETYPE_VIDEO_AVC

        val encFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }

        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val encoderSurface = encoder.createInputSurface()
        encoder.start()

        val eglDisplay: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        EGL14.eglInitialize(eglDisplay, version, 0, version, 1)

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142, 1, // EGL_RECORDABLE_ANDROID
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0)
        val eglContext: EGLContext = EGL14.eglCreateContext(
            eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        val eglSurface: EGLSurface = EGL14.eglCreateWindowSurface(
            eglDisplay, configs[0], encoderSurface, intArrayOf(EGL14.EGL_NONE), 0
        )
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)

        val texIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        val oesTexId = texIds[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR.toFloat())
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR.toFloat())
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val frameSync = Object()
        var frameAvailable = false
        val surfaceTexture = SurfaceTexture(oesTexId)
        surfaceTexture.setOnFrameAvailableListener({
            synchronized(frameSync) {
                frameAvailable = true
                frameSync.notifyAll()
            }
        }, mainHandler)
        val decoderSurface = Surface(surfaceTexture)

        val decoder = MediaCodec.createDecoderByType(videoMime)
        decoder.configure(inputVideoFormat, decoderSurface, null, 0)
        decoder.start()

        val vertexShaderCode = """
            uniform mat4 uSTMatrix;
            attribute vec4 aPosition;
            attribute vec4 aTextureCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uSTMatrix * aTextureCoord).xy;
            }
        """.trimIndent()

        val fragmentShaderCode = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES sTexture;
            uniform float uHueRad;
            uniform float uSat;
            uniform float uContrast;
            uniform float uMirror;
            void main() {
                vec2 uv = vTexCoord;
                if (uMirror > 0.5) { uv.x = 1.0 - uv.x; }
                vec4 c = texture2D(sTexture, uv);
                vec3 rgb = c.rgb;
                float cosA = cos(uHueRad);
                float sinA = sin(uHueRad);
                vec3 k = vec3(0.57735);
                rgb = rgb * cosA + cross(k, rgb) * sinA + k * dot(k, rgb) * (1.0 - cosA);
                float luma = dot(rgb, vec3(0.299, 0.587, 0.114));
                rgb = mix(vec3(luma), rgb, uSat);
                rgb = (rgb - 0.5) * uContrast + 0.5;
                vec2 d = uv - 0.5;
                rgb *= 1.0 - dot(d, d) * 0.30;
                gl_FragColor = vec4(clamp(rgb, 0.0, 1.0), 1.0);
            }
        """.trimIndent()

        fun compileShader(type: Int, code: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, code)
            GLES20.glCompileShader(s)
            return s
        }

        val program = GLES20.glCreateProgram()
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexShaderCode)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentShaderCode)
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        GLES20.glUseProgram(program)

        val aPos = GLES20.glGetAttribLocation(program, "aPosition")
        val aTex = GLES20.glGetAttribLocation(program, "aTextureCoord")
        val uST = GLES20.glGetUniformLocation(program, "uSTMatrix")
        val uHue = GLES20.glGetUniformLocation(program, "uHueRad")
        val uSat = GLES20.glGetUniformLocation(program, "uSat")
        val uCon = GLES20.glGetUniformLocation(program, "uContrast")
        val uMir = GLES20.glGetUniformLocation(program, "uMirror")

        // Style presets: 0=Hue Shift+Vibrant, 1=Cool Tone, 2=Warm Tone, 3=Mirror+Hue Shift
        val hueRad = when (styleIdx) {
            1 -> -0.45f
            2 -> 0.45f
            3 -> 0.85f
            else -> 0.65f
        }
        val satVal = when (styleIdx) {
            1 -> 1.18f
            2 -> 1.25f
            else -> 1.30f
        }
        val conVal = 1.08f
        val mirVal = if (styleIdx == 3) 1.0f else 0.0f

        val quadVerts = floatArrayOf(
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f
        )
        val vbo = ByteBuffer.allocateDirect(quadVerts.size * 4)
            .order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(quadVerts)
                position(0)
            }
        val stMatrix = FloatArray(16)

        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        if (rotation != 0) muxer.setOrientationHint(rotation)

        var muxerVideoTrack = -1
        var muxerAudioTrack = -1
        var muxerStarted = false
        val encInfo = MediaCodec.BufferInfo()
        val decInfo = MediaCodec.BufferInfo()

        fun drainEncoder(endOfStream: Boolean) {
            if (endOfStream) encoder.signalEndOfInputStream()
            while (true) {
                val outIdx = encoder.dequeueOutputBuffer(encInfo, if (endOfStream) 10_000L else 0L)
                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!endOfStream) break
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!muxerStarted) {
                            muxerVideoTrack = muxer.addTrack(encoder.outputFormat)
                            if (!muteAudio && inputAudioFormat != null) {
                                muxerAudioTrack = muxer.addTrack(inputAudioFormat)
                            }
                            muxer.start()
                            muxerStarted = true
                        }
                    }
                    outIdx >= 0 -> {
                        val buf = encoder.getOutputBuffer(outIdx)
                        if (buf != null && encInfo.size > 0 &&
                            (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxerStarted
                        ) {
                            buf.position(encInfo.offset)
                            buf.limit(encInfo.offset + encInfo.size)
                            muxer.writeSampleData(muxerVideoTrack, buf, encInfo)
                        }
                        encoder.releaseOutputBuffer(outIdx, false)
                        if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }
        }

        videoExtractor.selectTrack(videoTrackIdx)
        var inputDone = false
        var outputDone = false
        var lastUi = 0L

        try {
            while (!outputDone) {
                if (cancelRequested) throw DownloadCancelledException()

                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(5_000L)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)!!
                        val sampleSize = videoExtractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, sampleSize, videoExtractor.sampleTime, 0)
                            videoExtractor.advance()
                        }
                    }
                }

                val outIdx = decoder.dequeueOutputBuffer(decInfo, 5_000L)
                if (outIdx >= 0) {
                    val doRender = decInfo.size != 0
                    decoder.releaseOutputBuffer(outIdx, doRender)
                    if (doRender) {
                        synchronized(frameSync) {
                            while (!frameAvailable) {
                                frameSync.wait(500)
                                if (!frameAvailable) break
                            }
                            frameAvailable = false
                        }
                        surfaceTexture.updateTexImage()
                        surfaceTexture.getTransformMatrix(stMatrix)

                        GLES20.glViewport(0, 0, outW, outH)
                        GLES20.glUseProgram(program)
                        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)

                        vbo.position(0)
                        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, vbo)
                        GLES20.glEnableVertexAttribArray(aPos)
                        vbo.position(2)
                        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, vbo)
                        GLES20.glEnableVertexAttribArray(aTex)

                        GLES20.glUniformMatrix4fv(uST, 1, false, stMatrix, 0)
                        GLES20.glUniform1f(uHue, hueRad)
                        GLES20.glUniform1f(uSat, satVal)
                        GLES20.glUniform1f(uCon, conVal)
                        GLES20.glUniform1f(uMir, mirVal)

                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, decInfo.presentationTimeUs * 1000L)
                        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
                        drainEncoder(false)

                        val now = System.currentTimeMillis()
                        if (now - lastUi >= 200) {
                            lastUi = now
                            val pct = 45 + ((decInfo.presentationTimeUs * 50) / durationUs).toInt().coerceIn(0, 50)
                            emitProgress(pct, "Applying color & hue effect — $pct%")
                        }
                    }
                    if ((decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true
                        drainEncoder(true)
                    }
                }
            }

            if (!muteAudio && muxerStarted && muxerAudioTrack >= 0 && audioTrackIdx >= 0) {
                emitProgress(96, "Copying original audio...", forceNotif = true)
                videoExtractor.unselectTrack(videoTrackIdx)
                videoExtractor.selectTrack(audioTrackIdx)
                videoExtractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                val audioBuf = ByteBuffer.allocateDirect(256 * 1024)
                val audioInfo = MediaCodec.BufferInfo()
                while (true) {
                    if (cancelRequested) throw DownloadCancelledException()
                    val sampleSize = videoExtractor.readSampleData(audioBuf, 0)
                    if (sampleSize < 0) break
                    audioInfo.offset = 0
                    audioInfo.size = sampleSize
                    audioInfo.presentationTimeUs = videoExtractor.sampleTime
                    audioInfo.flags = videoExtractor.sampleFlags
                    muxer.writeSampleData(muxerAudioTrack, audioBuf, audioInfo)
                    videoExtractor.advance()
                }
            }
        } finally {
            try { decoder.stop() } catch (_: Exception) {}
            try { decoder.release() } catch (_: Exception) {}
            try { decoderSurface.release() } catch (_: Exception) {}
            try { surfaceTexture.release() } catch (_: Exception) {}
            try { encoder.stop() } catch (_: Exception) {}
            try { encoder.release() } catch (_: Exception) {}
            try { encoderSurface.release() } catch (_: Exception) {}
            try { videoExtractor.release() } catch (_: Exception) {}
            try {
                if (muxerStarted) muxer.stop()
            } catch (_: Exception) {}
            try { muxer.release() } catch (_: Exception) {}
            try {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(eglDisplay, eglSurface)
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            } catch (_: Exception) {}
        }
    }

}
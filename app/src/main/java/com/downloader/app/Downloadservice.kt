package com.downloader.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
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
        const val ACTION_CANCEL = "com.downloader.app.ACTION_CANCEL"
        const val EXTRA_INPUT = "extra_input"
        const val EXTRA_QUALITY = "extra_quality"
        const val EXTRA_NEXT30 = "extra_next30"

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
            if (isTikTokProfile) return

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

                    when {
                        isTikTokProfile -> downloadTikTokProfile(singleUrl, tempDir, isAudio)
                        isTikTok && next30 -> downloadTikTokNext30(singleUrl, tempDir, isAudio)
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

        try {
            while (hasMore) {
                if (cancelRequested) throw DownloadCancelledException()
                emitProgress(0, "Loading @$username (Batch $batchNum)...", forceNotif = true)

                val apiUrl1 = "https://www.tikwm.com/api/user/posts?unique_id=${URLEncoder.encode(username, "UTF-8")}&count=30&cursor=$cursor"
                val apiUrl2 = "https://www.tikwm.com/api/user/posts?unique_id=${URLEncoder.encode("@$username", "UTF-8")}&count=30&cursor=$cursor"
                val json = try {
                    JSONObject(httpGetText(apiUrl1))
                } catch (_: Exception) {
                    JSONObject(httpGetText(apiUrl2))
                }
                if (json.optInt("code", -1) != 0) {
                    throw IllegalStateException(json.optString("msg", "Failed to load profile"))
                }

                val data = json.getJSONObject("data")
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
        } catch (_: Exception) {
            if (totalDownloaded > 0) {
                completeTask("Profile @$username: Saved $totalDownloaded videos!", isError = false, progress = 100)
                return
            }
            downloadTikTokProfileWithYtDlp(profileUrl, username, tempDir, isAudio)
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
            val listJson = JSONObject(httpGetText(listApi))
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
            if (hasMore && collected.size < 30) Thread.sleep(150)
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
            listOf("")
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

                if (client.isNotEmpty()) {
                    request.addOption("--extractor-args", "youtube:player_client=$client")
                }

                when (selectedQuality) {
                    "Fastest (Auto HD)" -> {
                        request.addOption("-f", "22/18/best[ext=mp4]/best")
                    }
                    "Audio Only (MP3)" -> {
                        request.addOption("-x")
                        request.addOption("--audio-format", "mp3")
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
                            "bestvideo[ext=mp4]+bestaudio[ext=m4a]/best[ext=mp4]/best"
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
        throw lastError ?: IllegalStateException("No output file produced")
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
            val mimeType = if (isAudio) "audio/mpeg" else "video/mp4"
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
}
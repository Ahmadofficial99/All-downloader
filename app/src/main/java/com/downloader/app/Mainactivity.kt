package com.downloader.app

import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class MainActivity : AppCompatActivity() {

    private class DownloadCancelledException : Exception("Download cancelled by user")

    private lateinit var urlInput: EditText
    private lateinit var pasteButton: Button
    private lateinit var qualitySpinner: Spinner
    private lateinit var next30Check: CheckBox
    private lateinit var downloadButton: Button
    private lateinit var loginButton: Button
    private lateinit var cancelButton: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var statusText: TextView

    private val executor = Executors.newSingleThreadExecutor()
    private val updateExecutor = Executors.newSingleThreadExecutor()
    private val chunkPool = Executors.newFixedThreadPool(4)
    private var engineReady = false
    private var isDownloading = false

    @Volatile
    private var cancelRequested = false

    private val qualities = listOf(
        "Best Quality (MP4)",
        "1080p Full HD",
        "720p HD",
        "480p",
        "Audio Only (MP3)"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        urlInput = findViewById(R.id.urlInput)
        pasteButton = findViewById(R.id.pasteButton)
        qualitySpinner = findViewById(R.id.qualitySpinner)
        next30Check = findViewById(R.id.next30Check)
        downloadButton = findViewById(R.id.downloadButton)
        loginButton = findViewById(R.id.loginButton)
        cancelButton = findViewById(R.id.cancelButton)
        progressBar = findViewById(R.id.progressBar)
        statusText = findViewById(R.id.statusText)

        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, qualities)
        qualitySpinner.adapter = adapter

        handleShareIntent(intent)
        initEngine()

        pasteButton.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = clipboard.primaryClip?.getItemAt(0)?.text?.toString()?.trim()
            if (!clipText.isNullOrEmpty()) {
                urlInput.setText(clipText)
            } else {
                Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            }
        }

        downloadButton.setOnClickListener {
            startDownload()
        }

        loginButton.setOnClickListener {
            openInAppBrowser()
        }

        cancelButton.setOnClickListener {
            cancelRequested = true
            cancelButton.isEnabled = false
            statusText.text = "Cancelling download..."
            updateExecutor.execute {
                try {
                    YoutubeDL.getInstance().destroyProcessById("dl_job")
                } catch (_: Exception) {}
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()
            if (!sharedText.isNullOrEmpty()) {
                urlInput.setText(sharedText)
            }
        }
    }

    private fun initEngine() {
        downloadButton.isEnabled = false
        executor.execute {
            try {
                YoutubeDL.getInstance().init(this)
                FFmpeg.getInstance().init(this)
                engineReady = true
                runOnUiThread {
                    downloadButton.isEnabled = true
                    statusText.text = "Ready (Turbo Mode). Paste link(s) or a TikTok @profile."
                }
                // Update yt-dlp silently in background at most once per 24h so startup is instant
                val prefs = getSharedPreferences("dl_prefs", MODE_PRIVATE)
                val lastUpdate = prefs.getLong("last_ytdlp_update", 0L)
                if (System.currentTimeMillis() - lastUpdate > 24 * 60 * 60 * 1000L) {
                    updateExecutor.execute {
                        try {
                            YoutubeDL.getInstance().updateYoutubeDL(this, YoutubeDL.UpdateChannel.NIGHTLY)
                            prefs.edit().putLong("last_ytdlp_update", System.currentTimeMillis()).apply()
                        } catch (_: Exception) {}
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    statusText.text = "Engine init failed: ${e.message}"
                }
            }
        }
    }

    private fun startDownload() {
        if (!engineReady || isDownloading) return

        val rawInput = urlInput.text.toString().trim()
        if (rawInput.isEmpty()) {
            Toast.makeText(this, "Please enter a video URL", Toast.LENGTH_SHORT).show()
            return
        }

        val lines = rawInput.lines().map { it.trim() }.filter { it.isNotBlank() }
        val selectedQuality = qualitySpinner.selectedItem.toString()
        val isAudio = selectedQuality == "Audio Only (MP3)"
        val next30 = next30Check.isChecked

        cancelRequested = false
        isDownloading = true
        downloadButton.isEnabled = false
        downloadButton.text = "Downloading..."
        cancelButton.visibility = View.VISIBLE
        cancelButton.isEnabled = true
        progressBar.progress = 0
        statusText.text = "Starting..."

        executor.execute {
            val tempDir = File(cacheDir, "dl_${System.currentTimeMillis()}")
            tempDir.mkdirs()

            try {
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
                            finishSuccess("Saved: ${file.name}")
                        }
                    }
                }
            } catch (_: DownloadCancelledException) {
                runOnUiThread {
                    resetUi()
                    progressBar.progress = 0
                    statusText.text = "Download cancelled."
                }
            } catch (e: Exception) {
                runOnUiThread {
                    resetUi()
                    progressBar.progress = 0
                    statusText.text = "Error: ${e.message}"
                }
            } finally {
                tempDir.deleteRecursively()
            }
        }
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
            runOnUiThread {
                progressBar.progress = 0
                statusText.text = "$label — Fetching..."
            }
            val file = downloadSingleItem(link, tempDir, selectedQuality, isAudio, label)
            saveToPublicDownloads(file, isAudio)
            tempDir.listFiles()?.forEach { it.delete() }
            successCount++
        }
        finishSuccess("Completed $successCount / ${links.size} videos!")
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

        while (hasMore) {
            if (cancelRequested) throw DownloadCancelledException()
            runOnUiThread { statusText.text = "Loading @$username (Batch $batchNum)..." }

            val apiUrl = "https://www.tikwm.com/api/user/posts?unique_id=${URLEncoder.encode(username, "UTF-8")}&count=30&cursor=$cursor"
            val json = JSONObject(httpGetText(apiUrl))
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
                runOnUiThread {
                    progressBar.progress = 0
                    statusText.text = label
                }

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
            if (hasMore) Thread.sleep(200)
        }

        finishSuccess("Profile @$username: Saved $totalDownloaded new videos!")
    }

    private fun downloadTikTokNext30(videoUrl: String, tempDir: File, isAudio: Boolean) {
        runOnUiThread { statusText.text = "Finding video position on creator profile..." }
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
            runOnUiThread { statusText.text = "Scanning @$username (page $pagesScanned)..." }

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
            finishSuccess("Saved: ${file.name}")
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
            runOnUiThread {
                progressBar.progress = 0
                statusText.text = "$label — Downloading..."
            }

            val ext = if (isAudio) "mp3" else "mp4"
            val outFile = File(tempDir, "tiktok_${username}_${vidId}.$ext")
            downloadDirectFile(mediaUrl, outFile, label)
            saveToPublicDownloads(outFile, isAudio)
            outFile.delete()
            markDownloaded(vidId)
            savedCount++
        }

        finishSuccess("Saved $savedCount / ${collected.size} videos from @$username!")
    }

    private fun downloadSingleItem(
        url: String,
        tempDir: File,
        selectedQuality: String,
        isAudio: Boolean,
        label: String
    ): File {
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
        runOnUiThread { statusText.text = "$label — Fetching TikTok (No Watermark)..." }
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
        runOnUiThread { statusText.text = "$label — Trying Instagram fallback..." }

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
            listOf("android_vr,tv", "web_safari,mweb", "ios")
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
                // Turbo speed flags: 8 parallel fragment connections + 10MB chunks + 64KB buffer
                request.addOption("--concurrent-fragments", "8")
                request.addOption("--http-chunk-size", "10M")
                request.addOption("--buffer-size", "64K")
                request.addOption("--retries", "3")
                request.addOption("--fragment-retries", "3")
                request.addOption("--socket-timeout", "15")
                request.addOption("--no-part")
                request.addOption(
                    "--user-agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
                )

                if (cookiesFile.exists() && cookiesFile.length() > 0) {
                    request.addOption("--cookies", cookiesFile.absolutePath)
                }

                if (client.isNotEmpty()) {
                    request.addOption("--extractor-args", "youtube:player_client=$client")
                }

                when (selectedQuality) {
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

                var lastUiUpdate = 0L
                YoutubeDL.getInstance().execute(request, "dl_job") { progress, etaInSeconds, _ ->
                    val now = System.currentTimeMillis()
                    if (now - lastUiUpdate >= 150 || progress >= 99f) {
                        lastUiUpdate = now
                        runOnUiThread {
                            val pct = progress.toInt().coerceIn(0, 100)
                            progressBar.progress = pct
                            statusText.text = "$label — $pct% (ETA ${etaInSeconds}s)"
                        }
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

    private fun openInAppBrowser() {
        val heightPx = (resources.displayMetrics.heightPixels * 0.62).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 12, 16, 0)
        }

        val navRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val urlBar = EditText(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setText("https://www.google.com")
            hint = "Enter any website URL..."
            isSingleLine = true
            textSize = 14f
        }

        val goBtn = Button(this).apply {
            text = "Go"
        }

        navRow.addView(urlBar)
        navRow.addView(goBtn)
        container.addView(navRow)

        val webView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, heightPx)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.userAgentString =
                "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
            isFocusable = true
            isFocusableInTouchMode = true
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (!url.isNullOrBlank()) {
                        urlBar.setText(url)
                    }
                }
            }
            loadUrl("https://www.google.com")
        }
        container.addView(webView)

        goBtn.setOnClickListener {
            var target = urlBar.text.toString().trim()
            if (target.isNotEmpty()) {
                if (!target.startsWith("http://") && !target.startsWith("https://")) {
                    target = if (target.contains(".")) "https://$target"
                    else "https://www.google.com/search?q=${URLEncoder.encode(target, "UTF-8")}"
                }
                webView.loadUrl(target)
            }
        }

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        val dialog = AlertDialog.Builder(this)
            .setTitle("Browser & Login")
            .setView(container)
            .setPositiveButton("Save Cookies") { _, _ ->
                CookieManager.getInstance().flush()
                val currentUrl = webView.url ?: urlBar.text.toString().trim()
                val host = Uri.parse(currentUrl).host?.removePrefix("www.")?.removePrefix("m.") ?: ""
                val cookieDomain = if (host.isNotBlank()) ".$host" else ""
                val raw = CookieManager.getInstance().getCookie(currentUrl).orEmpty()

                if (raw.isNotBlank() && cookieDomain.isNotBlank()) {
                    val file = File(filesDir, "cookies.txt")
                    val existing = if (file.exists()) {
                        file.readLines().filter { !it.startsWith(cookieDomain) }
                    } else {
                        listOf("# Netscape HTTP Cookie File")
                    }
                    val cookieMap = linkedMapOf<String, String>()
                    raw.split(";").forEach { part ->
                        val kv = part.trim().split("=", limit = 2)
                        if (kv.size == 2) {
                            cookieMap[kv[0].trim()] = kv[1].trim()
                        }
                    }
                    val newLines = cookieMap.map { (k, v) ->
                        "$cookieDomain\tTRUE\t/\tTRUE\t253402300799\t$k\t$v"
                    }
                    file.writeText((existing + newLines).joinToString("\n") + "\n")
                    Toast.makeText(this, "Cookies saved for $host!", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "No cookies found on this page.", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("Clear All") { _, _ ->
                CookieManager.getInstance().removeAllCookies(null)
                File(filesDir, "cookies.txt").delete()
                Toast.makeText(this, "All saved logins cleared", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .create()

        dialog.show()
        dialog.window?.clearFlags(
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        )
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

    private fun finishSuccess(msg: String) {
        runOnUiThread {
            resetUi()
            progressBar.progress = 100
            statusText.text = msg
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun resetUi() {
        isDownloading = false
        cancelRequested = false
        downloadButton.isEnabled = true
        downloadButton.text = "Download Video"
        cancelButton.visibility = View.GONE
        cancelButton.isEnabled = true
    }

    private fun httpGetText(urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10000
            readTimeout = 15000
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
            )
        }
        conn.inputStream.bufferedReader().use { return it.readText() }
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
        return if (mb >= 1.0) String.format("%.1f MB/s", mb) else String.format("%.0f KB/s", bytesPerSec / 1024.0)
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
                runOnUiThread {
                    progressBar.progress = pct
                    statusText.text = "$label — $pct% ($speed)"
                }
            }
        }

        // Use 4-thread parallel range download when server supports 206 Partial Content and file > 1.5 MB
        if (code == HttpURLConnection.HTTP_PARTIAL && total > 1_500_000L) {
            val threadCount = 4
            val chunkSize = total / threadCount
            val firstEnd = chunkSize - 1
            val errorRef = AtomicReference<Throwable?>(null)
            val latch = CountDownLatch(threadCount - 1)

            // Launch threads 1..3 for remaining byte ranges
            for (t in 1 until threadCount) {
                val rangeStart = t * chunkSize
                val rangeEnd = if (t == threadCount - 1) total - 1 else (t + 1) * chunkSize - 1
                chunkPool.execute {
                    try {
                        val partConn = openDirectConnection(fileUrl, "bytes=$rangeStart-$rangeEnd")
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
                        latch.countDown()
                    }
                }
            }

            // Thread 0 reads [0..firstEnd] from the already-opened connection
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
            // Fast 64KB buffered single-stream fallback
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
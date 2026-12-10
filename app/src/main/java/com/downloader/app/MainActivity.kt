package com.downloader.app

import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var urlInput: EditText
    private lateinit var pasteButton: Button
    private lateinit var qualitySpinner: Spinner
    private lateinit var downloadButton: Button
    private lateinit var loginButton: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var statusText: TextView

    private val executor = Executors.newSingleThreadExecutor()
    private var engineReady = false
    private var isDownloading = false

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
        downloadButton = findViewById(R.id.downloadButton)
        loginButton = findViewById(R.id.loginButton)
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
            showLoginChooser()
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
                runOnUiThread { statusText.text = "Updating engine..." }
                try {
                    YoutubeDL.getInstance().updateYoutubeDL(this, YoutubeDL.UpdateChannel.NIGHTLY)
                } catch (_: Exception) {}
                engineReady = true
                runOnUiThread {
                    downloadButton.isEnabled = true
                    statusText.text = "Ready. Paste a link or share from any app."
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

        val url = urlInput.text.toString().trim()
        if (url.isEmpty()) {
            Toast.makeText(this, "Please enter a video URL", Toast.LENGTH_SHORT).show()
            return
        }

        val selectedQuality = qualitySpinner.selectedItem.toString()
        val isAudio = selectedQuality == "Audio Only (MP3)"
        isDownloading = true
        downloadButton.isEnabled = false
        downloadButton.text = "Downloading..."
        progressBar.progress = 0
        statusText.text = "Fetching video info..."

        executor.execute {
            val tempDir = File(cacheDir, "dl_${System.currentTimeMillis()}")
            tempDir.mkdirs()

            try {
                var downloadedFile: File? = null

                if (url.contains("tiktok.com", ignoreCase = true)) {
                    downloadedFile = try {
                        downloadTikTokViaApi(url, tempDir, isAudio)
                    } catch (_: Exception) {
                        null
                    }
                }

                if (downloadedFile == null) {
                    downloadedFile = try {
                        downloadWithYtDlp(url, tempDir, selectedQuality)
                    } catch (ytErr: Exception) {
                        if (url.contains("instagram.com", ignoreCase = true) && !isAudio) {
                            downloadInstagramEmbedFallback(url, tempDir) ?: throw ytErr
                        } else {
                            throw ytErr
                        }
                    }
                }

                saveToPublicDownloads(downloadedFile, isAudio)

                runOnUiThread {
                    isDownloading = false
                    downloadButton.isEnabled = true
                    downloadButton.text = "Download Video"
                    progressBar.progress = 100
                    statusText.text = "Saved to Downloads/VideoDownloader: ${downloadedFile.name}"
                    Toast.makeText(this, "Download Complete!", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    isDownloading = false
                    downloadButton.isEnabled = true
                    downloadButton.text = "Download Video"
                    progressBar.progress = 0
                    statusText.text = "Error: ${e.message}"
                }
            } finally {
                tempDir.deleteRecursively()
            }
        }
    }

    private fun downloadTikTokViaApi(url: String, tempDir: File, isAudio: Boolean): File? {
        runOnUiThread { statusText.text = "Fetching TikTok (No Watermark)..." }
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
        downloadDirectFile(mediaUrl, outFile)
        return outFile
    }

    private fun downloadInstagramEmbedFallback(url: String, tempDir: File): File? {
        val match = Regex("/(?:reel|p|tv)/([A-Za-z0-9_-]+)").find(url) ?: return null
        val code = match.groupValues[1]
        runOnUiThread { statusText.text = "Trying Instagram fallback..." }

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
        downloadDirectFile(rawUrl, outFile)
        return outFile
    }

    private fun downloadWithYtDlp(url: String, tempDir: File, selectedQuality: String): File {
        val isYouTube = url.contains("youtube.com", true) || url.contains("youtu.be", true)
        val strategies = if (isYouTube) {
            listOf("android_vr,tv", "web_safari,mweb", "ios")
        } else {
            listOf("")
        }

        val cookiesFile = File(filesDir, "cookies.txt")
        var lastError: Exception? = null

        for ((idx, client) in strategies.withIndex()) {
            tempDir.listFiles()?.forEach { it.delete() }
            try {
                val request = YoutubeDLRequest(url)
                request.addOption("-o", "${tempDir.absolutePath}/%(title).60s_%(id)s.%(ext)s")
                request.addOption("--no-playlist")
                request.addOption("--geo-bypass")
                request.addOption("--no-check-certificates")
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

                YoutubeDL.getInstance().execute(request) { progress, etaInSeconds, _ ->
                    runOnUiThread {
                        val pct = progress.toInt().coerceIn(0, 100)
                        progressBar.progress = pct
                        statusText.text = "Downloading: $pct% (ETA ${etaInSeconds}s)"
                    }
                }

                val file = tempDir.listFiles()?.firstOrNull { it.isFile }
                if (file != null) return file
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("No output file produced")
    }

    private fun showLoginChooser() {
        val sites = arrayOf("Instagram", "TikTok", "YouTube", "Facebook", "X (Twitter)", "Clear Saved Logins")
        val urls = arrayOf(
            "https://www.instagram.com/accounts/login/",
            "https://www.tiktok.com/login",
            "https://accounts.google.com/",
            "https://m.facebook.com/login/",
            "https://x.com/i/flow/login"
        )
        val domains = arrayOf(".instagram.com", ".tiktok.com", ".youtube.com", ".facebook.com", ".x.com")

        AlertDialog.Builder(this)
            .setTitle("Select Platform to Login")
            .setItems(sites) { _, which ->
                if (which == 5) {
                    CookieManager.getInstance().removeAllCookies(null)
                    File(filesDir, "cookies.txt").delete()
                    Toast.makeText(this, "Saved logins cleared", Toast.LENGTH_SHORT).show()
                } else {
                    openLoginWebView(sites[which], urls[which], domains[which])
                }
            }
            .show()
    }

    private fun openLoginWebView(title: String, loginUrl: String, cookieDomain: String) {
        val webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = WebViewClient()
            loadUrl(loginUrl)
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        AlertDialog.Builder(this)
            .setTitle("Login to $title")
            .setView(webView)
            .setPositiveButton("Save & Close") { _, _ ->
                CookieManager.getInstance().flush()
                val raw = CookieManager.getInstance().getCookie(loginUrl).orEmpty()
                if (raw.isNotBlank()) {
                    val file = File(filesDir, "cookies.txt")
                    val existing = if (file.exists()) {
                        file.readLines().filter { !it.startsWith(cookieDomain) }
                    } else {
                        listOf("# Netscape HTTP Cookie File")
                    }
                    val newLines = raw.split(";").mapNotNull { part ->
                        val kv = part.trim().split("=", limit = 2)
                        if (kv.size == 2) {
                            "$cookieDomain\tTRUE\t/\tTRUE\t253402300799\t${kv[0].trim()}\t${kv[1].trim()}"
                        } else {
                            null
                        }
                    }
                    file.writeText((existing + newLines).joinToString("\n") + "\n")
                    Toast.makeText(this, "$title login saved!", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun httpGetText(urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 15000
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
            )
        }
        conn.inputStream.bufferedReader().use { return it.readText() }
    }

    private fun downloadDirectFile(fileUrl: String, outFile: File) {
        val conn = (URL(fileUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 20000
            readTimeout = 30000
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
            )
        }
        val total = conn.contentLengthLong
        var downloaded = 0L
        conn.inputStream.use { input ->
            FileOutputStream(outFile).use { output ->
                val buffer = ByteArray(8192)
                var read: Int
                while (input.read(buffer).also { read = it } != -1) {
                    output.write(buffer, 0, read)
                    downloaded += read
                    if (total > 0) {
                        val pct = ((downloaded * 100) / total).toInt().coerceIn(0, 100)
                        runOnUiThread {
                            progressBar.progress = pct
                            statusText.text = "Downloading: $pct%"
                        }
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
                    input.copyTo(out)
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
ight<=1080]/best")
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

                YoutubeDL.getInstance().execute(request) { progress, etaInSeconds, _ ->
                    runOnUiThread {
                        val pct = progress.toInt().coerceIn(0, 100)
                        progressBar.progress = pct
                        statusText.text = "Downloading: $pct% (ETA ${etaInSeconds}s)"
                    }
                }

                val file = tempDir.listFiles()?.firstOrNull { it.isFile }
                if (file != null) return file
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("No output file produced")
    }

    private fun httpGetText(urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 15000
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
            )
        }
        conn.inputStream.bufferedReader().use { return it.readText() }
    }

    private fun downloadDirectFile(fileUrl: String, outFile: File) {
        val conn = (URL(fileUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 20000
            readTimeout = 30000
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
            )
        }
        val total = conn.contentLengthLong
        var downloaded = 0L
        conn.inputStream.use { input ->
            FileOutputStream(outFile).use { output ->
                val buffer = ByteArray(8192)
                var read: Int
                while (input.read(buffer).also { read = it } != -1) {
                    output.write(buffer, 0, read)
                    downloaded += read
                    if (total > 0) {
                        val pct = ((downloaded * 100) / total).toInt().coerceIn(0, 100)
                        runOnUiThread {
                            progressBar.progress = pct
                            statusText.text = "Downloading: $pct%"
                        }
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
                    input.copyTo(out)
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

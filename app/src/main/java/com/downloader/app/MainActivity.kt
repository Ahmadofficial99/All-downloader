package com.downloader.app

import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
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
import java.io.File
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var urlInput: EditText
    private lateinit var pasteButton: Button
    private lateinit var qualitySpinner: Spinner
    private lateinit var downloadButton: Button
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
        isDownloading = true
        downloadButton.isEnabled = false
        downloadButton.text = "Downloading..."
        progressBar.progress = 0
        statusText.text = "Fetching video info..."

        executor.execute {
            val tempDir = File(cacheDir, "dl_${System.currentTimeMillis()}")
            tempDir.mkdirs()

            try {
                val request = YoutubeDLRequest(url)
                request.addOption("-o", "${tempDir.absolutePath}/%(title).70s.%(ext)s")
                request.addOption("--no-playlist")
request.addOption("--user-agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
request.addOption("--extractor-args", "youtube:player_client=android_vr,tv,web_safari")
request.addOption("--geo-bypass")
request.addOption("--no-check-certificates")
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
                        request.addOption("-f", "bestvideo[ext=mp4]+bestaudio[ext=m4a]/best[ext=mp4]/best")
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

                val downloadedFile = tempDir.listFiles()?.firstOrNull { it.isFile }
                    ?: throw IllegalStateException("No output file produced")

                val isAudio = selectedQuality == "Audio Only (MP3)"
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

package com.downloader.app

import android.Manifest
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity(), DownloadService.Listener {

    private lateinit var menuButton: TextView
    private lateinit var headerTitle: TextView
    private lateinit var headerSubtitle: TextView
    private lateinit var downloaderSection: LinearLayout
    private lateinit var snowSection: LinearLayout
    private lateinit var mShortsSection: LinearLayout
    private lateinit var ytLiveSection: LinearLayout
    private lateinit var tabDownloader: TextView
    private lateinit var tabSnow: TextView
    private lateinit var tabMShorts: TextView
    private lateinit var tabYtLive: TextView

    private lateinit var urlInput: EditText
    private lateinit var pasteButton: Button
    private lateinit var qualitySpinner: Spinner
    private lateinit var next30Check: CheckBox
    private lateinit var downloadButton: Button
    private lateinit var loginButton: Button

    private lateinit var snowUrlInput: EditText
    private lateinit var snowPasteButton: Button
    private lateinit var pickImageButton: Button
    private lateinit var imageStatusText: TextView
    private lateinit var exportSnowButton: Button

    private lateinit var mShortsUrlInput: EditText
    private lateinit var mShortsPasteButton: Button
    private lateinit var mShortsStyleSpinner: Spinner
    private lateinit var mShortsMuteCheck: CheckBox
    private lateinit var exportMShortsButton: Button

    private lateinit var ytLiveKeyInput: EditText
    private lateinit var ytLiveUrlInput: EditText
    private lateinit var ytLivePasteButton: Button
    private lateinit var ytLivePickAudioButton: Button
    private lateinit var ytLiveAudioStatusText: TextView
    private lateinit var ytLivePickImageButton: Button
    private lateinit var ytLiveImageStatusText: TextView
    private lateinit var startYtLiveButton: Button

    private lateinit var cancelButton: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var statusText: TextView

    private val initExecutor = Executors.newSingleThreadExecutor()
    private val updateExecutor = Executors.newSingleThreadExecutor()
    private var engineReady = false
    private var currentMode = 0 // 0=Downloader, 1=SnowMaker, 2=MShorts
    private val mShortsStyles = listOf(
        "Hue Shift + Vibrant",
        "Cool Blue Tone",
        "Warm Golden Tone",
        "Mirror + Color Shift"
    )
    private var selectedSnowImagePath: String? = null
    private var selectedYtLiveImagePath: String? = null
    private var selectedYtLiveAudioPath: String? = null
    private var lastAutoDetectedClip: String? = null

    private val qualities = listOf(
        "Fastest (Auto HD)",
        "Best Quality (MP4)",
        "1080p Full HD",
        "720p HD",
        "480p",
        "Audio Only (MP3)"
    )

    private val knownCookieDomains = listOf(
        "google.com",
        "youtube.com",
        "tiktok.com",
        "instagram.com",
        "facebook.com",
        "x.com",
        "twitter.com",
        "pinterest.com"
    )

    private val exportCookiesLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) {
            try {
                val srcFile = File(filesDir, "cookies.txt")
                contentResolver.openOutputStream(uri)?.use { out ->
                    srcFile.inputStream().use { inp -> inp.copyTo(out) }
                }
                Toast.makeText(this, "All cookies exported!", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Export failed: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val importCookiesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                val text = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (text.isNotBlank()) {
                    File(filesDir, "cookies.txt").writeText(text)
                    val count = restoreCookiesIntoWebView(text)
                    Toast.makeText(this, "Restored $count cookies into browser & engine!", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this, "Selected file is empty.", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Toast.makeText(this, "Import failed: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val pickImageLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                val dest = File(cacheDir, "snow_thumb.jpg")
                contentResolver.openInputStream(uri)?.use { inp ->
                    FileOutputStream(dest).use { out -> inp.copyTo(out, 65536) }
                }
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(dest.absolutePath, opts)
                if (opts.outWidth > 0 && opts.outHeight > 0) {
                    selectedSnowImagePath = dest.absolutePath
                    imageStatusText.text = "Image ready (${opts.outWidth}x${opts.outHeight}) — will export 720p"
                    pickImageButton.text = "Change Thumbnail Image"
                } else {
                    Toast.makeText(this, "Could not read selected image.", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Toast.makeText(this, "Image error: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val pickYtLiveImageLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                val dest = File(cacheDir, "yt_live_thumb.jpg")
                contentResolver.openInputStream(uri)?.use { inp ->
                    FileOutputStream(dest).use { out -> inp.copyTo(out, 65536) }
                }
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(dest.absolutePath, opts)
                if (opts.outWidth > 0 && opts.outHeight > 0) {
                    selectedYtLiveImagePath = dest.absolutePath
                    ytLiveImageStatusText.text = "Thumbnail ready (${opts.outWidth}x${opts.outHeight}) — 720p Live"
                    ytLivePickImageButton.text = "Change Thumbnail Image"
                } else {
                    Toast.makeText(this, "Could not read selected image.", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Toast.makeText(this, "Image error: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val pickYtLiveAudioLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                val dest = File(cacheDir, "yt_live_local_audio.dat")
                contentResolver.openInputStream(uri)?.use { inp ->
                    FileOutputStream(dest).use { out -> inp.copyTo(out, 65536) }
                }
                if (dest.length() > 0L) {
                    selectedYtLiveAudioPath = dest.absolutePath
                    val sizeMb = String.format("%.1f MB", dest.length() / (1024.0 * 1024.0))
                    ytLiveAudioStatusText.text = "Local audio ready ($sizeMb)"
                    ytLivePickAudioButton.text = "Change Local Audio"
                    ytLiveUrlInput.setText("")
                } else {
                    Toast.makeText(this, "Selected audio file is empty.", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Toast.makeText(this, "Audio error: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.statusBarColor = Color.parseColor("#080D1A")

        menuButton = findViewById(R.id.menuButton)
        headerTitle = findViewById(R.id.headerTitle)
        headerSubtitle = findViewById(R.id.headerSubtitle)
        downloaderSection = findViewById(R.id.downloaderSection)
        snowSection = findViewById(R.id.snowSection)
        mShortsSection = findViewById(R.id.mShortsSection)
        ytLiveSection = findViewById(R.id.ytLiveSection)
        tabDownloader = findViewById(R.id.tabDownloader)
        tabSnow = findViewById(R.id.tabSnow)
        tabMShorts = findViewById(R.id.tabMShorts)
        tabYtLive = findViewById(R.id.tabYtLive)

        urlInput = findViewById(R.id.urlInput)
        pasteButton = findViewById(R.id.pasteButton)
        qualitySpinner = findViewById(R.id.qualitySpinner)
        next30Check = findViewById(R.id.next30Check)
        downloadButton = findViewById(R.id.downloadButton)
        loginButton = findViewById(R.id.loginButton)

        snowUrlInput = findViewById(R.id.snowUrlInput)
        snowPasteButton = findViewById(R.id.snowPasteButton)
        pickImageButton = findViewById(R.id.pickImageButton)
        imageStatusText = findViewById(R.id.imageStatusText)
        exportSnowButton = findViewById(R.id.exportSnowButton)

        mShortsUrlInput = findViewById(R.id.mShortsUrlInput)
        mShortsPasteButton = findViewById(R.id.mShortsPasteButton)
        mShortsStyleSpinner = findViewById(R.id.mShortsStyleSpinner)
        mShortsMuteCheck = findViewById(R.id.mShortsMuteCheck)
        exportMShortsButton = findViewById(R.id.exportMShortsButton)

        ytLiveKeyInput = findViewById(R.id.ytLiveKeyInput)
        ytLiveUrlInput = findViewById(R.id.ytLiveUrlInput)
        ytLivePasteButton = findViewById(R.id.ytLivePasteButton)
        ytLivePickAudioButton = findViewById(R.id.ytLivePickAudioButton)
        ytLiveAudioStatusText = findViewById(R.id.ytLiveAudioStatusText)
        ytLivePickImageButton = findViewById(R.id.ytLivePickImageButton)
        ytLiveImageStatusText = findViewById(R.id.ytLiveImageStatusText)
        startYtLiveButton = findViewById(R.id.startYtLiveButton)

        val savedKey = getSharedPreferences("dl_prefs", MODE_PRIVATE).getString("yt_live_stream_key", "")
        if (!savedKey.isNullOrBlank()) {
            ytLiveKeyInput.setText(savedKey)
        }

        cancelButton = findViewById(R.id.cancelButton)
        progressBar = findViewById(R.id.progressBar)
        statusText = findViewById(R.id.statusText)

        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, qualities)
        qualitySpinner.adapter = adapter

        val mShortsAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, mShortsStyles)
        mShortsStyleSpinner.adapter = mShortsAdapter

        qualitySpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                triggerPrefetchIfSingleUrl()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        menuButton.setOnClickListener {
            showModeMenu()
        }
        tabDownloader.setOnClickListener { switchMode(0) }
        tabSnow.setOnClickListener { switchMode(1) }
        tabMShorts.setOnClickListener { switchMode(2) }
        tabYtLive.setOnClickListener { switchMode(3) }
        updateTabStyles(0)

        requestNotificationPermissionIfNeeded()
        scheduleUpdateCheckJob()
        handleShareIntent(intent)
        initEngine()
        if (intent?.getBooleanExtra("extra_open_update", false) == true) {
            checkForAppUpdate(silentIfLatest = false)
        } else {
            checkForAppUpdate(silentIfLatest = true)
        }

        pasteButton.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = clipboard.primaryClip?.getItemAt(0)?.text?.toString()?.trim()
            if (!clipText.isNullOrEmpty()) {
                urlInput.setText(clipText)
                lastAutoDetectedClip = clipText
                triggerPrefetchIfSingleUrl()
            } else {
                Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            }
        }

        snowPasteButton.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = clipboard.primaryClip?.getItemAt(0)?.text?.toString()?.trim()
            if (!clipText.isNullOrEmpty()) {
                snowUrlInput.setText(clipText)
                lastAutoDetectedClip = clipText
            } else {
                Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            }
        }

        pickImageButton.setOnClickListener {
            pickImageLauncher.launch(arrayOf("image/*"))
        }

        downloadButton.setOnClickListener {
            startDownload()
        }

        exportSnowButton.setOnClickListener {
            startSnowVideoExport()
        }

        mShortsPasteButton.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = clipboard.primaryClip?.getItemAt(0)?.text?.toString()?.trim()
            if (!clipText.isNullOrEmpty()) {
                mShortsUrlInput.setText(clipText)
                lastAutoDetectedClip = clipText
            } else {
                Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            }
        }

        exportMShortsButton.setOnClickListener {
            startMShortsExport()
        }

        ytLivePasteButton.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = clipboard.primaryClip?.getItemAt(0)?.text?.toString()?.trim()
            if (!clipText.isNullOrEmpty()) {
                ytLiveUrlInput.setText(clipText)
                lastAutoDetectedClip = clipText
            } else {
                Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            }
        }

        ytLivePickAudioButton.setOnClickListener {
            pickYtLiveAudioLauncher.launch(arrayOf("audio/*"))
        }

        ytLivePickImageButton.setOnClickListener {
            pickYtLiveImageLauncher.launch(arrayOf("image/*"))
        }

        startYtLiveButton.setOnClickListener {
            startYtLiveStream()
        }

        loginButton.setOnClickListener {
            openInAppBrowser()
        }

        cancelButton.setOnClickListener {
            cancelButton.isEnabled = false
            statusText.text = "Cancelling..."
            val cancelIntent = Intent(this, DownloadService::class.java).apply {
                action = DownloadService.ACTION_CANCEL
            }
            startService(cancelIntent)
        }
    }

    private fun showModeMenu() {
        val popup = PopupMenu(this, menuButton)
        popup.menu.add(0, 0, 0, "Video Downloader")
        popup.menu.add(0, 1, 1, "Snow Video Maker (720p)")
        popup.menu.add(0, 2, 2, "M Shorts (Color & Hue)")
        popup.menu.add(0, 3, 3, "YT Live (720p Snow Stream)")
        popup.menu.add(0, 4, 4, "Update App (GitHub)")
        popup.setOnMenuItemClickListener { item ->
            if (item.itemId == 4) {
                checkForAppUpdate(silentIfLatest = false)
            } else {
                switchMode(item.itemId)
            }
            true
        }
        popup.show()
    }

    private fun updateTabStyles(mode: Int) {
        val tabs = listOf(tabDownloader, tabSnow, tabMShorts, tabYtLive)
        val activeColors = listOf("#3B82F6", "#10B981", "#8B5CF6", "#DC2626")
        tabs.forEachIndexed { idx, tab ->
            if (idx == mode) {
                tab.backgroundTintList = ColorStateList.valueOf(Color.parseColor(activeColors[idx]))
                tab.setTextColor(Color.WHITE)
            } else {
                tab.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#1F2A44"))
                tab.setTextColor(Color.parseColor("#94A3B8"))
            }
        }
    }

    private fun switchMode(mode: Int) {
        currentMode = mode
        updateTabStyles(mode)
        downloaderSection.visibility = if (mode == 0) View.VISIBLE else View.GONE
        snowSection.visibility = if (mode == 1) View.VISIBLE else View.GONE
        mShortsSection.visibility = if (mode == 2) View.VISIBLE else View.GONE
        ytLiveSection.visibility = if (mode == 3) View.VISIBLE else View.GONE
        val activeView = when (mode) {
            1 -> snowSection
            2 -> mShortsSection
            3 -> ytLiveSection
            else -> downloaderSection
        }
        activeView.alpha = 0f
        activeView.translationY = 18f
        activeView.animate().alpha(1f).translationY(0f).setDuration(180).start()
        when (mode) {
            1 -> {
                headerTitle.text = "Snow Video Maker"
                headerSubtitle.text = "Song Link + Thumbnail → 720p Snowfall MP4"
                if (!DownloadService.isDownloading) {
                    statusText.text = "Paste song link & attach image to export 720p."
                }
            }
            2 -> {
                headerTitle.text = "M Shorts"
                headerSubtitle.text = "Shorts Link → Hue & Color Adjustment"
                if (!DownloadService.isDownloading) {
                    statusText.text = "Paste Shorts link, pick color style & export."
                }
            }
            3 -> {
                headerTitle.text = "YT Live Studio"
                headerSubtitle.text = "Stream Key + Song + Thumbnail → 720p Live"
                if (!DownloadService.isDownloading) {
                    statusText.text = "Paste Stream Key, song link (or audio) & thumbnail to Go Live."
                }
            }
            else -> {
                headerTitle.text = "All-in-One Video Downloader"
                headerSubtitle.text = "TikTok • YouTube & Shorts • Instagram • X • Facebook"
                if (!DownloadService.isDownloading) {
                    statusText.text = DownloadService.currentStatus
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        DownloadService.listener = this
        syncUiWithService()
    }

    override fun onStop() {
        super.onStop()
        if (DownloadService.listener === this) {
            DownloadService.listener = null
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            autoDetectClipboardLink()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
        if (intent.getBooleanExtra("extra_open_update", false)) {
            checkForAppUpdate(silentIfLatest = false)
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()
            if (!sharedText.isNullOrEmpty()) {
                val targetInput = when (currentMode) {
                    1 -> snowUrlInput
                    2 -> mShortsUrlInput
                    3 -> ytLiveUrlInput
                    else -> urlInput
                }
                targetInput.setText(sharedText)
                lastAutoDetectedClip = sharedText
                if (!DownloadService.isDownloading && currentMode == 0) {
                    statusText.text = "Link detected! Preparing in background..."
                    triggerPrefetchIfSingleUrl()
                }
            }
        }
    }

    private fun autoDetectClipboardLink() {
        if (DownloadService.isDownloading) return
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = clipboard.primaryClip?.getItemAt(0)?.text?.toString()?.trim() ?: return
            if (!isLikelyVideoUrl(clipText)) return

            val targetInput = when (currentMode) {
                1 -> snowUrlInput
                2 -> mShortsUrlInput
                3 -> ytLiveUrlInput
                else -> urlInput
            }
            val currentText = targetInput.text.toString().trim()
            val shouldFill = currentText.isEmpty() || (currentText == lastAutoDetectedClip && clipText != lastAutoDetectedClip)
            if (shouldFill) {
                targetInput.setText(clipText)
                lastAutoDetectedClip = clipText
                when (currentMode) {
                    1 -> statusText.text = "Song link auto-detected! Attach image & export."
                    2 -> statusText.text = "Shorts link auto-detected! Pick color & export."
                    3 -> statusText.text = "Song link auto-detected! Add Stream Key & thumbnail to Go Live."
                    else -> {
                        statusText.text = "Link auto-detected! Preparing in background..."
                        triggerPrefetchIfSingleUrl()
                    }
                }
            }
        } catch (_: Exception) {}
    }

    private fun triggerPrefetchIfSingleUrl() {
        if (!engineReady || DownloadService.isDownloading || currentMode != 0) return
        val text = urlInput.text.toString().trim()
        if (text.isEmpty() || text.contains('\n')) return
        if (!isLikelyVideoUrl(text)) return
        val selectedQuality = qualitySpinner.selectedItem?.toString() ?: "Fastest (Auto HD)"
        DownloadService.prefetchInBackground(applicationContext, text, selectedQuality)
    }

    private fun isLikelyVideoUrl(text: String): Boolean {
        if (text.contains('\n')) {
            return text.lines().any { it.trim().startsWith("http://") || it.trim().startsWith("https://") }
        }
        return text.startsWith("http://", ignoreCase = true) ||
            text.startsWith("https://", ignoreCase = true)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    101
                )
            }
        }
    }

    private fun initEngine() {
        if (DownloadService.engineInitialized) {
            engineReady = true
            syncUiWithService()
            triggerPrefetchIfSingleUrl()
            return
        }
        downloadButton.isEnabled = false
        exportSnowButton.isEnabled = false
        exportMShortsButton.isEnabled = false
        startYtLiveButton.isEnabled = false
        initExecutor.execute {
            try {
                YoutubeDL.getInstance().init(applicationContext)
                FFmpeg.getInstance().init(applicationContext)
                DownloadService.engineInitialized = true
                engineReady = true
                runOnUiThread {
                    syncUiWithService()
                    triggerPrefetchIfSingleUrl()
                }
                val prefs = getSharedPreferences("dl_prefs", MODE_PRIVATE)
                val lastUpdate = prefs.getLong("last_ytdlp_update", 0L)
                if (System.currentTimeMillis() - lastUpdate > 24 * 60 * 60 * 1000L) {
                    updateExecutor.execute {
                        try {
                            YoutubeDL.getInstance().updateYoutubeDL(applicationContext, YoutubeDL.UpdateChannel.NIGHTLY)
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
        if (!engineReady || DownloadService.isDownloading) return

        val rawInput = urlInput.text.toString().trim()
        if (rawInput.isEmpty()) {
            Toast.makeText(this, "Please enter a video URL", Toast.LENGTH_SHORT).show()
            return
        }

        val selectedQuality = qualitySpinner.selectedItem.toString()
        val next30 = next30Check.isChecked

        val serviceIntent = Intent(this, DownloadService::class.java).apply {
            action = DownloadService.ACTION_START
            putExtra(DownloadService.EXTRA_INPUT, rawInput)
            putExtra(DownloadService.EXTRA_QUALITY, selectedQuality)
            putExtra(DownloadService.EXTRA_NEXT30, next30)
        }
        ContextCompat.startForegroundService(this, serviceIntent)
    }

    private fun startSnowVideoExport() {
        if (!engineReady || DownloadService.isDownloading) return

        val songUrl = snowUrlInput.text.toString().trim()
        if (songUrl.isEmpty()) {
            Toast.makeText(this, "Please enter a song link", Toast.LENGTH_SHORT).show()
            return
        }
        val imagePath = selectedSnowImagePath
        if (imagePath.isNullOrEmpty() || !File(imagePath).exists()) {
            Toast.makeText(this, "Please select a thumbnail image first", Toast.LENGTH_SHORT).show()
            return
        }

        val serviceIntent = Intent(this, DownloadService::class.java).apply {
            action = DownloadService.ACTION_MAKE_SNOW_VIDEO
            putExtra(DownloadService.EXTRA_INPUT, songUrl)
            putExtra(DownloadService.EXTRA_IMAGE_PATH, imagePath)
        }
        ContextCompat.startForegroundService(this, serviceIntent)
    }

    private fun startMShortsExport() {
        if (!engineReady || DownloadService.isDownloading) return

        val shortsUrl = mShortsUrlInput.text.toString().trim()
        if (shortsUrl.isEmpty()) {
            Toast.makeText(this, "Please enter a Shorts link", Toast.LENGTH_SHORT).show()
            return
        }

        val serviceIntent = Intent(this, DownloadService::class.java).apply {
            action = DownloadService.ACTION_MAKE_M_SHORTS
            putExtra(DownloadService.EXTRA_INPUT, shortsUrl)
            putExtra(DownloadService.EXTRA_STYLE_INDEX, mShortsStyleSpinner.selectedItemPosition)
            putExtra(DownloadService.EXTRA_MUTE_AUDIO, mShortsMuteCheck.isChecked)
        }
        ContextCompat.startForegroundService(this, serviceIntent)
    }

    private fun startYtLiveStream() {
        if (!engineReady || DownloadService.isDownloading) return

        val streamKey = ytLiveKeyInput.text.toString().trim()
        if (streamKey.isEmpty()) {
            Toast.makeText(this, "Please paste your YouTube Stream Key", Toast.LENGTH_SHORT).show()
            return
        }
        getSharedPreferences("dl_prefs", MODE_PRIVATE)
            .edit()
            .putString("yt_live_stream_key", streamKey)
            .apply()

        val songUrl = ytLiveUrlInput.text.toString().trim()
        val localAudio = selectedYtLiveAudioPath
        val hasLocalAudio = !localAudio.isNullOrEmpty() && File(localAudio).exists()
        if (songUrl.isEmpty() && !hasLocalAudio) {
            Toast.makeText(this, "Please paste a song link or pick a local audio file", Toast.LENGTH_SHORT).show()
            return
        }

        val imagePath = selectedYtLiveImagePath
        if (imagePath.isNullOrEmpty() || !File(imagePath).exists()) {
            Toast.makeText(this, "Please select a thumbnail image first", Toast.LENGTH_SHORT).show()
            return
        }

        val serviceIntent = Intent(this, DownloadService::class.java).apply {
            action = DownloadService.ACTION_START_YT_LIVE
            putExtra(DownloadService.EXTRA_STREAM_KEY, streamKey)
            putExtra(DownloadService.EXTRA_INPUT, songUrl)
            putExtra(DownloadService.EXTRA_AUDIO_PATH, if (songUrl.isEmpty()) localAudio.orEmpty() else "")
            putExtra(DownloadService.EXTRA_IMAGE_PATH, imagePath)
        }
        ContextCompat.startForegroundService(this, serviceIntent)
    }

    private fun syncUiWithService() {
        if (DownloadService.isDownloading) {
            downloadButton.isEnabled = false
            downloadButton.text = "Downloading..."
            exportSnowButton.isEnabled = false
            exportSnowButton.text = "Exporting..."
            exportMShortsButton.isEnabled = false
            exportMShortsButton.text = "Processing..."
            startYtLiveButton.isEnabled = false
            startYtLiveButton.text = "Streaming Live..."
            cancelButton.visibility = View.VISIBLE
            cancelButton.isEnabled = true
            progressBar.progress = DownloadService.currentProgress
            statusText.text = DownloadService.currentStatus
        } else {
            downloadButton.isEnabled = engineReady
            downloadButton.text = "Download Video"
            exportSnowButton.isEnabled = engineReady
            exportSnowButton.text = "Export 720p Snow Video"
            exportMShortsButton.isEnabled = engineReady
            exportMShortsButton.text = "Download & Apply Color Effect"
            startYtLiveButton.isEnabled = engineReady
            startYtLiveButton.text = "Go Live (720p Snow Stream)"
            cancelButton.visibility = View.GONE
            cancelButton.isEnabled = true
            progressBar.progress = DownloadService.currentProgress
            if (engineReady && currentMode == 0) {
                statusText.text = DownloadService.currentStatus
            }
        }
    }

    override fun onStateChanged(downloading: Boolean, progress: Int, status: String) {
        if (downloading) {
            downloadButton.isEnabled = false
            downloadButton.text = "Downloading..."
            exportSnowButton.isEnabled = false
            exportSnowButton.text = "Exporting..."
            exportMShortsButton.isEnabled = false
            exportMShortsButton.text = "Processing..."
            startYtLiveButton.isEnabled = false
            startYtLiveButton.text = "Streaming Live..."
            cancelButton.visibility = View.VISIBLE
            progressBar.progress = progress
            statusText.text = status
        } else {
            downloadButton.isEnabled = engineReady
            downloadButton.text = "Download Video"
            exportSnowButton.isEnabled = engineReady
            exportSnowButton.text = "Export 720p Snow Video"
            exportMShortsButton.isEnabled = engineReady
            exportMShortsButton.text = "Download & Apply Color Effect"
            startYtLiveButton.isEnabled = engineReady
            startYtLiveButton.text = "Go Live (720p Snow Stream)"
            cancelButton.visibility = View.GONE
            cancelButton.isEnabled = true
            progressBar.progress = progress
            statusText.text = status
        }
    }

    override fun onFinished(message: String, isError: Boolean) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    override fun onPrefetchReady(url: String) {
        if (!DownloadService.isDownloading && currentMode == 0 && urlInput.text.toString().trim() == url) {
            statusText.text = "Ready (Pre-fetched)! Tap Download for instant start."
        }
    }

    private fun saveAllWebViewCookies(currentUrl: String?): Int {
        val cm = CookieManager.getInstance()
        cm.flush()

        val domainsToScan = linkedSetOf<String>()
        if (!currentUrl.isNullOrBlank()) {
            val host = Uri.parse(currentUrl).host?.removePrefix("www.")?.removePrefix("m.") ?: ""
            if (host.isNotBlank()) domainsToScan.add(host)
        }
        domainsToScan.addAll(knownCookieDomains)

        val file = File(filesDir, "cookies.txt")
        val existingLines = if (file.exists()) {
            file.readLines().filter { line ->
                val trimmed = line.trim()
                trimmed.isNotEmpty() && !trimmed.startsWith("#") &&
                    domainsToScan.none { d -> trimmed.startsWith(".$d\t") }
            }
        } else {
            emptyList()
        }

        val collectedLines = mutableListOf<String>()
        for (domain in domainsToScan) {
            val cookieDomain = ".$domain"
            val raw = listOf("https://$domain", "https://www.$domain", "https://m.$domain", "https://accounts.$domain")
                .mapNotNull { cm.getCookie(it) }
                .filter { it.isNotBlank() }
                .joinToString("; ")
            if (raw.isBlank()) continue

            val cookieMap = linkedMapOf<String, String>()
            raw.split(";").forEach { part ->
                val kv = part.trim().split("=", limit = 2)
                if (kv.size == 2 && kv[0].trim().isNotEmpty()) {
                    cookieMap[kv[0].trim()] = kv[1].trim()
                }
            }
            cookieMap.forEach { (k, v) ->
                collectedLines.add("$cookieDomain\tTRUE\t/\tTRUE\t253402300799\t$k\t$v")
            }
        }

        if (collectedLines.isEmpty()) return 0
        val allLines = listOf("# Netscape HTTP Cookie File") + existingLines + collectedLines
        file.writeText(allLines.joinToString("\n") + "\n")
        return collectedLines.size
    }

    private fun restoreCookiesIntoWebView(netscapeText: String): Int {
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        var count = 0
        netscapeText.lines().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                val cols = trimmed.split("\t")
                if (cols.size >= 7) {
                    val domain = cols[0].trim()
                    val cleanHost = domain.removePrefix(".")
                    val pathStr = cols[2].trim().ifEmpty { "/" }
                    val secure = cols[3].trim().equals("TRUE", ignoreCase = true)
                    val name = cols[5].trim()
                    val value = cols[6].trim()
                    if (cleanHost.isNotEmpty() && name.isNotEmpty()) {
                        val secAttr = if (secure) "; Secure" else ""
                        val cookieWithDomain = "$name=$value; Domain=$domain; Path=$pathStr$secAttr"
                        cm.setCookie("https://$cleanHost$pathStr", cookieWithDomain)
                        cm.setCookie("https://www.$cleanHost$pathStr", cookieWithDomain)
                        cm.setCookie("https://m.$cleanHost$pathStr", cookieWithDomain)
                        count++
                    }
                }
            }
        }
        cm.flush()
        return count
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

        val backupRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val exportBtn = Button(this).apply {
            text = "Export Cookies"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val importBtn = Button(this).apply {
            text = "Import Cookies"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        exportBtn.setOnClickListener {
            saveAllWebViewCookies(null)
            val file = File(filesDir, "cookies.txt")
            if (!file.exists() || file.length() == 0L) {
                Toast.makeText(this, "No saved cookies to export yet.", Toast.LENGTH_SHORT).show()
            } else {
                exportCookiesLauncher.launch("cookies_backup.txt")
            }
        }
        importBtn.setOnClickListener {
            importCookiesLauncher.launch(arrayOf("text/plain", "*/*"))
        }
        backupRow.addView(exportBtn)
        backupRow.addView(importBtn)
        container.addView(backupRow)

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
                val count = saveAllWebViewCookies(webView.url ?: urlBar.text.toString().trim())
                if (count > 0) {
                    Toast.makeText(this, "Saved $count cookies across all logins!", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "No login cookies found yet.", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("Clear All") { _, _ ->
                CookieManager.getInstance().removeAllCookies(null)
                CookieManager.getInstance().flush()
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

    private fun scheduleUpdateCheckJob() {
        try {
            val js = getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            val info = JobInfo.Builder(2001, ComponentName(this, UpdateCheckJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(60 * 60 * 1000L)
                .build()
            js.schedule(info)
        } catch (_: Exception) {}
    }

    private fun checkForAppUpdate(silentIfLatest: Boolean = false) {
        if (!silentIfLatest) {
            statusText.text = "Checking GitHub for latest update..."
            Toast.makeText(this, "Checking for updates...", Toast.LENGTH_SHORT).show()
        }
        updateExecutor.execute {
            try {
                val conn = (URL("https://github.com/Ahmadofficial99/All-downloader/releases/tag/latest")
                    .openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                    connectTimeout = 10000
                    readTimeout = 12000
                    setRequestProperty(
                        "User-Agent",
                        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
                    )
                }
                val code = conn.responseCode
                if (code == 404) {
                    conn.disconnect()
                    if (!silentIfLatest) {
                        runOnUiThread {
                            statusText.text = "No GitHub Release published yet."
                            Toast.makeText(this, "No release found yet — push a build first.", Toast.LENGTH_LONG).show()
                        }
                    }
                    return@execute
                }
                if (code >= 400) {
                    conn.disconnect()
                    throw IllegalStateException("GitHub HTTP $code")
                }
                val html = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()

                val remoteCode = Regex("versionCode=(\\d+)").find(html)?.groupValues?.get(1)?.toLongOrNull()
                    ?: Regex("v1\\.0\\.(\\d+)").find(html)?.groupValues?.get(1)?.toLongOrNull()
                    ?: 0L

                val apkUrl = "https://github.com/Ahmadofficial99/All-downloader/releases/download/latest/app-debug.apk"

                val pInfo = packageManager.getPackageInfo(packageName, 0)
                val currentCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    pInfo.longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    pInfo.versionCode.toLong()
                }

                runOnUiThread {
                    if (remoteCode > currentCode) {
                        UpdateCheckJobService.showUpdateNotification(this, remoteCode)
                        statusText.text = "Update ready: Build #$remoteCode (current #$currentCode)"
                        AlertDialog.Builder(this)
                            .setTitle("Update Available")
                            .setMessage("New Build #$remoteCode is ready on GitHub (current: #$currentCode). Download and install now?")
                            .setPositiveButton("Download & Install") { _, _ ->
                                downloadAndInstallUpdate(apkUrl)
                            }
                            .setNegativeButton("Later", null)
                            .show()
                    } else if (!silentIfLatest) {
                        statusText.text = "Already on latest build (#$currentCode)"
                        AlertDialog.Builder(this)
                            .setTitle("Up to Date")
                            .setMessage("You already have Build #$currentCode (latest on GitHub: #$remoteCode).")
                            .setPositiveButton("OK", null)
                            .setNeutralButton("Reinstall Latest") { _, _ ->
                                downloadAndInstallUpdate(apkUrl)
                            }
                            .show()
                    }
                }
            } catch (e: Exception) {
                if (!silentIfLatest) {
                    runOnUiThread {
                        statusText.text = "Update check failed: ${e.message}"
                        Toast.makeText(this, "Update check failed: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun downloadAndInstallUpdate(apkUrl: String) {
        statusText.text = "Downloading update APK..."
        progressBar.progress = 0
        updateExecutor.execute {
            try {
                val apkFile = File(cacheDir, "update.apk")
                if (apkFile.exists()) apkFile.delete()

                val conn = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 15000
                    readTimeout = 30000
                    setRequestProperty("User-Agent", "AhmadDownloader")
                }
                val total = conn.contentLengthLong
                var downloaded = 0L
                var lastUi = 0L

                conn.inputStream.use { inp ->
                    FileOutputStream(apkFile).use { out ->
                        val buf = ByteArray(65536)
                        while (true) {
                            val read = inp.read(buf)
                            if (read == -1) break
                            out.write(buf, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastUi >= 150) {
                                lastUi = now
                                val pct = if (total > 0) ((downloaded * 100) / total).toInt().coerceIn(0, 100) else 0
                                val mbDone = String.format("%.1f", downloaded / (1024.0 * 1024.0))
                                val mbTot = if (total > 0) String.format("%.1f", total / (1024.0 * 1024.0)) else "?"
                                runOnUiThread {
                                    progressBar.progress = pct
                                    statusText.text = "Downloading update — $pct% ($mbDone / $mbTot MB)"
                                }
                            }
                        }
                    }
                }
                conn.disconnect()

                runOnUiThread {
                    progressBar.progress = 100
                    statusText.text = "Opening installer..."
                    val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apkFile)
                    val installIntent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(installIntent)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    statusText.text = "Update download failed: ${e.message}"
                    Toast.makeText(this, "Update failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
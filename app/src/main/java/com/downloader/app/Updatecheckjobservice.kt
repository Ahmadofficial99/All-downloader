package com.downloader.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobParameters
import android.app.job.JobService
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class UpdateCheckJobService : JobService() {

    private val executor = Executors.newSingleThreadExecutor()

    override fun onStartJob(params: JobParameters?): Boolean {
        executor.execute {
            try {
                checkAndNotifyUpdate(applicationContext)
            } catch (_: Exception) {
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = false

    companion object {
        private const val UPDATE_CHANNEL_ID = "app_update_channel"
        private const val UPDATE_NOTIF_ID = 2001

        fun checkAndNotifyUpdate(context: Context): Long {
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
            if (code >= 400) {
                conn.disconnect()
                return 0L
            }
            val html = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()

            val remoteCode = Regex("versionCode=(\\d+)").find(html)?.groupValues?.get(1)?.toLongOrNull()
                ?: Regex("v1\\.0\\.(\\d+)").find(html)?.groupValues?.get(1)?.toLongOrNull()
                ?: 0L

            val pInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            val currentCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pInfo.versionCode.toLong()
            }

            if (remoteCode > currentCode) {
                val prefs = context.getSharedPreferences("dl_prefs", Context.MODE_PRIVATE)
                val lastNotified = prefs.getLong("last_notified_update_code", 0L)
                if (remoteCode > lastNotified) {
                    showUpdateNotification(context, remoteCode)
                    prefs.edit().putLong("last_notified_update_code", remoteCode).apply()
                }
            }
            return remoteCode
        }

        fun showUpdateNotification(context: Context, remoteCode: Long) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    UPDATE_CHANNEL_ID,
                    "App Updates",
                    NotificationManager.IMPORTANCE_HIGH
                )
                nm.createNotificationChannel(ch)
            }

            val tapIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("extra_open_update", true)
            }
            val pi = PendingIntent.getActivity(
                context,
                2001,
                tapIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notif = NotificationCompat.Builder(context, UPDATE_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Update Your App (Build #$remoteCode)")
                .setContentText("New update ready on GitHub. Tap to download & install.")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()

            nm.notify(UPDATE_NOTIF_ID, notif)
        }
    }
}
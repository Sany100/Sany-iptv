package com.sany.iptv

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.FileProvider
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Checks GitHub Releases, downloads the matching signed APK, and offers Android's installer. */
object SanyInAppUpdater {
    private const val REPOSITORY = "Sany100/Sany-iptv"
    private const val RELEASE_API = "https://api.github.com/repos/$REPOSITORY/releases/latest"
    private const val PREFS = "sany_release_updater"
    private const val UPDATE_DIR = "updates"
    private const val NOTIFICATION_ID = 76201
    private val lock = Any()

    fun scheduleBackgroundChecks(context: Context) {
        val request = PeriodicWorkRequestBuilder<SanyUpdateCheckWorker>(6, TimeUnit.HOURS)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            "sany_github_release_update_check",
            ExistingPeriodicWorkPolicy.KEEP,
            request
        )
    }

    /** Called from MainActivity.onResume; checks in the background and opens an in-app install prompt. */
    fun checkAndShow(activity: Activity) {
        if (Build.VERSION.SDK_INT >= 33 &&
            activity.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            val permissionPrefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (!permissionPrefs.getBoolean("notification_permission_asked", false)) {
                permissionPrefs.edit().putBoolean("notification_permission_asked", true).apply()
                activity.requestPermissions(
                    arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                    76202
                )
            }
        }
        val apk = downloadedApk(activity)
        if (apk != null) {
            if (shouldShowUpdatePrompt(activity, apk)) {
                activity.runOnUiThread { showInstallDialog(activity, apk) }
            }
            return
        }
        thread(name = "sany-release-update-check") {
            val ready = try {
                checkAndDownload(activity.applicationContext, notify = true)
            } catch (error: Exception) {
                android.util.Log.w("SANY-UPDATER", "Release check failed", error)
                null
            }
            if (ready != null && !activity.isFinishing) {
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        showInstallDialog(activity, ready)
                    }
                }
            }
        }
    }

    internal fun checkAndDownload(context: Context, notify: Boolean): File? = synchronized(lock) {
        val app = context.applicationContext
        val existing = downloadedApk(app)
        if (existing != null) return@synchronized existing

        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("last_check_at", 0L) < TimeUnit.HOURS.toMillis(4)) {
            return@synchronized null
        }

        val release = getJson(RELEASE_API)
        val tag = release.optString("tag_name").removePrefix("v")
        if (tag.isBlank()) return@synchronized null

        val installed = app.packageManager.getPackageInfo(app.packageName, 0)
        val installedName = installed.versionName.orEmpty()
        if (tag == installedName) {
            prefs.edit().putLong("last_check_at", now).apply()
            File(app.filesDir, "$UPDATE_DIR/update.apk").delete()
            return@synchronized null
        }

        val wantedAsset = if (app.packageName.endsWith(".tv")) "app-tv-release.apk" else "app-release.apk"
        val assets = release.optJSONArray("assets") ?: return@synchronized null
        var asset: JSONObject? = null
        for (index in 0 until assets.length()) {
            val candidate = assets.optJSONObject(index) ?: continue
            if (candidate.optString("name") == wantedAsset) {
                asset = candidate
                break
            }
        }
        val selected = asset ?: return@synchronized null
        val downloadUrl = selected.optString("browser_download_url")
        if (!downloadUrl.startsWith("https://github.com/")) return@synchronized null

        val directory = File(app.filesDir, UPDATE_DIR).apply { mkdirs() }
        val apk = File(directory, "update.apk")
        val temporary = File(directory, "update.apk.part")
        try {
            download(downloadUrl, temporary)
            val expectedDigest = selected.optString("digest").removePrefix("sha256:")
            if (expectedDigest.isNotBlank() && sha256(temporary) != expectedDigest) {
                throw IllegalStateException("Downloaded APK checksum did not match GitHub release")
            }
            val archive = app.packageManager.getPackageArchiveInfo(temporary.absolutePath, 0)
                ?: throw IllegalStateException("Downloaded APK is not a valid Android package")
            val archiveVersion = if (Build.VERSION.SDK_INT >= 28) archive.longVersionCode else archive.versionCode.toLong()
            val installedVersion = if (Build.VERSION.SDK_INT >= 28) installed.longVersionCode else installed.versionCode.toLong()
            if (archive.packageName != app.packageName || archiveVersion <= installedVersion) {
                temporary.delete()
                prefs.edit().putLong("last_check_at", now).apply()
                return@synchronized null
            }
            if (apk.exists()) apk.delete()
            if (!temporary.renameTo(apk)) {
                temporary.copyTo(apk, overwrite = true)
                temporary.delete()
            }
            prefs.edit().putLong("last_check_at", now).apply()
            if (notify) postReadyNotification(app, tag)
            apk
        } catch (error: Exception) {
            temporary.delete()
            apk.delete()
            throw error
        }
    }

    private fun downloadedApk(context: Context): File? {
        val file = File(context.filesDir, "$UPDATE_DIR/update.apk")
        if (!file.isFile || file.length() <= 0L) return null
        val archive = context.packageManager.getPackageArchiveInfo(file.absolutePath, 0) ?: return null
        if (archive.packageName != context.packageName) return null
        val installed = context.packageManager.getPackageInfo(context.packageName, 0)
        val archiveVersion = if (Build.VERSION.SDK_INT >= 28) archive.longVersionCode else archive.versionCode.toLong()
        val installedVersion = if (Build.VERSION.SDK_INT >= 28) installed.longVersionCode else installed.versionCode.toLong()
        return file.takeIf { archiveVersion > installedVersion }
    }

    private fun shouldShowUpdatePrompt(context: Context, apk: File): Boolean {
        val archive = context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0) ?: return false
        val version = archive.versionName ?: return false
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val snoozedVersion = prefs.getString("snooze_version", null)
        if (snoozedVersion != version) return true
        return System.currentTimeMillis() >= prefs.getLong("snooze_until", 0L)
    }

    private fun showInstallDialog(activity: Activity, apk: File) {
        if (activity.isFinishing || activity.isDestroyed) return
        val archive = activity.packageManager.getPackageArchiveInfo(apk.absolutePath, 0) ?: return
        val version = archive.versionName ?: "নতুন সংস্করণ"
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val sameSnoozedVersion = prefs.getString("snooze_version", null) == version
        val mandatory = sameSnoozedVersion &&
            System.currentTimeMillis() >= prefs.getLong("snooze_until", 0L)

        val builder = android.app.AlertDialog.Builder(activity)
            .setTitle(if (mandatory) "SANY IPTV Update Required" else "SANY IPTV Update Available")
            .setMessage(
                if (mandatory) {
                    "SANY IPTV ব্যবহার চালিয়ে যেতে নতুন ভার্সন $version ইনস্টল করতে হবে। আপডেট ইনস্টল না করা পর্যন্ত অ্যাপ ব্যবহার করা যাবে না।"
                } else {
                    "নতুন ভার্সন $version ডাউনলোড সম্পন্ন হয়েছে। এখনই অ্যাপ আপডেট করবেন? পরে মনে করিয়ে দিতে পারেন; ১ ঘণ্টা পর আপডেট বাধ্যতামূলক হবে।"
                }
            )
            .setPositiveButton("Install Update") { _, _ -> install(activity, apk) }

        if (!mandatory) {
            builder.setNegativeButton("Remind Me Later") { _, _ ->
                val remindAt = System.currentTimeMillis() + TimeUnit.HOURS.toMillis(1)
                prefs.edit()
                    .putString("snooze_version", version)
                    .putLong("snooze_until", remindAt)
                    .apply()
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    if (!activity.isFinishing && !activity.isDestroyed &&
                        activity.hasWindowFocus() && shouldShowUpdatePrompt(activity, apk)
                    ) {
                        showInstallDialog(activity, apk)
                    }
                }, TimeUnit.HOURS.toMillis(1))
            }
        }

        val dialog = builder.create()
        // Keep the update prompt visible until the user chooses an explicit action.
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)
        dialog.show()
    }

    private fun install(activity: Activity, apk: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            val settingsIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
            } else {
                Intent(Settings.ACTION_SECURITY_SETTINGS)
            }
            activity.startActivity(settingsIntent)
            Toast.makeText(activity, "SANY IPTV-এর জন্য Install unknown apps অনুমতি দিন, তারপর Install Update চাপুন।", Toast.LENGTH_LONG).show()
            return
        }
        val uri = FileProvider.getUriForFile(
            activity, "${activity.packageName}.sany-updates", apk
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        activity.startActivity(intent)
    }

    private fun postReadyNotification(context: Context, version: String) {
        val channelId = "sany_updates"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId, "SANY IPTV Updates", NotificationManager.IMPORTANCE_HIGH
            ).apply { description = "SANY IPTV release updates" }
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val openApp = PendingIntent.getActivity(
            context, NOTIFICATION_ID,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("SANY IPTV $version ready")
            .setContentText("নতুন আপডেট ডাউনলোড হয়েছে। অ্যাপ খুলে Install Update চাপুন।")
            .setAutoCancel(true)
            .setContentIntent(openApp)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        } catch (error: SecurityException) {
            android.util.Log.w("SANY-UPDATER", "Notification permission not granted", error)
        }
    }

    private fun getJson(address: String): JSONObject {
        val connection = (URL(address).openConnection() as HttpURLConnection).apply {
            connectTimeout = 12000
            readTimeout = 15000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "SANY-IPTV-Updater")
        }
        try {
            return JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        } finally {
            connection.disconnect()
        }
    }

    private fun download(address: String, destination: File) {
        val connection = (URL(address).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 60000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "SANY-IPTV-Updater")
        }
        try {
            connection.inputStream.use { input ->
                destination.outputStream().buffered().use { output -> input.copyTo(output) }
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

class SanyUpdateCheckWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    override fun doWork(): Result = try {
        SanyInAppUpdater.checkAndDownload(applicationContext, notify = true)
        Result.success()
    } catch (error: Exception) {
        android.util.Log.w("SANY-UPDATER", "Background release check failed", error)
        Result.retry()
    }
}

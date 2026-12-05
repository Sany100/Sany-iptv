package com.sany.iptv

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Background refresh for the built-in SANY playlist.
 * The worker writes the exact cache file read by MainActivity at startup,
 * so new channels are ready even if the app was closed during the update.
 */
object PlaylistAutoSync {
    const val PLAYLIST_URL = "https://raw.githubusercontent.com/Sany100/Sany-iptv/main/playlist.m3u"
    private const val WORK_NAME = "sany_permanent_playlist_auto_sync"

    fun schedule(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = PeriodicWorkRequestBuilder<PlaylistAutoSyncWorker>(15, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request
        )
    }

    fun refresh(context: Context): Int {
        val candidates = listOf(
            PLAYLIST_URL,
            "https://cdn.jsdelivr.net/gh/Sany100/Sany-iptv@main/playlist.m3u",
            "https://github.com/Sany100/Sany-iptv/raw/refs/heads/main/playlist.m3u"
        )
        var lastError: Exception? = null
        var body: String? = null
        for (source in candidates) {
            var connection: HttpURLConnection? = null
            try {
                connection = URL(source).openConnection() as HttpURLConnection
                connection.connectTimeout = 8000
                connection.readTimeout = 20000
                connection.instanceFollowRedirects = true
                connection.useCaches = false
                connection.setRequestProperty("User-Agent", "SANY-IPTV-Android")
                connection.setRequestProperty("Cache-Control", "no-cache")
                connection.setRequestProperty("Pragma", "no-cache")
                connection.setRequestProperty("Accept", "application/vnd.apple.mpegurl, audio/x-mpegurl, text/plain, */*")
                if (connection.responseCode !in 200..299) throw java.io.IOException("HTTP ${connection.responseCode}")
                val candidateBody = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                if (candidateBody.lineSequence().none { it.trim().startsWith("#EXTM3U", true) }) {
                    throw java.io.IOException("Invalid M3U response")
                }
                val parsed = M3uParser.parse(candidateBody)
                if (parsed.isEmpty()) throw java.io.IOException("Playlist contains no channels")
                body = candidateBody
                break
            } catch (error: Exception) {
                lastError = error
            } finally {
                connection?.disconnect()
            }
        }
        val validBody = body ?: throw (lastError ?: java.io.IOException("Playlist sources unavailable"))
        val parsedCount = M3uParser.parse(validBody).size
        val destination = File(context.filesDir, "playlist_${PLAYLIST_URL.hashCode()}.m3u")
        val temporary = File(context.filesDir, destination.name + ".tmp")
        temporary.writeText(validBody, Charsets.UTF_8)
        if (!temporary.renameTo(destination)) {
            temporary.copyTo(destination, overwrite = true)
            temporary.delete()
        }
        return parsedCount
    }
}

class PlaylistAutoSyncWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        return try {
            PlaylistAutoSync.refresh(applicationContext)
            Result.success()
        } catch (error: Exception) {
            android.util.Log.w("SANY-Playlist", "Background playlist sync failed; keeping previous cache", error)
            Result.retry()
        }
    }
}

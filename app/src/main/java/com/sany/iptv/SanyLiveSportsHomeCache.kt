package com.sany.iptv

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class SanyLiveSportsShelf(
    val name: String,
    val items: List<SanyProviderItem>
)

/** Persistent cache for instant Live Sports first paint; refreshed from providers in background. */
object SanyLiveSportsHomeCache {
    private const val TAG = "SANY-LIVE-SPORTS-CACHE"
    private fun file(filesDir: File, providerName: String): File {
        val safe = providerName.lowercase().replace(Regex("[^a-z0-9_-]"), "_").take(48)
        return File(filesDir, "live_sports_home_$safe.json")
    }

    fun read(filesDir: File, providerName: String): List<SanyLiveSportsShelf> = runCatching {
        val source = file(filesDir, providerName)
        if (!source.isFile || source.length() !in 1..8L * 1024L * 1024L) return emptyList()
        val root = JSONObject(source.readText())
        val rows = root.optJSONArray("shelves") ?: JSONArray()
        buildList {
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                val entries = row.optJSONArray("items") ?: continue
                val items = buildList {
                    for (j in 0 until entries.length()) {
                        val item = entries.optJSONObject(j) ?: continue
                        val title = item.optString("title").trim()
                        val url = item.optString("url").trim()
                        if (title.isNotBlank() && url.isNotBlank()) add(
                            SanyProviderItem(title, url, item.optString("posterUrl"), providerName)
                        )
                    }
                }.distinctBy { it.url.trim().lowercase() }
                if (items.isNotEmpty()) add(SanyLiveSportsShelf(row.optString("name"), items))
            }
        }
    }.onFailure { Log.w(TAG, "Could not read Live Sports cache for $providerName", it) }
        .getOrDefault(emptyList())

    fun write(filesDir: File, providerName: String, shelves: List<SanyLiveSportsShelf>) {
        runCatching {
            val root = JSONObject().put("schema", 1)
            val rows = JSONArray()
            shelves.forEach { shelf ->
                val entries = JSONArray()
                shelf.items.forEach { item ->
                    entries.put(JSONObject()
                        .put("title", item.title)
                        .put("url", item.url)
                        .put("posterUrl", item.posterUrl))
                }
                rows.put(JSONObject().put("name", shelf.name).put("items", entries))
            }
            root.put("shelves", rows)
            val target = file(filesDir, providerName)
            val temporary = File(target.parentFile, target.name + ".tmp")
            temporary.writeText(root.toString())
            if (target.exists()) target.delete()
            check(temporary.renameTo(target)) { "Could not atomically save Live Sports cache" }
        }.onFailure { Log.w(TAG, "Could not persist Live Sports cache for $providerName", it) }
    }
}

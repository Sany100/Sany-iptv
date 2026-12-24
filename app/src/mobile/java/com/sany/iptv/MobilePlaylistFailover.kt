package com.sany.iptv

import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale

/**
 * Smartphone and Android-TV parser for the daily SANY backup-stream manifest.
 * Kept in the tv source set so the phone application is not changed.
 */
internal object MobilePlaylistFailover {
    fun channelKey(rawName: String): String {
        var name = Normalizer.normalize(rawName, Normalizer.Form.NFKD).lowercase(Locale.ROOT)
        name = name.replace(Regex("^\\s*\\d+\\s*[.)_-]\\s*"), "")
        name = name.replace(Regex("\\b(2160p|1080p|720p|576p|uhd|fhd|hd|sd|4k)\\b"), " ")
        name = name.replace(Regex("\\s*\\(\\s*\\d+\\s*\\)"), " ")
        name = name.replace(Regex("\\([^)]*\\)"), " ")
        val compact = name.replace(Regex("[^a-z0-9]+"), "")
        return compact.ifBlank {
            Normalizer.normalize(rawName, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        }
    }

    fun parse(jsonText: String): Map<String, List<String>> {
        val root = JSONObject(jsonText)
        if (root.optInt("version", 0) != 1) return emptyMap()
        val channels = root.optJSONArray("channels") ?: return emptyMap()
        val result = linkedMapOf<String, List<String>>()
        for (index in 0 until channels.length()) {
            val item = channels.optJSONObject(index) ?: continue
            val name = item.optString("name").trim()
            val key = item.optString("key").ifBlank { channelKey(name) }
            if (key.isBlank()) continue
            val urls = item.optJSONArray("urls") ?: continue
            val candidates = buildList {
                for (urlIndex in 0 until urls.length()) {
                    val url = urls.optString(urlIndex).trim()
                    if ((url.startsWith("https://", true) || url.startsWith("http://", true)) &&
                        url !in this
                    ) add(url)
                }
            }
            if (candidates.isNotEmpty()) result[key] = candidates
        }
        return result
    }
}

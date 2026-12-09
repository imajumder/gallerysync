package com.galleriesync.update

import com.galleriesync.data.SetupStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * The GitHub release feed, asked at most once a day. The API is public and the
 * answer is cached in [SetupStore], so the phone is not hammering it (or paying
 * egress for it) every time the status screen opens.
 */
object UpdateCheck {

    private const val API = "https://api.github.com/repos/imajumder/gallerysync/releases/latest"
    const val RELEASES_PAGE = "https://github.com/imajumder/gallerysync/releases/latest"

    private const val CHECK_INTERVAL_MS = 24 * 60 * 60 * 1000L

    /** The newer tag (e.g. "v0.1.6"), or null when current, offline, or checked recently. */
    suspend fun latest(
        store: SetupStore,
        current: String,
        nowMs: Long = System.currentTimeMillis(),
    ): String? = withContext(Dispatchers.IO) {
        val last = store.lastUpdateCheckMs
        if (last != 0L && nowMs - last < CHECK_INTERVAL_MS) {
            return@withContext store.latestVersion.ifEmpty { null }
        }

        val tag = fetchLatest() ?: return@withContext null
        store.lastUpdateCheckMs = nowMs
        store.latestVersion = if (isNewer(tag, current)) tag else ""
        store.latestVersion.ifEmpty { null }
    }

    private fun fetchLatest(): String? {
        val connection = URL(API).openConnection() as HttpURLConnection
        return try {
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            connection.setRequestProperty("User-Agent", "GallerySync")
            connection.setRequestProperty("Accept", "application/vnd.github+json")

            if (connection.responseCode != 200) return null

            val body = connection.inputStream.bufferedReader().use { it.readText() }
            JSONObject(body).optString("tag_name").ifEmpty { null }
        } catch (exception: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    /**
     * A plain dotted-number comparison (a leading v is ignored): 0.1.10 is newer
     * than 0.1.9, which a string comparison gets wrong.
     */
    fun isNewer(candidate: String, current: String): Boolean {
        val left = numbers(candidate)
        val right = numbers(current)
        val length = maxOf(left.size, right.size)

        for (index in 0 until length) {
            val a = left.getOrElse(index) { 0 }
            val b = right.getOrElse(index) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    private fun numbers(version: String): List<Int> = version
        .trim()
        .trimStart('v', 'V')
        .split('.', '-')
        .map { it.toIntOrNull() ?: 0 }
}

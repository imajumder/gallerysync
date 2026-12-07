package com.galleriesync.data

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

/**
 * The status screen's memory and the exportable log: what the last run did, and
 * a rolling file with more history. Nothing here is secret - no tokens, no
 * password, no URL with a key in it - because the whole point is that the user
 * can send it somewhere.
 */
class RunLog(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences("gallery-sync", Context.MODE_PRIVATE)
    private val file = File(context.applicationContext.filesDir, FILE_NAME)

    @Serializable
    data class Entry(
        val finishedAtMs: Long,
        /** Photos that reached `uploaded` (or were already up). */
        val uploaded: Int = 0,
        /** Photos that could not be sent this run. */
        val failed: Int = 0,
        /** Photos skipped for good (too large, unsupported, gone). */
        val skipped: Int = 0,
        /** The first shared §7 code this run hit, or null when everything worked. */
        val code: String? = null,
        val retried: Boolean = false,
    ) {
        fun summary(): String = buildString {
            append(uploaded).append(" uploaded")
            if (failed > 0) append(", ").append(failed).append(" failed")
            if (skipped > 0) append(", ").append(skipped).append(" skipped")
            if (code != null) append(" (").append(code).append(')')
            if (retried) append("; will retry")
        }
    }

    fun last(): Entry? = recent().lastOrNull()

    fun recent(): List<Entry> {
        val raw = prefs.getString(KEY_ENTRIES, null) ?: return emptyList()
        return runCatching { json.decodeFromString(ListSerializer(Entry.serializer()), raw) }
            .getOrDefault(emptyList())
    }

    fun record(entry: Entry) {
        val kept = (recent() + entry).takeLast(KEEP)
        prefs.edit()
            .putString(KEY_ENTRIES, json.encodeToString(ListSerializer(Entry.serializer()), kept))
            .apply()
        appendToFile(entry)
    }

    /** The text behind "export log"; the UI hands it to a share sheet. */
    fun exportText(): String = buildString {
        appendLine("# GallerySync run log")
        appendLine("# device time is local; there are no tokens or passwords in this file")
        recent().forEach { entry ->
            appendLine("${java.time.Instant.ofEpochMilli(entry.finishedAtMs)}  ${entry.summary()}")
        }
        if (file.exists()) {
            appendLine()
            appendLine("# earlier runs")
            append(file.readText())
        }
    }

    fun clear() {
        prefs.edit().remove(KEY_ENTRIES).apply()
        file.delete()
    }

    private fun appendToFile(entry: Entry) {
        runCatching {
            if (file.exists() && file.length() > MAX_FILE_BYTES) {
                file.copyTo(File(file.parentFile, "$FILE_NAME.1"), overwrite = true)
                file.delete()
            }
            file.appendText(
                "${java.time.Instant.ofEpochMilli(entry.finishedAtMs)}  ${entry.summary()}\n",
            )
        }
    }

    private companion object {
        const val KEY_ENTRIES = "run.entries.v1"
        const val KEEP = 20
        const val FILE_NAME = "sync.log"
        const val MAX_FILE_BYTES = 256 * 1024L
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}

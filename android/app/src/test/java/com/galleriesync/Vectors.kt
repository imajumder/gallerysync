package com.galleriesync

import org.json.JSONObject
import java.io.File

/**
 * The shared contract: docs/PROTOCOL.md's executable cases, read from
 * shared/testvectors. The path comes from the build so that no test ever holds
 * a private copy of the rules.
 */
object Vectors {
    private val directory = File(
        System.getProperty("galleriesync.vectors")
            ?: error("galleriesync.vectors is not set; run through Gradle"),
    )

    fun json(name: String): JSONObject = JSONObject(File(directory, name).readText())

    fun hex(text: String): ByteArray =
        ByteArray(text.length / 2) { index ->
            text.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }

    fun headers(json: JSONObject?): Map<String, String> {
        if (json == null) return emptyMap()
        val out = mutableMapOf<String, String>()
        for (key in json.keys()) out[key] = json.getString(key)
        return out
    }
}

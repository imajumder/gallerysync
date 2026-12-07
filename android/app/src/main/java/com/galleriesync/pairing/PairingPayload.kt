package com.galleriesync.pairing

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * What the Windows setup window puts in the QR code: where the project is and
 * which account to use. Never the password - the user types that on the phone,
 * so a photographed QR does not hand anyone the account.
 *
 * Versioned from the start: a v2 can add fields and an old phone says "update
 * the app" instead of misreading it.
 */
@Serializable
data class PairingPayload(
    val v: Int = VERSION,
    val url: String,
    val key: String,
    val email: String,
) {
    fun toJson(): String = json.encodeToString(serializer(), this)

    companion object {
        const val VERSION = 1
        private val json = Json { ignoreUnknownKeys = true }

        /** Null when the text is not a QR this version understands or would refuse. */
        fun parse(text: String): PairingPayload? {
            val payload = runCatching { json.decodeFromString(serializer(), text) }.getOrNull() ?: return null
            if (payload.v != VERSION) return null
            if (!payload.url.startsWith("http://") && !payload.url.startsWith("https://")) return null
            if (payload.key.isBlank() || payload.key.startsWith("sb_secret_", ignoreCase = true)) return null
            if (payload.email.isBlank()) return null
            return payload.copy(url = payload.url.trimEnd('/'))
        }
    }
}

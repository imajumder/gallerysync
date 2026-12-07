package com.galleriesync.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The signed-in user's tokens. Pure data so the expiry rule can be unit tested;
 * where it is persisted is a platform question ([com.galleriesync.data.SessionStore]).
 */
@Serializable
data class AuthSession(
    val accessToken: String,
    val refreshToken: String,
    val userId: String,
    val expiresAtMs: Long,
) {
    /**
     * A minute of slack: a token that expires while the request is in flight is
     * better refreshed first than retried after a 401.
     */
    fun isExpired(nowMs: Long): Boolean = nowMs + EXPIRY_SLACK_MS >= expiresAtMs

    fun toJson(): String = json.encodeToString(serializer(), this)

    companion object {
        private const val EXPIRY_SLACK_MS = 60_000L
        private val json = Json { ignoreUnknownKeys = true }

        fun fromJson(text: String): AuthSession? =
            runCatching { json.decodeFromString(serializer(), text) }
                .getOrNull()
                ?.takeIf { it.accessToken.isNotBlank() && it.userId.isNotBlank() }
    }
}

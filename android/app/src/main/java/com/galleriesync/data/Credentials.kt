package com.galleriesync.data

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * What the phone needs to reach the user's project: the URL and publishable key
 * (public by design) plus the account and password, which are sealed at rest.
 */
@Serializable
data class ConnectionSettings(
    val projectUrl: String,
    val publishableKey: String,
    val email: String,
    val password: String,
    val deviceId: String,
) {
    /** No password here: this is the shape that ends up in logs. */
    override fun toString(): String =
        "ConnectionSettings(projectUrl=$projectUrl, email=$email, deviceId=$deviceId)"

    val isComplete: Boolean
        get() = projectUrl.isNotBlank() && publishableKey.isNotBlank() &&
            email.isNotBlank() && password.isNotBlank()

    fun toJson(): String = json.encodeToString(serializer(), this)

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun fromJson(text: String): ConnectionSettings? =
            runCatching { json.decodeFromString(serializer(), text) }.getOrNull()
    }
}

/**
 * The settings, sealed with a Keystore-backed key ([SealedPrefs]). The clear
 * text never reaches disk; the sealed blob lives in the app's private prefs.
 */
class CredentialStore(context: Context) {

    private val prefs = SealedPrefs(context)

    fun load(): ConnectionSettings? {
        val payload = prefs.get(KEY) ?: return null
        return ConnectionSettings.fromJson(payload)?.takeIf { it.isComplete }
    }

    fun save(settings: ConnectionSettings) {
        prefs.put(KEY, settings.toJson())
    }

    fun clear() {
        prefs.remove(KEY)
    }

    private companion object {
        const val KEY = "credentials.v1"
    }
}

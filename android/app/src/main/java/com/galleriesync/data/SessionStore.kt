package com.galleriesync.data

import android.content.Context
import com.galleriesync.core.AuthSession

/**
 * The signed-in session between runs. Without it every 15-minute run would do a
 * password grant: needless, and a rate-limit risk. Tokens are sealed like the
 * password and never leave the app's private storage.
 */
class SessionStore(context: Context) {

    private val prefs = SealedPrefs(context)

    fun load(): AuthSession? = prefs.get(KEY)?.let(AuthSession::fromJson)

    fun save(session: AuthSession) {
        prefs.put(KEY, session.toJson())
    }

    fun clear() {
        prefs.remove(KEY)
    }

    private companion object {
        const val KEY = "session.v1"
    }
}

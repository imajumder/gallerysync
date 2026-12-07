package com.galleriesync.sync

import com.galleriesync.core.AuthSession
import com.galleriesync.core.StoreFailure
import com.galleriesync.data.ConnectionSettings
import com.galleriesync.data.SessionStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The one place that decides how a run authenticates. Order matters:
 *
 * 1. a saved token that has not expired - no network call at all,
 * 2. the refresh token - one small POST, and the rotated tokens are saved,
 * 3. the password - the expensive, rate-limited fallback, only when refresh is
 *    genuinely dead.
 *
 * A retryable failure from the refresh (offline, paused project, 5xx) is
 * thrown, not papered over by a password sign-in that would fail the same way
 * and burn a rate-limit slot.
 *
 * The whole decision is serialized. The periodic run and the "a photo
 * appeared" run are different unique work names and can overlap; Supabase
 * rotates refresh tokens, so two concurrent refreshes would leave the loser
 * holding a token that is already dead.
 */
class SessionProvider(
    private val api: SupabaseApi,
    private val credentials: ConnectionSettings,
    private val store: SessionStore,
) {

    suspend fun session(nowMs: Long = System.currentTimeMillis()): AuthSession = lock.withLock {
        val saved = store.load()

        if (saved != null) {
            if (!saved.isExpired(nowMs)) return@withLock saved

            if (saved.refreshToken.isNotBlank()) {
                try {
                    val renewed = refreshLocked(saved)
                    if (renewed != null) return@withLock renewed
                } catch (failure: StoreFailure) {
                    if (failure.info.retryable) throw failure
                    // The refresh token is refused: it will never work again.
                    store.clear()
                }
            }
        }

        api.signIn(credentials.email, credentials.password).also(store::save)
    }

    /**
     * Called after a request came back `E_AUTH_EXPIRED`: the token in hand was
     * refused even though it had not expired locally. Tries the refresh token
     * once, then falls back to a password sign-in.
     */
    suspend fun renewAfterUnauthorized(): AuthSession = lock.withLock {
        val saved = store.load()
        if (saved != null && saved.refreshToken.isNotBlank()) {
            try {
                val renewed = refreshLocked(saved)
                if (renewed != null) return@withLock renewed
            } catch (failure: StoreFailure) {
                if (failure.info.retryable) throw failure
            }
        }
        store.clear()
        api.signIn(credentials.email, credentials.password).also(store::save)
    }

    /** Null when the refresh answer carried no usable user id and the old one is kept. */
    private suspend fun refreshLocked(saved: AuthSession): AuthSession? {
        val refreshed = api.refresh(saved.refreshToken)

        // A refresh response is not guaranteed to repeat the user or to hand out
        // a new refresh token. Carrying the old values forward keeps the session
        // usable; a blank user id would send every later run back to a password grant.
        val carried = AuthSession(
            accessToken = refreshed.accessToken,
            refreshToken = refreshed.refreshToken.ifBlank { saved.refreshToken },
            userId = refreshed.userId.ifBlank { saved.userId },
            expiresAtMs = refreshed.expiresAtMs,
        )
        store.save(carried)
        return carried
    }

    private companion object {
        val lock = Mutex()
    }
}

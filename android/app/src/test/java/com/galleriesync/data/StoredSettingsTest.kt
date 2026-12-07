package com.galleriesync.data

import com.galleriesync.core.AuthSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StoredSettingsTest {

    private val settings = ConnectionSettings(
        projectUrl = "https://example.supabase.co",
        publishableKey = "sb_publishable_test",
        email = "user@example.com",
        password = "correct horse battery staple",
        deviceId = "samsung-m35",
    )

    @Test
    fun `connection settings round trip through json`() {
        assertEquals(settings, ConnectionSettings.fromJson(settings.toJson()))
        assertTrue(settings.isComplete)
        assertFalse(settings.copy(password = "").isComplete)
    }

    @Test
    fun `the password never appears in the string form`() {
        val text = settings.toString()
        assertFalse(text.contains(settings.password))
        assertTrue(text.contains(settings.email))
    }

    @Test
    fun `unreadable json is null rather than a crash`() {
        assertNull(ConnectionSettings.fromJson("not json"))
        assertNull(ConnectionSettings.fromJson("""{"projectUrl":"x"}"""))
    }

    @Test
    fun `a session expires with one minute of slack`() {
        val session = AuthSession("access", "refresh", "user", expiresAtMs = 10 * 60_000)
        assertFalse(session.isExpired(nowMs = 8 * 60_000))
        assertTrue(session.isExpired(nowMs = 9 * 60_000))
        assertTrue(session.isExpired(nowMs = 10 * 60_000))
    }

    @Test
    fun `a session without a token or user does not survive a round trip`() {
        val good = AuthSession("access", "refresh", "11111111-2222-3333-4444-555555555555", 42)
        assertEquals(good, AuthSession.fromJson(good.toJson()))
        assertNull(AuthSession.fromJson(good.copy(accessToken = "").toJson()))
        assertNull(AuthSession.fromJson(good.copy(userId = "").toJson()))
        assertNull(AuthSession.fromJson("junk"))
    }

    @Test
    fun `preferences default to the brief's choices and survive a round trip`() {
        val defaults = SyncPreferences()
        assertTrue(defaults.wifiOnly)
        assertFalse(defaults.onlyWhileCharging)
        assertFalse(defaults.includeScreenshots)
        assertFalse(defaults.backfillBeforeSetup)

        val changed = defaults.copy(wifiOnly = false, includeDownloads = true)
        assertEquals(changed, SyncPreferences.fromJson(changed.toJson()))
    }

    @Test
    fun `corrupt preferences fall back to the defaults`() {
        assertEquals(SyncPreferences(), SyncPreferences.fromJson("{broken"))
    }
}

package com.galleriesync.pairing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PairingPayloadTest {

    private val payload = PairingPayload(
        url = "https://abcdefgh.supabase.co/",
        key = "sb_publishable_test",
        email = "user@example.com",
    )

    @Test
    fun `a payload round trips and loses the trailing slash`() {
        val parsed = PairingPayload.parse(payload.toJson())!!
        assertEquals("https://abcdefgh.supabase.co", parsed.url)
        assertEquals(payload.key, parsed.key)
        assertEquals(payload.email, parsed.email)
    }

    @Test
    fun `a secret key, a bad url, a blank email and a future version are all refused`() {
        assertNull(PairingPayload.parse(payload.copy(key = "sb_secret_x").toJson()))
        assertNull(PairingPayload.parse(payload.copy(url = "abcdefgh.supabase.co").toJson()))
        assertNull(PairingPayload.parse(payload.copy(email = "").toJson()))
        assertNull(PairingPayload.parse(payload.copy(v = 2).toJson()))
        assertNull(PairingPayload.parse("not a qr"))
    }
}

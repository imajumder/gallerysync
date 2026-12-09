package com.galleriesync.core

import com.galleriesync.Vectors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Replays shared/testvectors/{hashing,keys,transitions}.json against the core. */
class ProtocolVectorsTest {

    @Test
    fun `hashing vectors`() {
        val cases = Vectors.json("hashing.json").getJSONArray("cases")
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            val bytes = when {
                case.has("bytesHex") -> Vectors.hex(case.getString("bytesHex"))
                case.has("bytesRepeat") -> {
                    val repeat = case.getJSONObject("bytesRepeat")
                    ByteArray(repeat.getInt("count")) { repeat.getInt("byte").toByte() }
                }
                else -> case.getString("utf8").toByteArray(Charsets.UTF_8)
            }

            assertEquals(
                "case ${case.getString("name")}",
                case.getString("sha256"),
                Protocol.sha256Hex(bytes),
            )
        }
    }

    @Test
    fun `object key vectors`() {
        val cases = Vectors.json("keys.json").getJSONArray("cases")
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            val expectedError = case.optString("expectedError").takeIf { it.isNotEmpty() }

            try {
                val key = Protocol.objectKey(
                    ownerId = case.getString("ownerId"),
                    contentHash = case.getString("contentHash"),
                    mimeType = case.getString("mimeType"),
                )
                if (expectedError != null) fail("case ${case.getString("name")}: expected $expectedError, got $key")
                assertEquals("case ${case.getString("name")}", case.getString("objectKey"), key)
            } catch (violation: ProtocolViolation) {
                if (expectedError == null) throw violation
                assertEquals("case ${case.getString("name")}", expectedError, violation.code)
            }
        }
    }

    @Test
    fun `transition vectors`() {
        val cases = Vectors.json("transitions.json").getJSONArray("cases")
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            val actor = Actor.valueOf(case.getString("actor").uppercase())
            assertEquals(
                "case ${case.getString("why")}",
                case.getBoolean("allowed"),
                Protocol.isTransitionAllowed(case.getString("from"), case.getString("to"), actor),
            )
        }
    }

    @Test
    fun `mime extensions come from the type, never the name`() {
        assertEquals("jpg", Mime.extensionOf("image/jpeg"))
        assertEquals("heic", Mime.extensionOf("image/heic"))
        assertTrue(Mime.isSupported("image/webp"))
        assertEquals("image/png", Mime.fromHint(null, "shot.PNG"))
        assertEquals("image/jpeg", Mime.fromHint("image/gif", "shot.unknown"))
        assertEquals("image/heif", Mime.fromHint("image/heif", "shot.heic"))
    }

    @Test
    fun `size ceiling is enforced before any network call`() {
        Protocol.requireSize(1)
        Protocol.requireSize(MAX_BYTE_SIZE)
        for (bad in listOf(0L, -1L, MAX_BYTE_SIZE + 1)) {
            try {
                Protocol.requireSize(bad)
                fail("$bad should be refused")
            } catch (violation: ProtocolViolation) {
                assertEquals("E_TOO_LARGE", violation.code)
            }
        }
    }

    @Test
    fun `protocol version is the one the schema stamps`() {
        // v2 added the video MIME types (supabase/migrations/0002).
        assertEquals(2, PROTOCOL_VERSION)
    }
}

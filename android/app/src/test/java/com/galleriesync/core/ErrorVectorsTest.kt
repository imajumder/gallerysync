package com.galleriesync.core

import com.galleriesync.Vectors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Replays shared/testvectors/errors.json against the classifier, field by field. */
class ErrorVectorsTest {

    @Test
    fun `error classification vectors`() {
        val cases = Vectors.json("errors.json").getJSONArray("cases")
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            val input = case.getJSONObject("input")
            val expected = case.getJSONObject("expected")

            val actual = ErrorClassifier.classify(
                status = if (input.has("status")) input.getInt("status") else null,
                body = input.optString("body").ifEmpty { null },
                transportCode = input.optString("cause").ifEmpty { null },
                headers = Vectors.headers(input.optJSONObject("headers")),
            )

            val name = case.getString("name")
            assertEquals("$name code", expected.getString("code"), actual.code)
            assertEquals("$name retryable", expected.getBoolean("retryable"), actual.retryable)
            assertEquals("$name action", expected.getString("action"), actual.action)
            assertEquals("$name maybePaused", expected.optBoolean("maybePaused", false), actual.maybePaused)
            if (expected.has("retryAfterMs")) {
                assertEquals("$name retryAfterMs", expected.getLong("retryAfterMs"), actual.retryAfterMs)
            }
        }
    }

    @Test
    fun `backoff is capped and jittered around the exponential`() {
        for (attempt in 1..12) {
            val delay = ErrorClassifier.backoffMs(attempt)
            val ideal = minOf(300_000.0, 1000.0 * Math.pow(2.0, (attempt - 1).toDouble()))
            // The cap applies before the ±20 % jitter, so even the floor of the
            // capped delay is a cap and the ceiling is 1.2 × it.
            assertTrue(
                "attempt $attempt: $delay",
                delay >= (ideal * 0.8).toLong() && delay <= (ideal * 1.2).toLong(),
            )
        }
        assertEquals(30_000L, ErrorClassifier.backoffMs(3, retryAfterMs = 30_000))
    }

    @Test
    fun `transport failures map to the shared tokens`() {
        assertEquals("ENOTFOUND", ErrorClassifier.transportCodeOf(java.net.UnknownHostException("x")))
        assertEquals("ETIMEDOUT", ErrorClassifier.transportCodeOf(java.net.SocketTimeoutException("x")))
        assertEquals("ECONNREFUSED", ErrorClassifier.transportCodeOf(java.net.ConnectException("x")))
        assertEquals(null, ErrorClassifier.transportCodeOf(null))
        assertTrue(
            ErrorClassifier.classify(transportCode = "ENOTFOUND").maybePaused,
        )
    }
}

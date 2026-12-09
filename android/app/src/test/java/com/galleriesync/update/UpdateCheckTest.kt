package com.galleriesync.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckTest {

    @Test
    fun `versions compare as numbers, not strings`() {
        assertTrue(UpdateCheck.isNewer("v0.1.6", "0.1.5"))
        assertTrue(UpdateCheck.isNewer("0.1.10", "0.1.9"))
        assertTrue(UpdateCheck.isNewer("v0.2.0", "0.1.9"))
        assertTrue(UpdateCheck.isNewer("V1.0", "0.9.9"))
        assertFalse(UpdateCheck.isNewer("v0.1.5", "0.1.5"))
        assertFalse(UpdateCheck.isNewer("v0.1.4", "0.1.5"))
    }
}

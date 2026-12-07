package com.galleriesync.sync

import com.galleriesync.core.AuthSession
import com.galleriesync.core.ErrorCodes
import com.galleriesync.core.ErrorInfo
import com.galleriesync.core.StoreFailure
import java.io.ByteArrayInputStream
import java.util.Base64

/**
 * The wizard's last step: prove that this key can actually write, read and
 * delete in this bucket, not merely sign in. A 1x1 PNG goes up under a probe
 * path (never the photo queue), is read back, and is deleted again - so a
 * misconfigured storage policy is discovered here, with a clear message,
 * instead of on the user's first real photo.
 */
class ConnectionProbe(private val api: SupabaseApi) {

    suspend fun run(session: AuthSession): String {
        val key = "${session.userId}/probe/${System.currentTimeMillis()}.png"
        val bytes = PNG

        api.uploadObject(session, key, { ByteArrayInputStream(bytes) }, bytes.size.toLong(), "image/png")
        try {
            val size = api.objectSize(session, key)
            if (size != bytes.size.toLong()) {
                throw StoreFailure(
                    ErrorInfo(ErrorCodes.SERVER, retryable = true, action = "retry"),
                    detail = "the test photo came back as ${size ?: "absent"} bytes",
                )
            }
        } finally {
            // Even a failed read leaves nothing behind in the bucket.
            api.deleteObject(session, key)
        }

        return "Upload, read and delete all worked."
    }

    private companion object {
        /** A valid 1x1 transparent PNG: the smallest thing the bucket accepts as an image. */
        val PNG: ByteArray = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==",
        )
    }
}

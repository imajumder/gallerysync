package com.galleriesync.core

import java.io.InputStream
import java.security.MessageDigest

/** Protocol version stamped in the server's `schema_version`; both clients check it. v2 adds video types. */
const val PROTOCOL_VERSION = 2

/** The Free-plan ceiling from §2. Larger files are refused before any network call. */
const val MAX_BYTE_SIZE = 52_428_800L

/** Who is allowed to make a state change (§3). */
enum class Actor { PRODUCER, CONSUMER }

/** One protocol failure carrying the shared §7 code, so callers branch on the code, never on text. */
class ProtocolViolation(val code: String, message: String) : Exception(message)

/**
 * The five content types the backend accepts, and the extension each one owns.
 * The extension is derived from the type, never from the file name (§2, §8).
 */
object Mime {
    private val extensionByType = linkedMapOf(
        "image/jpeg" to "jpg",
        "image/png" to "png",
        "image/webp" to "webp",
        "image/heic" to "heic",
        "image/heif" to "heif",
        "video/mp4" to "mp4",
        "video/3gpp" to "3gp",
        "video/webm" to "webm",
        "video/quicktime" to "mov",
    )

    val supported: Set<String> get() = extensionByType.keys

    fun isSupported(mimeType: String?): Boolean = mimeType != null && mimeType in extensionByType

    fun extensionOf(mimeType: String): String =
        extensionByType[mimeType]
            ?: throw ProtocolViolation("E_UNSUPPORTED_MIME", "unsupported mime type: $mimeType")

    /**
     * What MediaStore said, corrected against the file name when it said nothing
     * usable. A hint is only trusted when it is one of the five types; the file
     * name is a fallback, and JPEG is the last resort because a gallery row
     * without either is almost always a JPEG.
     */
    fun fromHint(mimeTypeHint: String?, fileName: String?): String {
        val hint = mimeTypeHint?.lowercase()?.substringBefore(';')?.trim()
        if (isSupported(hint)) return hint!!

        return when (fileName?.substringAfterLast('.', "")?.lowercase()) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            "heic" -> "image/heic"
            "heif" -> "image/heif"
            "mp4" -> "video/mp4"
            "3gp" -> "video/3gpp"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            else -> "image/jpeg"
        }
    }
}

/**
 * The pure half of the protocol: identity, hashing and the state machine.
 * Everything here is deterministic and network-free, which is what lets the
 * shared vectors replay it directly.
 */
object Protocol {
    private val HASH = Regex("^[0-9a-f]{64}$")
    private val OWNER = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

    /**
     * `{owner}/{hash[0..1]}/{hash}.{ext}` — a pure function of owner, bytes and
     * type (§2, I4). Invalid input throws; it is never silently repaired.
     */
    fun objectKey(ownerId: String, contentHash: String, mimeType: String): String {
        if (!OWNER.matches(ownerId)) {
            throw ProtocolViolation("E_BAD_OWNER", "owner id is not a lowercase uuid: $ownerId")
        }
        if (!HASH.matches(contentHash)) {
            throw ProtocolViolation("E_BAD_HASH", "content hash is not 64 lowercase hex chars: $contentHash")
        }
        return "$ownerId/${contentHash.substring(0, 2)}/${contentHash}.${Mime.extensionOf(mimeType)}"
    }

    fun requireSize(byteSize: Long) {
        if (byteSize < 1 || byteSize > MAX_BYTE_SIZE) {
            throw ProtocolViolation("E_TOO_LARGE", "byte_size $byteSize is outside 1..$MAX_BYTE_SIZE")
        }
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toLowerHex()

    /** Streams the digest: a photo is read once and never held in memory. */
    fun sha256Hex(stream: InputStream, bufferSize: Int = 64 * 1024): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(bufferSize)
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            if (read > 0) digest.update(buffer, 0, read)
        }
        return digest.digest().toLowerHex()
    }

    /**
     * The §3 ladder. A same-state change is an idempotent re-assert, allowed
     * for the actor who owns that state, except on the terminal tombstone.
     */
    fun isTransitionAllowed(from: String, to: String, actor: Actor): Boolean = when {
        from == "purged" -> false
        from == "pending" && to == "pending" -> actor == Actor.PRODUCER
        from == "pending" && to == "uploaded" -> actor == Actor.PRODUCER
        // The abandoned rule: either side may retire a row whose bytes never arrived.
        from == "pending" && to == "purged" -> true
        from == "uploaded" && to == "uploaded" -> actor == Actor.PRODUCER
        from == "uploaded" && to == "downloaded" -> actor == Actor.CONSUMER
        from == "downloaded" && to == "downloaded" -> actor == Actor.CONSUMER
        from == "downloaded" && to == "purged" -> actor == Actor.CONSUMER
        else -> false
    }

    fun requireTransition(from: String, to: String, actor: Actor) {
        if (!isTransitionAllowed(from, to, actor)) {
            throw ProtocolViolation("E_STATE", "$actor may not move a row from $from to $to")
        }
    }

    private fun ByteArray.toLowerHex(): String {
        val out = CharArray(size * 2)
        val digits = "0123456789abcdef"
        for (i in indices) {
            val value = this[i].toInt() and 0xff
            out[i * 2] = digits[value ushr 4]
            out[i * 2 + 1] = digits[value and 0x0f]
        }
        return String(out)
    }
}

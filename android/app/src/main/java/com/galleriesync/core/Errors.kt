package com.galleriesync.core

import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** The shared codes from docs/PROTOCOL.md §7. One failure, one code, one decision. */
object ErrorCodes {
    const val UNREACHABLE = "E_UNREACHABLE"
    const val PROJECT_PAUSED = "E_PROJECT_PAUSED"
    const val AUTH_EXPIRED = "E_AUTH_EXPIRED"
    const val AUTH_INVALID = "E_AUTH_INVALID"
    const val AUTH_MISSING = "E_AUTH_MISSING"
    const val FORBIDDEN = "E_FORBIDDEN"
    const val CONFLICT = "E_CONFLICT"
    const val TOO_LARGE = "E_TOO_LARGE"
    const val STORAGE_QUOTA = "E_STORAGE_QUOTA"
    const val RATE_LIMITED = "E_RATE_LIMITED"
    const val NOT_FOUND = "E_NOT_FOUND"
    const val HASH_MISMATCH = "E_HASH_MISMATCH"
    const val STATE = "E_STATE"
    const val SCHEMA = "E_SCHEMA"
    const val SERVER = "E_SERVER"
    const val UNKNOWN = "E_UNKNOWN"

    /** Local-only codes: a configuration problem, and a backend that is merely unreachable. */
    const val CONFIG = "E_CONFIG"
}

/** What a caller does with a failure: retry it, repair from the row, or stop. */
data class ErrorInfo(
    val code: String,
    val retryable: Boolean,
    val action: String,
    val maybePaused: Boolean = false,
    val retryAfterMs: Long? = null,
)

/** A failure that carries its shared code, so callers branch on the code and never on text. */
class StoreFailure(
    val info: ErrorInfo,
    val status: Int? = null,
    val detail: String? = null,
) : Exception(
    buildString {
        append(info.code)
        if (status != null) append(" (HTTP ").append(status).append(')')
        if (!detail.isNullOrEmpty()) append(": ").append(detail)
    },
)

/**
 * The executable §7 table. The order of the tests is the order of the table:
 * the first match wins, and `shared/testvectors/errors.json` holds this to it.
 */
object ErrorClassifier {

    private val transport = Regex(
        "^(ENOTFOUND|EAI_AGAIN|ENETUNREACH|EHOSTUNREACH|ECONNREFUSED|ECONNRESET|ETIMEDOUT|EPIPE|UND_ERR_).*$",
    )

    private val schema = Regex(
        "pgrst20[45]|42703|schema cache|column .* does not exist|relation .* does not exist",
    )

    fun classify(
        status: Int? = null,
        body: String? = null,
        transportCode: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): ErrorInfo {
        val text = body.orEmpty()
        val lower = text.lowercase()

        if (!transportCode.isNullOrEmpty() && transport.matches(transportCode)) {
            // A dead hostname is also exactly how a paused Free project looks.
            return ErrorInfo(ErrorCodes.UNREACHABLE, retryable = true, action = "retry", maybePaused = true)
        }

        if (status == 540) {
            return ErrorInfo(ErrorCodes.PROJECT_PAUSED, retryable = true, action = "resume-project", maybePaused = true)
        }

        if (schema.containsMatchIn(lower)) {
            return ErrorInfo(ErrorCodes.SCHEMA, retryable = false, action = "migrate")
        }

        // The server's own schema refused the row or the object type: a check
        // constraint (23514) or a storage MIME refusal (415) means the project
        // is behind this client, exactly like a missing column.
        if (status == 415 || lower.contains("23514")) {
            return ErrorInfo(ErrorCodes.SCHEMA, retryable = false, action = "migrate")
        }

        if (status == 401) {
            if (lower.contains("expired")) {
                return ErrorInfo(ErrorCodes.AUTH_EXPIRED, retryable = true, action = "refresh-then-retry")
            }
            if (lower.contains("missing") || lower.contains("no api key") || lower.contains("api key")) {
                return ErrorInfo(ErrorCodes.AUTH_MISSING, retryable = false, action = "fail")
            }
            return ErrorInfo(ErrorCodes.AUTH_INVALID, retryable = false, action = "fail")
        }

        if (status == 403 || lower.contains("42501") || lower.contains("row-level security")) {
            return ErrorInfo(ErrorCodes.FORBIDDEN, retryable = false, action = "fail")
        }

        // Before the 413 branch: a quota refusal is also an HTTP 413.
        if (lower.contains("storage limit") || lower.contains("quota")) {
            return ErrorInfo(ErrorCodes.STORAGE_QUOTA, retryable = false, action = "fail")
        }

        if (status == 413 || lower.contains("maximum allowed size") || lower.contains("payload too large")) {
            return ErrorInfo(ErrorCodes.TOO_LARGE, retryable = false, action = "fail")
        }

        if (status == 429) {
            return ErrorInfo(ErrorCodes.RATE_LIMITED, retryable = true, action = "retry", retryAfterMs = retryAfterOf(headers))
        }

        if (lower.contains("23505") || lower.contains("duplicate key value")) {
            return ErrorInfo(ErrorCodes.CONFLICT, retryable = false, action = "duplicate")
        }

        if (status == 404) return ErrorInfo(ErrorCodes.NOT_FOUND, retryable = false, action = "repair")
        if (status == 409) return ErrorInfo(ErrorCodes.CONFLICT, retryable = false, action = "duplicate")

        if (lower.contains("22000") || lower.contains("illegal transition")) {
            return ErrorInfo(ErrorCodes.STATE, retryable = false, action = "repair")
        }

        if (status != null && status >= 500) {
            return ErrorInfo(ErrorCodes.SERVER, retryable = true, action = "retry", retryAfterMs = retryAfterOf(headers))
        }

        return ErrorInfo(ErrorCodes.UNKNOWN, retryable = false, action = "fail")
    }

    /** The ERR_* style token the shared table expects, from whatever the network threw. */
    fun transportCodeOf(throwable: Throwable?): String? = when (throwable) {
        null -> null
        is UnknownHostException -> "ENOTFOUND"
        is ConnectException -> "ECONNREFUSED"
        is SocketTimeoutException -> "ETIMEDOUT"
        is NoRouteToHostException -> "EHOSTUNREACH"
        is IOException -> "ECONNRESET"
        else -> transportCodeOf(throwable.cause)
    }

    /** `Retry-After` is either a number of seconds or an HTTP date. */
    fun retryAfterOf(headers: Map<String, String>): Long? {
        val raw = headers.entries
            .firstOrNull { it.key.equals("retry-after", ignoreCase = true) }
            ?.value
        if (raw.isNullOrBlank()) return null

        raw.trim().toDoubleOrNull()?.let { seconds -> return (seconds * 1000).toLong().coerceAtLeast(0) }

        return runCatching {
            val at = ZonedDateTime.parse(raw.trim(), DateTimeFormatter.RFC_1123_DATE_TIME)
            (at.toInstant().toEpochMilli() - System.currentTimeMillis()).coerceAtLeast(0)
        }.getOrNull()
    }

    /** Capped exponential backoff with jitter; a `Retry-After` always wins (§7). */
    fun backoffMs(attempt: Int, retryAfterMs: Long? = null): Long {
        if (retryAfterMs != null) return retryAfterMs
        val capped = minOf(300_000.0, 1_000.0 * Math.pow(2.0, (attempt - 1).coerceAtLeast(0).toDouble()))
        val jitter = 0.8 + (Math.random() * 0.4)
        return Math.round(capped * jitter)
    }
}

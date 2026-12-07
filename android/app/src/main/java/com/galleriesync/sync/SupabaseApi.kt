package com.galleriesync.sync

import com.galleriesync.core.AuthSession
import com.galleriesync.core.ErrorClassifier
import com.galleriesync.core.ErrorCodes
import com.galleriesync.core.ErrorInfo
import com.galleriesync.core.NewPhoto
import com.galleriesync.core.PhotoRow
import com.galleriesync.core.StoreFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.source
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * The phone's side of docs/PROTOCOL.md §4 and §5, over plain REST with no SDK.
 * Every failure becomes a [StoreFailure] carrying its shared §7 code, so
 * callers branch on the code and never parse error text.
 */
class SupabaseApi(
    projectUrl: String,
    private val apiKey: String,
    private val client: OkHttpClient = defaultClient(),
    private val json: Json = Json { ignoreUnknownKeys = true; explicitNulls = false },
) : AutoCloseable {

    private val base = projectUrl.trim().trimEnd('/')

    init {
        requirePublishableKey()
    }

    /**
     * Refuses a key that bypasses RLS (§4). Shipping one would hand every
     * user's photos to anyone who opens the app's settings, so this is a hard
     * stop, not a warning.
     */
    private fun requirePublishableKey() {
        if (apiKey.startsWith("sb_secret_", ignoreCase = true)) {
            throw StoreFailure(
                ErrorInfo(ErrorCodes.CONFIG, retryable = false, action = "fail"),
                detail = "that is an sb_secret_ key; clients use the publishable key (sb_publishable_…)",
            )
        }
        if (jwtRole(apiKey) == "service_role") {
            throw StoreFailure(
                ErrorInfo(ErrorCodes.CONFIG, retryable = false, action = "fail"),
                detail = "that is a service_role key; refusing to run with a key that bypasses RLS",
            )
        }
    }

    // ------------------------------------------------------------------ session

    suspend fun signIn(email: String, password: String): AuthSession {
        val reply = call(
            Request.Builder()
                .url("$base/auth/v1/token?grant_type=password")
                .header("apikey", apiKey)
                .header("Content-Type", "application/json")
                .post(json.encodeToString(PasswordGrant.serializer(), PasswordGrant(email, password)).toRequestBody(JSON))
                .build(),
        )

        // 400 "Invalid login credentials" and 401 are the same answer here.
        if (reply.code == 400 || reply.code == 401) throw authInvalid(reply)
        return reply.require(200).toSession()
    }

    suspend fun refresh(refreshToken: String): AuthSession {
        val reply = call(
            Request.Builder()
                .url("$base/auth/v1/token?grant_type=refresh_token")
                .header("apikey", apiKey)
                .header("Content-Type", "application/json")
                .post(json.encodeToString(RefreshGrant.serializer(), RefreshGrant(refreshToken)).toRequestBody(JSON))
                .build(),
        )

        if (reply.code == 400 || reply.code == 401) throw authInvalid(reply)
        return reply.require(200).toSession()
    }

    /** §5.10: a real, tiny, authenticated database request that keeps a Free project awake. */
    suspend fun keepAlive(session: AuthSession) {
        call(authed("$base/rest/v1/photos?select=id&limit=1", session).get().build()).require(200)
    }

    // --------------------------------------------------------------------- rows

    /**
     * §5.1. Returns the row this attempt created, or null when `(owner, hash)`
     * already existed - a duplicate is the success path. The caller resolves
     * null with [findByHash] to learn the existing row's id.
     */
    suspend fun createRow(session: AuthSession, photo: NewPhoto): PhotoRow? {
        val reply = call(
            authed("$base/rest/v1/photos", session)
                .header("Prefer", "return=representation,resolution=ignore-duplicates")
                .header("Content-Type", "application/json")
                .post(json.encodeToString(NewPhoto.serializer(), photo).toRequestBody(JSON))
                .build(),
        )

        if (reply.code == 409) return null

        // 201 with an empty array is the other shape of "already there" (§5.1).
        reply.require(200, 201)
        return json.decodeFromString(ListSerializer(PhotoRow.serializer()), reply.body).firstOrNull()
    }

    /** The row for one hash, used to recover the id of a photo queued by an earlier attempt. */
    suspend fun findByHash(session: AuthSession, contentHash: String): PhotoRow? {
        val reply = call(
            authed("$base/rest/v1/photos?content_hash=eq.$contentHash&select=$COLUMNS&limit=1", session)
                .get().build(),
        )
        reply.require(200)
        return json.decodeFromString(ListSerializer(PhotoRow.serializer()), reply.body).firstOrNull()
    }

    /** §5.3. The `state=eq.pending` filter is the compare-and-set; `[]` means someone beat us. */
    suspend fun markUploaded(session: AuthSession, id: String): Boolean {
        val reply = call(
            authed("$base/rest/v1/photos?id=eq.$id&state=eq.pending", session)
                .header("Prefer", "return=representation")
                .header("Content-Type", "application/json")
                .patch("""{"state":"uploaded"}""".toRequestBody(JSON))
                .build(),
        )
        reply.require(200)
        return json.decodeFromString(ListSerializer(PhotoRow.serializer()), reply.body).isNotEmpty()
    }

    /** §5.4, oldest first. */
    suspend fun listByState(session: AuthSession, state: String, limit: Int = 20): List<PhotoRow> {
        val reply = call(
            authed(
                "$base/rest/v1/photos?state=eq.$state&select=$COLUMNS&order=created_at.asc&limit=$limit",
                session,
            ).get().build(),
        )
        reply.require(200)
        return json.decodeFromString(ListSerializer(PhotoRow.serializer()), reply.body)
    }

    /**
     * Bytes held in the bucket: the sum over every row that still has an object.
     * PostgREST caps a response at 1000 rows by default, which is far above a
     * 1 GB buffer of normal photos; the caller treats the answer as a floor.
     */
    suspend fun usageBytes(session: AuthSession): Long {
        val reply = call(
            authed("$base/rest/v1/photos?select=byte_size&state=neq.purged&limit=1000", session)
                .get().build(),
        )
        reply.require(200)
        val rows = json.decodeFromString(ListSerializer(UsageRow.serializer()), reply.body)
        return rows.sumOf { it.byteSize }
    }

    /** Which of these hashes are already tombstones; used to settle rows the laptop has purged. */
    suspend fun purgedHashes(session: AuthSession, hashes: List<String>): Set<String> {
        if (hashes.isEmpty()) return emptySet()
        val quoted = hashes.joinToString(",") { "\"$it\"" }
        val reply = call(
            authed(
                "$base/rest/v1/photos?state=eq.purged&select=content_hash&content_hash=in.($quoted)",
                session,
            ).get().build(),
        )
        reply.require(200)
        return json.decodeFromString(ListSerializer(HashRow.serializer()), reply.body)
            .map { it.contentHash }
            .toSet()
    }

    /** §5.11 tombstone hygiene; the server caps retention at 30 days minimum anyway. */
    suspend fun pruneTombstones(session: AuthSession, retentionDays: Int = 365): Int {
        val reply = call(
            authed("$base/rest/v1/rpc/prune_purged_tombstones", session)
                .header("Content-Type", "application/json")
                .post("""{"retention_days":$retentionDays}""".toRequestBody(JSON))
                .build(),
        )
        reply.require(200)
        return reply.body.trim().toIntOrNull() ?: 0
    }

    // ------------------------------------------------------------------ objects

    /**
     * §5.2 raw path. `x-upsert` is safe because the key is the content hash:
     * overwriting writes identical bytes. The body streams the photo, so even a
     * 50 MiB file never sits in memory.
     */
    suspend fun uploadObject(
        session: AuthSession,
        objectKey: String,
        open: () -> InputStream,
        byteSize: Long,
        mimeType: String,
    ) {
        val body = object : RequestBody() {
            override fun contentType() = mimeType.toMediaType()
            override fun contentLength() = byteSize

            override fun writeTo(sink: BufferedSink) {
                open().use { stream -> stream.source().use { sink.writeAll(it) } }
            }
        }

        val reply = call(
            authed("$base/storage/v1/object/photos/$objectKey", session)
                .header("x-upsert", "true")
                .post(body)
                .build(),
        )
        reply.require(200)
    }

    /**
     * §5.2 resumable. Opens the upload and returns the `Location` to PATCH
     * chunks into. Protocol state does not change here: the row becomes
     * `uploaded` only once the whole object exists.
     */
    suspend fun startResumable(
        session: AuthSession,
        objectKey: String,
        byteSize: Long,
        mimeType: String,
    ): String {
        val metadata = listOf(
            "bucketName" to BUCKET,
            "objectName" to objectKey,
            "contentType" to mimeType,
        ).joinToString(",") { (name, value) -> "$name ${base64(value)}" }

        val reply = call(
            authed("$base/storage/v1/upload/resumable", session)
                .header("tus-resumable", "1.0.0")
                .header("upload-length", byteSize.toString())
                .header("upload-metadata", metadata)
                .header("x-upsert", "true")
                .post(EMPTY)
                .build(),
        )
        reply.require(200, 201)

        val location = reply.header("location")
            ?: throw StoreFailure(
                ErrorInfo(ErrorCodes.SERVER, retryable = true, action = "retry"),
                status = reply.code,
                detail = "the resumable upload reply carried no Location header",
            )
        return if (location.startsWith("http")) location else base + location
    }

    /** Sends one chunk at [offset]; returns the offset the server now holds. */
    suspend fun sendChunk(
        session: AuthSession,
        location: String,
        offset: Long,
        bytes: ByteArray,
    ): Long {
        val reply = call(
            authed(location, session)
                .header("tus-resumable", "1.0.0")
                .header("upload-offset", offset.toString())
                .header("Content-Type", "application/offset+octet-stream")
                .patch(bytes.toRequestBody(OCTET))
                .build(),
        )
        if (reply.code != 200 && reply.code != 204) throw reply.toFailure()
        return reply.header("upload-offset")?.toLongOrNull() ?: (offset + bytes.size)
    }

    /** How far a resumable upload got, or null when the server no longer knows it. */
    suspend fun resumableOffset(session: AuthSession, location: String): Long? {
        val reply = call(authed(location, session).header("tus-resumable", "1.0.0").head().build())
        return when (reply.code) {
            200, 204 -> reply.header("upload-offset")?.toLongOrNull() ?: 0L
            404, 410 -> null
            else -> throw reply.toFailure()
        }
    }

    /**
     * §5.6 with the size: the object's `content-length`, or null when it is
     * absent. A crash between "bytes up" and "marked uploaded" is repaired by
     * this answer alone, so it is checked before every upload attempt.
     */
    suspend fun objectSize(session: AuthSession, objectKey: String): Long? {
        val reply = call(authed("$base/storage/v1/object/photos/$objectKey", session).head().build())
        return when (reply.code) {
            200, 206 -> reply.header("content-length")?.trim()?.toLongOrNull()
            400, 404 -> null
            else -> throw reply.toFailure()
        }
    }

    /** §5.8. 400/404 mean the object is already gone, which is success. */
    suspend fun deleteObject(session: AuthSession, objectKey: String) {
        val reply = call(authed("$base/storage/v1/object/photos/$objectKey", session).delete().build())
        if (reply.code in setOf(200, 204, 400, 404)) return
        throw reply.toFailure()
    }

    override fun close() = client.dispatcher.executorService.shutdown()

    // ----------------------------------------------------------------- plumbing

    private fun authed(url: String, session: AuthSession): Request.Builder =
        Request.Builder()
            .url(url)
            .header("apikey", apiKey)
            .header("Authorization", "Bearer ${session.accessToken}")

    private suspend fun call(request: Request): Reply = withContext(Dispatchers.IO) {
        try {
            client.newCall(request).execute().use { response ->
                Reply(
                    code = response.code,
                    body = response.body.string(),
                    headers = response.headers.toMultimap()
                        .mapValues { entry -> entry.value.firstOrNull().orEmpty() },
                )
            }
        } catch (io: IOException) {
            throw StoreFailure(
                ErrorClassifier.classify(transportCode = ErrorClassifier.transportCodeOf(io)),
                detail = io.message,
            )
        }
    }

    private fun Reply.require(vararg codes: Int): Reply {
        if (code in codes) return this
        throw toFailure()
    }

    private fun Reply.toFailure(): StoreFailure =
        StoreFailure(ErrorClassifier.classify(code, body, headers = headers), status = code, detail = body.take(300))

    private fun Reply.toSession(): AuthSession {
        val token = json.decodeFromString(TokenResponse.serializer(), body)
        if (token.accessToken.isBlank() || token.user?.id.isNullOrBlank()) {
            throw StoreFailure(
                ErrorInfo(ErrorCodes.AUTH_INVALID, retryable = false, action = "fail"),
                status = code,
                detail = "the token response had no access token or user id",
            )
        }
        return AuthSession(
            accessToken = token.accessToken,
            refreshToken = token.refreshToken,
            userId = token.user.id,
            expiresAtMs = System.currentTimeMillis() + token.expiresIn * 1000,
        )
    }

    private fun authInvalid(reply: Reply) = StoreFailure(
        ErrorInfo(ErrorCodes.AUTH_INVALID, retryable = false, action = "fail"),
        status = reply.code,
        detail = reply.body.take(200),
    )

    private data class Reply(val code: Int, val body: String, val headers: Map<String, String>) {
        /** HTTP header names are case-insensitive; a plain map is not. */
        fun header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    }

    @Serializable
    private data class PasswordGrant(val email: String, val password: String)

    @Serializable
    private data class RefreshGrant(@SerialName("refresh_token") val refreshToken: String)

    @Serializable
    private data class TokenUser(val id: String = "")

    @Serializable
    private data class TokenResponse(
        @SerialName("access_token") val accessToken: String = "",
        @SerialName("refresh_token") val refreshToken: String = "",
        @SerialName("expires_in") val expiresIn: Long = 3600,
        val user: TokenUser? = null,
    )

    @Serializable
    private data class UsageRow(@SerialName("byte_size") val byteSize: Long)

    @Serializable
    private data class HashRow(@SerialName("content_hash") val contentHash: String)

    private companion object {
        const val BUCKET = "photos"
        const val COLUMNS =
            "id,content_hash,byte_size,mime_type,object_key,original_filename,captured_at,created_at,state"

        val JSON = "application/json".toMediaType()
        val OCTET = "application/offset+octet-stream".toMediaType()
        val EMPTY = ByteArray(0).toRequestBody(null)

        // java.util.Base64, not android.util.Base64: the same code then runs in a
        // plain JVM unit test, and minSdk 26 is exactly where this API exists.
        fun base64(value: String): String =
            java.util.Base64.getEncoder().encodeToString(value.toByteArray(StandardCharsets.UTF_8))

        fun defaultClient() = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .build()

        /** Reads `role` out of a JWT payload without validating it: a misuse check, not auth. */
        fun jwtRole(key: String): String? {
            if (key.count { it == '.' } != 2) return null
            return runCatching {
                val payload = key.split('.')[1]
                val decoded = String(
                    java.util.Base64.getUrlDecoder()
                        .decode(payload.padEnd((payload.length + 3) / 4 * 4, '=')),
                    StandardCharsets.UTF_8,
                )
                Regex("\"role\"\\s*:\\s*\"([^\"]+)\"").find(decoded)?.groupValues?.get(1)
            }.getOrNull()
        }
    }
}

package com.galleriesync.sync

import com.galleriesync.core.AuthSession
import com.galleriesync.core.ErrorCodes
import com.galleriesync.core.NewPhoto
import com.galleriesync.core.StoreFailure
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.ServerSocket
import java.util.Base64
import kotlin.concurrent.thread

/**
 * The wire shapes of §5, one test per shape, against a real HTTP stack. These
 * are the tests the device cannot run cheaply and the fake backend cannot
 * prove: exact paths, headers, bodies and the status-to-code mapping.
 */
class SupabaseApiTest {

    private lateinit var server: MockWebServer
    private lateinit var api: SupabaseApi

    private val owner = "0b7b1f4e-9a3c-4e6b-8f2d-1c5a7e9b0d31"
    private val hash = "ef3dba5c3bdd36aca927ea308698337ea2caa98af1c3dd94c3e6baa53a1a1498"
    private val session = AuthSession("access-token", "refresh-token", owner, Long.MAX_VALUE)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = SupabaseApi(server.url("/").toString(), "sb_publishable_test")
    }

    @After
    fun tearDown() {
        api.close()
        server.close()
    }

    private fun enqueue(code: Int, body: String = "", headers: Map<String, String> = emptyMap()) {
        val builder = MockResponse.Builder().code(code).body(body)
        headers.forEach { (name, value) -> builder.addHeader(name, value) }
        server.enqueue(builder.build())
    }

    private fun row(state: String = "pending") = """
        {"id":"11111111-2222-3333-4444-555555555555","content_hash":"$hash","byte_size":1234,
         "mime_type":"image/jpeg","object_key":"$owner/ef/$hash.jpg","original_filename":"IMG_1.jpg",
         "created_at":"2026-12-04T10:15:00Z","state":"$state"}
    """.trimIndent()

    @Test
    fun `sign in parses the session and sends the key as apikey only`() = runBlocking {
        enqueue(
            200,
            """{"access_token":"a","refresh_token":"r","expires_in":3600,"user":{"id":"$owner"}}""",
        )

        val result = api.signIn("user@example.com", "hunter2")
        assertEquals("a", result.accessToken)
        assertEquals("r", result.refreshToken)
        assertEquals(owner, result.userId)
        assertTrue(result.expiresAtMs > System.currentTimeMillis())

        val request = server.takeRequest()
        assertEquals("/auth/v1/token?grant_type=password", request.target)
        assertEquals("sb_publishable_test", request.headers["apikey"])
        assertNull(request.headers["Authorization"])
        assertTrue(request.body!!.utf8().contains("user@example.com"))
    }

    @Test
    fun `a refused password is auth-invalid, not a retry`() = runBlocking {
        enqueue(400, """{"error":"invalid_grant","error_description":"Invalid login credentials"}""")
        try {
            api.signIn("user@example.com", "wrong")
            fail("should have thrown")
        } catch (failure: StoreFailure) {
            assertEquals(ErrorCodes.AUTH_INVALID, failure.info.code)
            assertFalse(failure.info.retryable)
        }
    }

    @Test
    fun `refresh rotates the tokens`() = runBlocking {
        enqueue(200, """{"access_token":"a2","refresh_token":"r2","expires_in":3600,"user":{"id":"$owner"}}""")
        val renewed = api.refresh("r1")
        assertEquals("a2", renewed.accessToken)
        assertEquals("r2", renewed.refreshToken)
        assertTrue(server.takeRequest().body!!.utf8().contains("r1"))
    }

    @Test
    fun `creating a row returns it, and a duplicate is null`() = runBlocking {
        enqueue(201, "[${row()}]")
        val created = api.createRow(session, newPhoto())
        assertEquals("11111111-2222-3333-4444-555555555555", created?.id)

        val insert = server.takeRequest()
        assertEquals("POST", insert.method)
        assertEquals("/rest/v1/photos", insert.target)
        assertEquals("Bearer access-token", insert.headers["Authorization"])
        assertTrue(insert.headers["Prefer"]!!.contains("ignore-duplicates"))
        assertTrue(insert.body!!.utf8().contains("\"state\"").not())

        enqueue(201, "[]")
        assertNull(api.createRow(session, newPhoto()))

        enqueue(409, """{"code":"23505"}""")
        assertNull(api.createRow(session, newPhoto()))
    }

    @Test
    fun `mark uploaded is a compare-and-set on pending`() = runBlocking {
        enqueue(200, "[${row("uploaded")}]")
        assertTrue(api.markUploaded(session, "11111111-2222-3333-4444-555555555555"))

        val request = server.takeRequest()
        assertEquals("PATCH", request.method)
        assertEquals("/rest/v1/photos?id=eq.11111111-2222-3333-4444-555555555555&state=eq.pending", request.target)
        assertEquals("""{"state":"uploaded"}""", request.body!!.utf8())

        enqueue(200, "[]")
        assertFalse(api.markUploaded(session, "11111111-2222-3333-4444-555555555555"))
    }

    @Test
    fun `object head returns the size, and absence is null`() = runBlocking {
        // A HEAD reply has headers but no body, and MockWebServer always writes
        // the body it was given, so a raw socket is the honest way to produce
        // "Content-Length without bytes".
        val listener = ServerSocket(0)
        val responder = thread(start = true) {
            listener.accept().use { socket ->
                val input = socket.getInputStream().bufferedReader()
                while (true) {
                    val line = input.readLine() ?: break
                    if (line.isEmpty()) break
                }
                socket.getOutputStream().apply {
                    write("HTTP/1.1 200 OK\r\nContent-Length: 4321\r\nConnection: close\r\n\r\n".toByteArray())
                    flush()
                }
            }
        }
        val raw = SupabaseApi("http://127.0.0.1:${listener.localPort}", "sb_publishable_test")
        try {
            assertEquals(4321L, raw.objectSize(session, "key"))
        } finally {
            raw.close()
            listener.close()
            responder.join(2000)
        }

        enqueue(404)
        assertNull(api.objectSize(session, "key"))
        assertEquals("HEAD", server.takeRequest().method)
    }

    @Test
    fun `raw upload streams the exact bytes with upsert`() = runBlocking {
        enqueue(200, """{"Key":"photos/x"}""")
        val bytes = ByteArray(10_000) { (it % 251).toByte() }

        api.uploadObject(session, "owner/ab/photo.jpg", { ByteArrayInputStream(bytes) }, bytes.size.toLong(), "image/jpeg")

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/storage/v1/object/photos/owner/ab/photo.jpg", request.target)
        assertEquals("true", request.headers["x-upsert"])
        assertEquals("image/jpeg", request.headers["Content-Type"])
        assertEquals(bytes.size.toLong(), request.bodySize)
        assertArrayEquals(bytes, request.body!!.toByteArray())
    }

    @Test
    fun `resumable start, chunk and offset follow TUS`() = runBlocking {
        enqueue(201, headers = mapOf("Location" to "/storage/v1/upload/resumable/abc"))
        val location = api.startResumable(session, "owner/ab/photo.jpg", 100L, "image/jpeg")
        assertTrue(location.endsWith("/storage/v1/upload/resumable/abc"))

        val start = server.takeRequest()
        assertEquals("POST", start.method)
        assertEquals("100", start.headers["upload-length"])
        assertTrue(start.headers["upload-metadata"]!!.contains("bucketName"))

        enqueue(204, headers = mapOf("Upload-Offset" to "50"))
        val offset = api.sendChunk(session, location, 0, ByteArray(50))
        assertEquals(50L, offset)

        val chunk = server.takeRequest()
        assertEquals("PATCH", chunk.method)
        assertEquals("0", chunk.headers["upload-offset"])
        assertEquals("application/offset+octet-stream", chunk.headers["Content-Type"])

        enqueue(200, headers = mapOf("Upload-Offset" to "50"))
        assertEquals(50L, api.resumableOffset(session, location))

        enqueue(404)
        assertNull(api.resumableOffset(session, location))
    }

    @Test
    fun `statuses become the shared codes`() = runBlocking {
        enqueue(540, """{"message":"Project paused"}""")
        expectCode(ErrorCodes.PROJECT_PAUSED) { api.keepAlive(session) }

        enqueue(401, """{"message":"JWT expired"}""")
        expectCode(ErrorCodes.AUTH_EXPIRED) { api.keepAlive(session) }

        enqueue(401, """{"message":"No API key found in request"}""")
        expectCode(ErrorCodes.AUTH_MISSING) { api.keepAlive(session) }

        enqueue(403, """{"code":"42501","message":"new row violates row-level security policy"}""")
        expectCode(ErrorCodes.FORBIDDEN) { api.keepAlive(session) }

        enqueue(429, headers = mapOf("Retry-After" to "2"))
        try {
            api.keepAlive(session)
            fail("should have thrown")
        } catch (failure: StoreFailure) {
            assertEquals(ErrorCodes.RATE_LIMITED, failure.info.code)
            assertEquals(2000L, failure.info.retryAfterMs)
        }

        enqueue(500)
        expectCode(ErrorCodes.SERVER) { api.keepAlive(session) }
    }

    @Test
    fun `usage sums the rows that still have objects`() = runBlocking {
        enqueue(200, """[{"byte_size":100},{"byte_size":250}]""")
        assertEquals(350L, api.usageBytes(session))
        assertEquals("/rest/v1/photos?select=byte_size&state=neq.purged&limit=1000", server.takeRequest().target)
    }

    @Test
    fun `purged hashes are looked up in one query`() = runBlocking {
        val other = "ad7facb2586fc6e966c004d7d1d16b024f5805ff7cb47c7a85dabd8b48892ca7"
        enqueue(200, """[{"content_hash":"$hash"}]""")
        assertEquals(setOf(hash), api.purgedHashes(session, listOf(hash, other)))

        val target = server.takeRequest().target!!
        assertTrue(target.startsWith("/rest/v1/photos?state=eq.purged"))
        assertTrue(target.contains("content_hash=in.(%22$hash%22"))
    }

    @Test
    fun `a secret or service-role key is refused before any request`() {
        for (key in listOf("sb_secret_abc", serviceRoleJwt())) {
            try {
                SupabaseApi(server.url("/").toString(), key)
                fail("$key should be refused")
            } catch (failure: StoreFailure) {
                assertEquals(ErrorCodes.CONFIG, failure.info.code)
            }
        }
    }

    private suspend fun expectCode(code: String, block: suspend () -> Unit) {
        try {
            block()
            fail("expected $code")
        } catch (failure: StoreFailure) {
            assertEquals(code, failure.info.code)
        }
    }

    private fun newPhoto() = NewPhoto(
        contentHash = hash,
        byteSize = 1234,
        mimeType = "image/jpeg",
        objectKey = "$owner/ef/$hash.jpg",
        originalFilename = "IMG_1.jpg",
        capturedAt = "2026-12-04T10:15:00Z",
        deviceId = "samsung-m35",
    )

    private fun serviceRoleJwt(): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val header = encoder.encodeToString("""{"alg":"HS256"}""".toByteArray())
        val payload = encoder.encodeToString("""{"role":"service_role"}""".toByteArray())
        return "$header.$payload.signature"
    }
}

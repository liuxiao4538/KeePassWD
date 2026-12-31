package com.kunzisoft.keepass.webdav

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
class WebDavClientTest {

    private class MiniHttpServer(
        private val handler: (method: String, path: String, headers: Map<String, String>, body: ByteArray) -> Triple<Int, Map<String, String>, ByteArray>
    ) : AutoCloseable {
        private val serverSocket = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val port: Int = serverSocket.localPort
        private val executor = Executors.newCachedThreadPool()
        private var running = true

        init {
            executor.execute {
                while (running) {
                    try {
                        val socket = serverSocket.accept()
                        executor.execute { handle(socket) }
                    } catch (_: IOException) {
                        break
                    }
                }
            }
        }

        private fun handle(socket: Socket) {
            socket.use { s ->
                try {
                    val input = BufferedInputStream(s.getInputStream())
                    val output = BufferedOutputStream(s.getOutputStream())
                    val requestLine = readLine(input) ?: return
                    val parts = requestLine.split(' ')
                    val method = parts[0]
                    val path = parts.getOrNull(1) ?: "/"
                    val headers = mutableMapOf<String, String>()
                    while (true) {
                        val line = readLine(input) ?: break
                        if (line.isEmpty()) break
                        val idx = line.indexOf(':')
                        if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                    }
                    val length = headers["content-length"]?.toIntOrNull() ?: 0
                    val body = ByteArrayOutputStream()
                    while (body.size() < length) {
                        val chunk = ByteArray(minOf(8192, length - body.size()))
                        val read = input.read(chunk)
                        if (read <= 0) break
                        body.write(chunk, 0, read)
                    }
                    val (status, respHeaders, respBody) = handler(method, path, headers, body.toByteArray())
                    val reason = when (status) {
                        200 -> "OK"
                        207 -> "Multi-Status"
                        204 -> "No Content"
                        401 -> "Unauthorized"
                        404 -> "Not Found"
                        405 -> "Method Not Allowed"
                        412 -> "Precondition Failed"
                        else -> "Error"
                    }
                    output.write("HTTP/1.1 $status $reason\r\n".toByteArray())
                    output.write("Content-Length: ${respBody.size}\r\n".toByteArray())
                    output.write("Connection: close\r\n".toByteArray())
                    respHeaders.forEach { (k, v) -> output.write("$k: $v\r\n".toByteArray()) }
                    output.write("\r\n".toByteArray())
                    output.write(respBody)
                    output.flush()
                } catch (_: Exception) {
                    // client closed connection
                }
            }
        }

        private fun readLine(input: BufferedInputStream): String? {
            val out = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) return if (out.size() == 0) null else out.toString("UTF-8")
                if (b == '\n'.code) return out.toString("UTF-8").trimEnd('\r')
                out.write(b)
            }
        }

        override fun close() {
            running = false
            serverSocket.close()
            executor.shutdownNow()
        }
    }

    private class Server(
        val http: MiniHttpServer,
        val url: String,
        val store: AtomicReference<ByteArray>,
        val etag: AtomicReference<String>
    ) {
        fun close() = http.close()
    }

    private fun startServer(
        auth: String = "Basic",
        initial: ByteArray = "vault-v1".toByteArray(),
        etagValue: String = "\"etag-1\""
    ): Server {
        val store = AtomicReference(initial)
        val etag = AtomicReference(etagValue)
        val http = MiniHttpServer { method, path, headers, body ->
            if (path != "/dav/vault.kdbx") {
                Triple(404, emptyMap(), ByteArray(0))
            } else {
                val authHeader = headers["authorization"]
                if (auth == "Digest") {
                    val challenge = "Digest realm=\"test\", nonce=\"abcdef123456\", qop=\"auth\", algorithm=MD5"
                    if (authHeader == null || !authHeader.startsWith("Digest ")) {
                        Triple(401, mapOf("WWW-Authenticate" to challenge), ByteArray(0))
                    } else {
                        val params = parseHeaderParams(authHeader.removePrefix("Digest "))
                        val ha1 = md5("user:test:pass")
                        val ha2 = md5("$method:/dav/vault.kdbx")
                        val expected = md5("$ha1:abcdef123456:${params["nc"]}:${params["cnonce"]}:auth:$ha2")
                        if (params["response"] != expected) {
                            Triple(401, mapOf("WWW-Authenticate" to challenge), ByteArray(0))
                        } else {
                            handleFile(method, headers, body, store, etag)
                        }
                    }
                } else {
                    val expected = "Basic " + java.util.Base64.getEncoder().encodeToString("user:pass".toByteArray())
                    if (authHeader != expected) {
                        Triple(401, mapOf("WWW-Authenticate" to "Basic realm=\"test\""), ByteArray(0))
                    } else {
                        handleFile(method, headers, body, store, etag)
                    }
                }
            }
        }
        return Server(http, "http://127.0.0.1:${http.port}/dav/vault.kdbx", store, etag)
    }

    private fun handleFile(
        method: String,
        headers: Map<String, String>,
        body: ByteArray,
        store: AtomicReference<ByteArray>,
        etag: AtomicReference<String>
    ): Triple<Int, Map<String, String>, ByteArray> = when (method) {
        "HEAD" -> Triple(200, mapOf("ETag" to etag.get()), ByteArray(0))
        "GET" -> Triple(200, mapOf("ETag" to etag.get()), store.get())
        "PUT" -> {
            val ifMatch = headers["if-match"]
            val ifNoneMatch = headers["if-none-match"]
            val conflict = (ifMatch != null && ifMatch.trim() != etag.get().trim()) ||
                (ifNoneMatch == "*" && store.get().isNotEmpty())
            if (conflict) {
                Triple(412, emptyMap(), ByteArray(0))
            } else {
                store.set(body)
                etag.set("\"etag-${body.size}\"")
                Triple(204, mapOf("ETag" to etag.get()), ByteArray(0))
            }
        }
        else -> Triple(405, emptyMap(), ByteArray(0))
    }

    private fun config(url: String) = WebDavConfig(
        baseUrl = url.substringBeforeLast('/'),
        username = "user",
        password = "pass",
        allowHttp = true
    )

    @Test
    fun basicGetReadsBytesAndEtag() {
        val s = startServer()
        try {
            val response = WebDavClient(config(s.url)).get(s.url)
            assertArrayEquals("vault-v1".toByteArray(), response.bytes)
            assertEquals("\"etag-1\"", response.etag)
        } finally {
            s.close()
        }
    }

    @Test
    fun conditionalPutEnforcesEtag() {
        val s = startServer()
        try {
            val client = WebDavClient(config(s.url))
            assertThrows(WebDavConflictException::class.java) {
                client.put(s.url, "new".toByteArray(), "\"stale\"")
            }
            assertArrayEquals("vault-v1".toByteArray(), s.store.get())

            val newETag = client.put(s.url, "new".toByteArray(), "\"etag-1\"")
            assertEquals("\"etag-3\"", newETag)
            assertArrayEquals("new".toByteArray(), s.store.get())

            assertThrows(WebDavConflictException::class.java) {
                client.put(s.url, "other".toByteArray(), null)
            }
        } finally {
            s.close()
        }
    }

    @Test
    fun conditionalPutSupportsUnquotedOpaqueEtag() {
        // 坚果云 emits opaque unquoted ETags and rejects quoted If-Match with HTTP 412.
        val s = startServer(etagValue = "mnQfsMdNOq7QjYgb2YovoQ")
        try {
            val client = WebDavClient(config(s.url))
            assertThrows(WebDavConflictException::class.java) {
                client.put(s.url, "new".toByteArray(), "stale-tag")
            }
            assertArrayEquals("vault-v1".toByteArray(), s.store.get())

            client.put(s.url, "new".toByteArray(), "mnQfsMdNOq7QjYgb2YovoQ")
            assertArrayEquals("new".toByteArray(), s.store.get())
        } finally {
            s.close()
        }
    }

    @Test
    fun digestAuthWorks() {
        val s = startServer(auth = "Digest")
        try {
            assertArrayEquals("vault-v1".toByteArray(), WebDavClient(config(s.url)).get(s.url).bytes)
        } finally {
            s.close()
        }
    }

    @Test
    fun missingFileThrowsNotFound() {
        val s = startServer()
        try {
            assertThrows(WebDavNotFoundException::class.java) {
                WebDavClient(config(s.url)).get(s.url.replace("vault.kdbx", "missing.kdbx"))
            }
        } finally {
            s.close()
        }
    }

    @Test
    fun webDavUriRoundTripAndTraversalGuard() {
        val uri = buildWebDavUri("default", "folder/My Passwords.kdbx")
        assertEquals("default", uri.webDavConfigId())
        assertEquals("folder/My Passwords.kdbx", uri.webDavRemotePath())
        val cfg = WebDavConfig(baseUrl = "https://dav.example.com/files/", allowHttp = false)
        assertEquals(
            "https://dav.example.com/files/folder/My%20Passwords.kdbx",
            cfg.resolveRemoteUrl(uri.webDavRemotePath())
        )
        assertThrows(IllegalArgumentException::class.java) {
            buildWebDavUri("default", "../secret.kdbx")
        }
    }

    @Test
    fun propfindListsDirectoriesAndDatabases() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:multistatus xmlns:d="DAV:">
              <d:response>
                <d:href>/dav/</d:href>
                <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat>
              </d:response>
              <d:response>
                <d:href>/dav/Sub%20Folder/</d:href>
                <d:propstat><d:prop>
                  <d:resourcetype><d:collection/></d:resourcetype>
                  <d:getlastmodified>Tue, 10 Jun 2025 10:00:00 GMT</d:getlastmodified>
                </d:prop></d:propstat>
              </d:response>
              <d:response>
                <d:href>/dav/My%20Passwords.kdbx</d:href>
                <d:propstat><d:prop>
                  <d:resourcetype/>
                  <d:getcontentlength>4096</d:getcontentlength>
                  <d:getetag>"etag-7"</d:getetag>
                  <d:getlastmodified>Tue, 10 Jun 2025 11:00:00 GMT</d:getlastmodified>
                </d:prop></d:propstat>
              </d:response>
            </d:multistatus>
        """.trimIndent()
        val headersSeen = AtomicReference<Map<String, String>>(emptyMap())
        val http = MiniHttpServer { method, path, headers, _ ->
            headersSeen.set(headers)
            if (method == "PROPFIND" && path == "/dav/") {
                Triple(207, emptyMap(), xml.toByteArray(Charsets.UTF_8))
            } else {
                Triple(404, emptyMap(), ByteArray(0))
            }
        }
        try {
            val client = WebDavClient(config("http://127.0.0.1:${http.port}/dav/vault.kdbx"))
            val entries = client.propfind("http://127.0.0.1:${http.port}/dav/")
            assertEquals("1", headersSeen.get()["depth"])
            assertEquals(2, entries.size)
            assertEquals("Sub Folder", entries[0].name)
            assertEquals(true, entries[0].isDirectory)
            assertEquals("Sub Folder/", entries[0].remotePath)
            assertEquals("My Passwords.kdbx", entries[1].name)
            assertEquals(false, entries[1].isDirectory)
            assertEquals(4096L, entries[1].size)
            assertEquals("\"etag-7\"", entries[1].etag)
        } finally {
            http.close()
        }
    }

    @Test
    fun refusesEmptyUploadAndUsesLastModifiedPrecondition() {
        val seenHeaders = AtomicReference<Map<String, String>>(emptyMap())
        val http = MiniHttpServer { method, _, headers, body ->
            seenHeaders.set(headers)
            if (method == "PUT" && body.isEmpty()) Triple(400, emptyMap(), ByteArray(0))
            else Triple(204, mapOf("Last-Modified" to "Tue, 10 Jun 2025 11:00:00 GMT"), ByteArray(0))
        }
        try {
            val client = WebDavClient(config("http://127.0.0.1:${http.port}/dav/vault.kdbx"))
            assertThrows(IllegalArgumentException::class.java) {
                client.put("http://127.0.0.1:${http.port}/dav/vault.kdbx", ByteArray(0), null)
            }
            val lastModifiedMillis = java.text.SimpleDateFormat(
                "EEE, dd MMM yyyy HH:mm:ss 'GMT'", java.util.Locale.US
            ).apply { timeZone = java.util.TimeZone.getTimeZone("GMT") }
                .parse("Tue, 10 Jun 2025 11:00:00 GMT")!!.time
            client.put(
                "http://127.0.0.1:${http.port}/dav/vault.kdbx",
                "vault-v2".toByteArray(),
                "${WebDavClient.LASTMOD_PREFIX}$lastModifiedMillis"
            )
            assertEquals("Tue, 10 Jun 2025 11:00:00 GMT", seenHeaders.get()["if-unmodified-since"])
        } finally {
            http.close()
        }
    }

    @Test
    fun nonAsciiBaseUrlIsPercentEncoded() {
        val cfg = WebDavConfig(baseUrl = "https://dav.example.com/中文目录/", allowHttp = false)
        assertEquals(
            "https://dav.example.com/%E4%B8%AD%E6%96%87%E7%9B%AE%E5%BD%95/My%20Vault.kdbx",
            cfg.resolveRemoteUrl("My Vault.kdbx")
        )
    }

    @Test
    fun propfindFallsBackToAllpropOn501() {
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:multistatus xmlns:d="DAV:">
              <d:response><d:href>/dav/</d:href>
                <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat>
              </d:response>
              <d:response><d:href>/dav/Vault.kdbx</d:href>
                <d:propstat><d:prop><d:resourcetype/><d:getcontentlength>2048</d:getcontentlength></d:prop></d:propstat>
              </d:response>
            </d:multistatus>
        """.trimIndent()
        val http = MiniHttpServer { method, path, _, _ ->
            if (method == "PROPFIND" && path == "/dav/") {
                if (calls.incrementAndGet() == 1) {
                    Triple(501, emptyMap(), "Not Implemented".toByteArray(Charsets.UTF_8))
                } else {
                    Triple(207, emptyMap(), xml.toByteArray(Charsets.UTF_8))
                }
            } else {
                Triple(404, emptyMap(), ByteArray(0))
            }
        }
        try {
            val client = WebDavClient(config("http://127.0.0.1:${http.port}/dav/"))
            val entries = client.propfind("http://127.0.0.1:${http.port}/dav/")
            assertEquals(2, calls.get())
            assertEquals(1, entries.size)
            assertEquals("Vault.kdbx", entries[0].name)
            assertEquals(2048L, entries[0].size)
        } finally {
            http.close()
        }
    }

    @Test
    fun preAuthenticatedBasicSaves401RoundTrip() {
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val firstAuth = AtomicReference<String?>(null)
        val expected = "Basic " + java.util.Base64.getEncoder().encodeToString("user:pass".toByteArray())
        val http = MiniHttpServer { _, _, headers, _ ->
            calls.incrementAndGet()
            if (firstAuth.get() == null) firstAuth.set(headers["authorization"])
            if (headers["authorization"] != expected) {
                Triple(401, mapOf("WWW-Authenticate" to "Basic realm=\"test\""), ByteArray(0))
            } else {
                Triple(200, mapOf("ETag" to "\"etag-1\""), "vault-v1".toByteArray())
            }
        }
        try {
            val response = WebDavClient(config("http://127.0.0.1:${http.port}/dav/vault.kdbx"))
                .get("http://127.0.0.1:${http.port}/dav/vault.kdbx")
            assertEquals(1, calls.get())
            assertEquals(expected, firstAuth.get())
            assertArrayEquals("vault-v1".toByteArray(), response.bytes)
        } finally {
            http.close()
        }
    }

    @Test
    fun conditionalGetReturnsNotModifiedOn304() {
        val seen = AtomicReference<Map<String, String>>(emptyMap())
        val http = MiniHttpServer { method, _, headers, _ ->
            seen.set(headers)
            if (method == "GET" && headers["if-none-match"] == "\"etag-1\"") {
                Triple(304, mapOf("ETag" to "\"etag-1\""), ByteArray(0))
            } else if (method == "GET") {
                Triple(200, mapOf("ETag" to "\"etag-1\""), "vault-v1".toByteArray())
            } else {
                Triple(405, emptyMap(), ByteArray(0))
            }
        }
        try {
            val client = WebDavClient(config("http://127.0.0.1:${http.port}/dav/vault.kdbx"))
            val url = "http://127.0.0.1:${http.port}/dav/vault.kdbx"
            val notModified = client.getIfChanged(url, "\"etag-1\"")
            assertEquals(true, notModified?.notModified)
            assertEquals("\"etag-1\"", seen.get()["if-none-match"])
            val changed = client.getIfChanged(url, "\"stale\"")
            assertEquals(false, changed?.notModified)
            assertArrayEquals("vault-v1".toByteArray(), changed?.bytes)
        } finally {
            http.close()
        }
    }

    @Test
    fun conditionalGetMirrorsOpaqueUnquotedEtag() {
        val seen = AtomicReference<Map<String, String>>(emptyMap())
        val tag = "mnQfsMdNOq7QjYgb2YovoQ"
        val http = MiniHttpServer { _, _, headers, _ ->
            seen.set(headers)
            if (headers["if-none-match"] == tag) {
                Triple(304, emptyMap(), ByteArray(0))
            } else {
                Triple(200, mapOf("ETag" to tag), "vault-v1".toByteArray())
            }
        }
        try {
            val url = "http://127.0.0.1:${http.port}/dav/vault.kdbx"
            val response = WebDavClient(config(url)).getIfChanged(url, tag)
            assertEquals(tag, seen.get()["if-none-match"])
            assertEquals(true, response?.notModified)
        } finally {
            http.close()
        }
    }

    @Test
    fun sharedClientReusesConnectionPool() {
        val cfg = config("http://127.0.0.1:8080/dav/vault.kdbx")
        val first = WebDavClient(cfg).client
        val second = WebDavClient(cfg).client
        assertEquals(first, second)
    }

    private fun md5(value: String): String {
        val bytes = MessageDigest.getInstance("MD5").digest(value.toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun parseHeaderParams(header: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        header.split(',').forEach { part ->
            val idx = part.indexOf('=')
            if (idx > 0) result[part.substring(0, idx).trim()] = part.substring(idx + 1).trim().trim('"')
        }
        return result
    }
}

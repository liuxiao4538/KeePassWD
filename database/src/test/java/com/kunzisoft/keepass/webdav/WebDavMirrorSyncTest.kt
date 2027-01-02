package com.kunzisoft.keepass.webdav

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.BufferedInputStream
import java.io.File
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
class WebDavMirrorSyncTest {

    private class TestServer : AutoCloseable {
        private val serverSocket = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val port: Int = serverSocket.localPort
        val store = AtomicReference("vault-v1".toByteArray())
        val etag = AtomicReference("etag-1")
        val requestCount = AtomicInteger(0)
        val putDelayMs = AtomicLong(0L)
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
                    val parts = (readLine(input) ?: return).split(' ')
                    val method = parts[0]
                    val path = parts.getOrNull(1) ?: "/"
                    val headers = mutableMapOf<String, String>()
                    while (true) {
                        val line = readLine(input) ?: break
                        if (line.isEmpty()) break
                        val idx = line.indexOf(':')
                        if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] =
                            line.substring(idx + 1).trim()
                    }
                    val length = headers["content-length"]?.toIntOrNull() ?: 0
                    val body = ByteArrayOutputStream()
                    while (body.size() < length) {
                        val chunk = ByteArray(minOf(8192, length - body.size()))
                        val read = input.read(chunk)
                        if (read <= 0) break
                        body.write(chunk, 0, read)
                    }
                    if (path != "/dav/vault.kdbx") {
                        writeResponse(output, 404, emptyMap(), ByteArray(0))
                        return
                    }
                    requestCount.incrementAndGet()
                    val (status, respHeaders, respBody) = when (method) {
                        "HEAD" -> Triple(200, mapOf("ETag" to etag.get()), ByteArray(0))
                        "GET" -> {
                            if (headers["if-none-match"] == etag.get()) {
                                Triple(304, mapOf("ETag" to etag.get()), ByteArray(0))
                            } else {
                                Triple(200, mapOf("ETag" to etag.get()), store.get())
                            }
                        }
                        "PUT" -> {
                            val delay = putDelayMs.get()
                            if (delay > 0) Thread.sleep(delay)
                            val ifMatch = headers["if-match"]
                            val ifNoneMatch = headers["if-none-match"]
                            val conflict = (ifMatch != null && ifMatch.trim() != etag.get().trim()) ||
                                (ifNoneMatch == "*" && store.get().isNotEmpty())
                            if (conflict) {
                                Triple(412, emptyMap(), ByteArray(0))
                            } else {
                                store.set(body.toByteArray())
                                etag.set("etag-${etag.get().hashCode()}-${body.size()}")
                                Triple(204, mapOf("ETag" to etag.get()), ByteArray(0))
                            }
                        }
                        else -> Triple(405, emptyMap(), ByteArray(0))
                    }
                    writeResponse(output, status, respHeaders, respBody)
                } catch (_: Exception) {
                    // client closed connection
                }
            }
        }

        private fun writeResponse(
            output: BufferedOutputStream,
            status: Int,
            headers: Map<String, String>,
            body: ByteArray
        ) {
            val reason = when (status) {
                200 -> "OK"; 204 -> "No Content"; 304 -> "Not Modified"
                404 -> "Not Found"; 405 -> "Method Not Allowed"
                412 -> "Precondition Failed"; else -> "Error"
            }
            output.write("HTTP/1.1 $status $reason\r\n".toByteArray())
            output.write("Content-Length: ${body.size}\r\n".toByteArray())
            output.write("Connection: close\r\n".toByteArray())
            headers.forEach { (k, v) -> output.write("$k: $v\r\n".toByteArray()) }
            output.write("\r\n".toByteArray())
            output.write(body)
            output.flush()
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

    private lateinit var server: TestServer
    private lateinit var uri: android.net.Uri

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        WebDavSyncManager.initialize(context)
        File(context.filesDir, "webdav-known-uris.txt").delete()
        WebDavSyncManager.clearCache(WebDavConfig.DEFAULT_ID)
        WebDavSyncManager.initialize(context)
        WebDavConfigStore.clear(context)
        server = TestServer()
        WebDavConfigStore.save(
            context,
            WebDavConfig(
                baseUrl = "http://127.0.0.1:${server.port}/dav/",
                username = "user",
                password = "pass",
                allowHttp = true
            )
        )
        uri = buildWebDavUri(WebDavConfig.DEFAULT_ID, "vault.kdbx")
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun openReadsLocalMirrorWithZeroNetworkRequests() {
        val first = WebDavSyncManager.openInputStream(uri).use { it.readBytes() }
        assertArrayEquals("vault-v1".toByteArray(), first)
        val requestsAfterFirst = server.requestCount.get()
        assertTrue(requestsAfterFirst > 0)

        WebDavSyncManager.awaitPendingSync()
        val before = server.requestCount.get()
        repeat(3) {
            val data = WebDavSyncManager.openInputStream(uri).use { it.readBytes() }
            assertArrayEquals("vault-v1".toByteArray(), data)
        }
        WebDavSyncManager.awaitPendingSync()
        // openInputStream itself performs zero requests; each background sync
        // uses at most 1 conditional GET (3 opens -> at most 3 RTTs).
        assertTrue("3 opens should trigger at most 3 background RTTs", server.requestCount.get() - before <= 3)
    }

    @Test
    fun localChangeUploadsWithCas() {
        WebDavSyncManager.openInputStream(uri).use { it.readBytes() }
        WebDavSyncManager.awaitPendingSync()
        val baseRequests = server.requestCount.get()

        WebDavSyncManager.commitLocalThenSync(uri, "vault-local".toByteArray()).get()
        assertArrayEquals("vault-local".toByteArray(), server.store.get())
        assertEquals(WebDavSyncManager.SyncStatus.SYNCED, WebDavSyncManager.getSyncState(uri).status)
        // 1 GET (conditional) + 1 PUT + 1 HEAD (server omits ETag on PUT)
        assertTrue(server.requestCount.get() - baseRequests <= 3)
    }

    @Test
    fun remoteChangeDownloadsIntoLocalMirror() {
        WebDavSyncManager.openInputStream(uri).use { it.readBytes() }
        WebDavSyncManager.awaitPendingSync()

        server.store.set("vault-remote".toByteArray())
        server.etag.set("etag-remote")
        val requestsBefore = server.requestCount.get()

        // Opening still returns the local mirror synchronously (0 RTT)
        val immediate = WebDavSyncManager.openInputStream(uri).use { it.readBytes() }
        assertArrayEquals("vault-v1".toByteArray(), immediate)
        assertEquals(requestsBefore, server.requestCount.get())

        // Background sync then converges the mirror
        WebDavSyncManager.awaitPendingSync()
        val afterSync = WebDavSyncManager.openInputStream(uri).use { it.readBytes() }
        assertArrayEquals("vault-remote".toByteArray(), afterSync)
        assertEquals(WebDavSyncManager.SyncStatus.SYNCED, WebDavSyncManager.getSyncState(uri).status)
    }

    @Test
    fun divergentChangesMergeWhenProviderAvailable() {
        WebDavSyncManager.openInputStream(uri).use { it.readBytes() }
        WebDavSyncManager.awaitPendingSync()

        server.store.set("vault-remote".toByteArray())
        server.etag.set("etag-remote")
        WebDavSyncManager.commitLocalThenSync(
            uri = uri,
            bytes = "vault-local".toByteArray(),
            mergeRemote = { remoteBytes ->
                "merged(${String(remoteBytes, Charsets.UTF_8)})".toByteArray()
            }
        ).get()

        assertEquals(WebDavSyncManager.SyncStatus.SYNCED, WebDavSyncManager.getSyncState(uri).status)
        assertArrayEquals("merged(vault-remote)".toByteArray(), server.store.get())
        val local = WebDavSyncManager.openInputStream(uri).use { it.readBytes() }
        assertArrayEquals("merged(vault-remote)".toByteArray(), local)
    }

    @Test
    fun divergentChangesProduceConflictCopyWithoutMergeProvider() {
        WebDavSyncManager.openInputStream(uri).use { it.readBytes() }
        WebDavSyncManager.awaitPendingSync()

        server.store.set("vault-remote".toByteArray())
        server.etag.set("etag-remote")
        WebDavSyncManager.commitLocalThenSync(uri, "vault-local".toByteArray()).get()

        assertEquals(WebDavSyncManager.SyncStatus.CONFLICT, WebDavSyncManager.getSyncState(uri).status)
        assertArrayEquals("vault-remote".toByteArray(), server.store.get())
        // Local authoritative copy is preserved, never silently overwritten
        val local = WebDavSyncManager.openInputStream(uri).use { it.readBytes() }
        assertArrayEquals("vault-local".toByteArray(), local)
        assertFalse(server.store.get().contentEquals("vault-local".toByteArray()))
    }

    @Test
    fun commitReturnsImmediatelyWhileUploadHappensInBackground() {
        WebDavSyncManager.openInputStream(uri).use { it.readBytes() }
        WebDavSyncManager.awaitPendingSync()
        server.putDelayMs.set(1200L)

        val start = System.currentTimeMillis()
        val future = WebDavSyncManager.commitLocalThenSync(uri, "vault-quick-save".toByteArray())
        val elapsed = System.currentTimeMillis() - start
        assertTrue("Save must not wait on network PUT (took $elapsed ms)", elapsed < 400L)
        assertArrayEquals(
            "vault-quick-save".toByteArray(),
            WebDavSyncManager.cachedFile(uri).readBytes()
        )
        assertEquals(
            WebDavSyncManager.SyncStatus.PENDING_UPLOAD,
            WebDavSyncManager.getSyncState(uri).status
        )

        future.get()
        assertArrayEquals("vault-quick-save".toByteArray(), server.store.get())
        val state = WebDavSyncManager.getSyncState(uri)
        assertEquals(WebDavSyncManager.SyncStatus.SYNCED, state.status)
        assertTrue(state.lastSyncAt > 0L)
    }

    @Test
    fun foregroundSyncPullsRemoteChangesIntoLocalMirror() {
        WebDavSyncManager.openInputStream(uri).use { it.readBytes() }
        WebDavSyncManager.awaitPendingSync()

        server.store.set("vault-other-device".toByteArray())
        server.etag.set("etag-other-device")

        WebDavSyncManager.requestForegroundSync()
        WebDavSyncManager.awaitPendingSync()
        assertArrayEquals(
            "vault-other-device".toByteArray(),
            WebDavSyncManager.cachedFile(uri).readBytes()
        )
        assertEquals(WebDavSyncManager.SyncStatus.SYNCED, WebDavSyncManager.getSyncState(uri).status)
    }

    @Test
    fun knownUrisPersistAcrossInitialization() {
        WebDavSyncManager.openInputStream(uri).use { it.readBytes() }
        WebDavSyncManager.awaitPendingSync()
        assertTrue(WebDavSyncManager.getKnownUris().contains(uri))

        WebDavSyncManager.initialize(RuntimeEnvironment.getApplication())
        assertTrue(WebDavSyncManager.getKnownUris().contains(uri))
    }
}

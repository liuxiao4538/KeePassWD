package com.kunzisoft.keepass.webdav

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Floccus-style local mirror + background two-way sync for WebDAV KDBX files.
 *
 * Three copies exist per remote database:
 *   - local copy   ([cachedFile]): authoritative for reads and writes; always local, 0 RTT
 *   - baseline copy ([baseFile]): last version known to match the server (Floccus cacheTree)
 *   - baseline ETag ([etagFile]): server version the baseline was synced against
 *
 * A single serial executor runs the sync loop so there is never a concurrent PUT.
 * Reads never wait on the network; saves commit locally first and let the sync
 * loop catch up with If-Match CAS + KeePassDX database.mergeData() on conflict.
 */
object WebDavSyncManager {

    private const val MIRROR_ROOT = "webdav-mirror"
    private const val LEGACY_CACHE_ROOT = "webdav"
    private const val KNOWN_URIS_FILE = "webdav-known-uris.txt"
    private const val MAX_KNOWN_URIS = 50
    private const val MAX_MERGE_ATTEMPTS = 3
    private const val AWAIT_SYNC_TIMEOUT_MS = 8000L
    private const val FOREGROUND_SYNC_THROTTLE_MS = 30_000L
    private const val ALL_SYNCS_KEY = "__all__"

    private var appContext: Context? = null
    private val syncExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "keePasswd-webdav-sync").apply { isDaemon = true }
    }
    private val pendingSyncs = ConcurrentHashMap<String, Future<*>>()
    private val knownUris = LinkedHashSet<String>()
    private val lastForegroundSyncAt = AtomicLong(0L)

    enum class SyncStatus { SYNCED, PENDING_UPLOAD, REMOTE_UPDATE, CONFLICT, ERROR }

    data class SyncState(
        val status: SyncStatus = SyncStatus.SYNCED,
        val lastSyncAt: Long = 0L,
        val lastError: String? = null
    )

    @JvmStatic
    fun initialize(context: Context) {
        appContext = context.applicationContext
        WebDavLogger.setEnabled(appContext!!, WebDavConfigStore.loadDevMode(appContext!!))
        loadKnownUris()
        WebDavSyncScheduler.schedulePeriodicSync(appContext!!)
    }

    /** URIs are virtual (webdav://configId/encoded-path) and never carry credentials. */
    private fun knownUrisFile(): File = File(context().filesDir, KNOWN_URIS_FILE)

    @Synchronized
    private fun loadKnownUris() {
        runCatching {
            val file = knownUrisFile()
            if (!file.isFile) return
            knownUris.clear()
            file.readLines(Charsets.UTF_8).map { it.trim() }.filter { it.startsWith("webdav://") }
                .take(MAX_KNOWN_URIS).forEach { knownUris.add(it) }
        }
    }

    @Synchronized
    private fun persistKnownUris() {
        runCatching {
            writeAtomically(knownUrisFile(), knownUris.joinToString("\n").toByteArray(Charsets.UTF_8))
        }
    }

    /** Registers a WebDAV database so foreground and periodic sync can cover it. */
    fun registerKnownUri(uri: Uri) {
        runCatching {
            val raw = uri.toString()
            var changed = false
            synchronized(this) {
                if (!knownUris.contains(raw)) {
                    knownUris.add(raw)
                    while (knownUris.size > MAX_KNOWN_URIS) knownUris.remove(knownUris.first())
                    changed = true
                }
            }
            if (changed) persistKnownUris()
        }
    }

    fun getKnownUris(): List<Uri> = synchronized(this) {
        knownUris.toList().mapNotNull { runCatching { Uri.parse(it) }.getOrNull() }
    }

    fun appContextOrNull(): Context? = appContext

    private fun context(): Context =
        appContext ?: throw IllegalStateException("WebDavSyncManager.initialize() was not called")

    private fun resolve(uri: Uri): Resolved {
        val config = WebDavConfigStore.load(context(), uri.webDavConfigId())
        val path = uri.webDavRemotePath()
        if (uri.scheme.equals("webdav", ignoreCase = true)) registerKnownUri(uri)
        return Resolved(config, path, config.resolveRemoteUrl(path), cachedFile(uri))
    }

    private data class Resolved(
        val config: WebDavConfig,
        val path: String,
        val remoteUrl: String,
        val cacheFile: File
    )

    /** Stable local authoritative copy, kept in filesDir so the OS never purges it. */
    fun cachedFile(uri: Uri): File {
        val configId = uri.webDavConfigId()
        val path = uri.webDavRemotePath()
        val dir = File(context().filesDir, "$MIRROR_ROOT/$configId/${hash(path).take(16)}")
        val name = path.substringAfterLast('/').ifEmpty { "vault.kdbx" }
        val target = File(dir, name)
        migrateLegacyCache(configId, path, dir, name, target)
        return target
    }

    /** One-time migration from test1..test7 cacheDir storage to persistent filesDir. */
    private fun migrateLegacyCache(
        configId: String,
        path: String,
        newDir: File,
        name: String,
        target: File
    ) {
        if (target.isFile) return
        val oldDir = File(context().cacheDir, "$LEGACY_CACHE_ROOT/$configId/${hash(path).take(16)}")
        val oldFile = File(oldDir, name)
        if (!oldFile.isFile) return
        runCatching {
            newDir.mkdirs()
            if (oldFile.renameTo(target)) {
                val oldEtag = File(oldDir, "$name.etag")
                if (oldEtag.isFile) {
                    val etag = oldEtag.readText().trim()
                    if (etag.isNotEmpty()) {
                        storeETag(target, etag)
                        writeAtomically(baseFile(target), oldFile.readBytes())
                    }
                }
                oldDir.deleteRecursively()
                log("migrated legacy cache to filesDir: ${target.name}")
            }
        }
    }

    private fun baseFile(localFile: File): File = File(localFile.parentFile, "${localFile.name}.base")
    private fun etagFile(localFile: File): File = File(localFile.parentFile, "${localFile.name}.etag")
    private fun stateFile(localFile: File): File = File(localFile.parentFile, "${localFile.name}.state")

    fun getStoredETag(uri: Uri): String? = readETag(cachedFile(uri))

    private fun readETag(localFile: File): String? {
        val file = etagFile(localFile)
        return if (file.exists()) file.readText().trim().ifEmpty { null } else null
    }

    private fun storeETag(localFile: File, etag: String?) {
        val file = etagFile(localFile)
        if (etag.isNullOrEmpty()) file.delete() else writeAtomically(file, etag.toByteArray(Charsets.UTF_8))
    }

    private fun effectiveETag(etag: String?, lastModified: Long): String? =
        etag ?: lastModified.takeIf { it > 0 }?.let { "${WebDavClient.LASTMOD_PREFIX}$it" }

    fun getSyncState(uri: Uri): SyncState = readState(cachedFile(uri))

    private fun readState(localFile: File): SyncState {
        val file = stateFile(localFile)
        if (!file.isFile) return SyncState()
        return runCatching {
            val map = file.readLines(Charsets.UTF_8).associate { line ->
                val idx = line.indexOf('=')
                if (idx > 0) line.substring(0, idx) to line.substring(idx + 1) else "" to ""
            }
            SyncState(
                status = map["status"]?.let { runCatching { SyncStatus.valueOf(it) }.getOrNull() }
                    ?: SyncStatus.SYNCED,
                lastSyncAt = map["lastSyncAt"]?.toLongOrNull() ?: 0L,
                lastError = map["lastError"]?.takeIf { it.isNotEmpty() }
            )
        }.getOrDefault(SyncState())
    }

    private fun writeState(localFile: File, status: SyncStatus, error: String? = null) {
        val content = buildString {
            appendLine("status=$status")
            appendLine("lastSyncAt=${System.currentTimeMillis()}")
            if (error != null) appendLine("lastError=${error.replace('\n', ' ').take(300)}")
        }
        runCatching { writeAtomically(stateFile(localFile), content.toByteArray(Charsets.UTF_8)) }
    }

    /** Lists entries of a remote collection for the WebDAV file browser. */
    fun listDirectory(config: WebDavConfig, remotePath: String): List<WebDavClient.Entry> {
        var base = normalizeWebDavBaseUrl(config.baseUrl)
        val normalized = normalizeRemotePath(remotePath).trim('/')
        if (normalized.isEmpty()) {
            val lastSegment = base.substringAfterLast('/')
            // Keepass2Android #236: users often paste a full .kdbx URL instead of a
            // directory URL. Browse its parent collection so the file is discoverable.
            // Match only .kdbx/.kdb so email usernames (user@example.com) are safe.
            if (lastSegment.endsWith(".kdbx", true) || lastSegment.endsWith(".kdb", true)) {
                val parent = base.substringBeforeLast('/')
                if (parent.startsWith("http://") || parent.startsWith("https://")) base = parent
            }
        }
        val dirUrl = if (normalized.isEmpty()) "$base/" else "$base/${Uri.encode(normalized)}/"
        return WebDavClient(config).propfind(dirUrl)
    }

    /** Ensures a local authoritative copy exists (used by FileDatabaseInfo). */
    fun ensureCached(uri: Uri): File {
        val r = resolve(uri)
        if (r.cacheFile.isFile) return r.cacheFile
        return try {
            downloadInitial(r)
            r.cacheFile
        } catch (_: Exception) {
            r.cacheFile
        }
    }

    private fun log(message: String) {
        appContextOrNull()?.let { WebDavLogger.log(it, message) }
    }

    /**
     * Warms the local mirror while the user enters the master password.
     * PROPFIND already gave us the remote ETag; when it matches the baseline,
     * no network request is needed at all.
     */
    fun prefetch(uri: Uri, knownETag: String? = null) {
        runCatching {
            val r = resolve(uri)
            if (r.cacheFile.isFile && knownETag != null && knownETag == readETag(r.cacheFile)) {
                log("prefetch local mirror matches PROPFIND ETag (no request): ${r.remoteUrl}")
                return
            }
            if (!r.cacheFile.isFile) downloadInitial(r)
            requestBackgroundSync(uri)
        }
    }

    /**
     * Opens the authoritative local copy with zero network I/O.
     * A background mirror sync is scheduled after returning so the copy
     * converges with the server without holding up the unlock flow.
     */
    fun openInputStream(uri: Uri): InputStream {
        val r = resolve(uri)
        if (!r.cacheFile.isFile) {
            downloadInitial(r)
        } else {
            requestBackgroundSync(uri)
        }
        return FileInputStream(r.cacheFile)
    }

    /** First-time download: establishes local copy, baseline copy and baseline ETag. */
    private fun downloadInitial(r: Resolved) {
        val client = WebDavClient(r.config)
        val response = client.get(r.remoteUrl)
        if (response.bytes.isEmpty()) throw WebDavException("Empty remote database: ${r.remoteUrl}")
        val etag = effectiveETag(response.etag, response.lastModified)
        writeAtomically(r.cacheFile, response.bytes)
        writeAtomically(baseFile(r.cacheFile), response.bytes)
        storeETag(r.cacheFile, etag)
        writeState(r.cacheFile, SyncStatus.SYNCED)
        log("downloadInitial ${r.remoteUrl} -> ${response.bytes.size} bytes etag=$etag")
    }

    /**
     * Commits encrypted bytes to the local authoritative copy immediately, then
     * schedules the three-way sync on the serial executor. Returns a handle so
     * the caller can wait before releasing in-memory master credentials.
     */
    fun commitLocalThenSync(
        uri: Uri,
        bytes: ByteArray,
        mergeRemote: ((ByteArray) -> ByteArray)? = null,
        onComplete: ((Result<SyncStatus>) -> Unit)? = null
    ): Future<*> {
        require(bytes.isNotEmpty()) { "Refusing to save an empty database" }
        val r = resolve(uri)
        writeAtomically(r.cacheFile, bytes)
        writeState(r.cacheFile, SyncStatus.PENDING_UPLOAD)
        log("commitLocalThenSync local=${bytes.size} bytes -> ${r.remoteUrl}")
        return enqueueSync(r, mergeRemote, onComplete)
    }

    private fun enqueueSync(
        r: Resolved,
        mergeRemote: ((ByteArray) -> ByteArray)?,
        onComplete: ((Result<SyncStatus>) -> Unit)? = null
    ): Future<*> {
        val task = syncExecutor.submit {
            val result = runCatching { syncOnce(r, mergeRemote) }
            result.onFailure { e ->
                log("syncOnce ${r.remoteUrl} EXCEPTION ${e.javaClass.simpleName}: ${e.message}")
                writeState(r.cacheFile, SyncStatus.ERROR, e.message)
            }
            runCatching { onComplete?.invoke(result) }
        }
        pendingSyncs[r.cacheFile.absolutePath] = task
        return task
    }

    /** Non-blocking background sync without merge credentials (open / network restore). */
    fun requestBackgroundSync(uri: Uri) {
        val r = runCatching { resolve(uri) }.getOrNull() ?: return
        enqueueSync(r, null) { result ->
            result.onFailure { e ->
                log("background sync ${r.remoteUrl} failed: ${e.message}")
            }
        }
    }

    /**
     * Serial sync for every known WebDAV database. Used on foreground return,
     * app backgrounding and the periodic alarm so remote changes are pulled
     * into the local mirror before the user unlocks.
     */
    fun syncAllKnown(onComplete: ((Result<Unit>) -> Unit)? = null): Future<*> {
        val uris = getKnownUris()
        val task = syncExecutor.submit {
            val result = runCatching {
                uris.forEach { uri ->
                    val r = resolve(uri)
                    val status = syncOnce(r, null)
                    log("syncAllKnown ${r.remoteUrl} -> $status")
                }
            }
            result.onFailure { e ->
                log("syncAllKnown EXCEPTION ${e.javaClass.simpleName}: ${e.message}")
            }
            runCatching { onComplete?.invoke(result) }
        }
        pendingSyncs[ALL_SYNCS_KEY] = task
        return task
    }

    /** Foreground return: throttled so rapid app switches don't hammer the server. */
    fun requestForegroundSync() {
        val now = System.currentTimeMillis()
        val previous = lastForegroundSyncAt.get()
        if (now - previous < FOREGROUND_SYNC_THROTTLE_MS) return
        if (!lastForegroundSyncAt.compareAndSet(previous, now)) return
        syncAllKnown()
    }

    /** Backgrounding / alarm: no throttle, push local changes promptly. */
    fun requestBackgroundSyncForAll() {
        syncAllKnown()
    }

    /** Waits for all in-flight syncs (tests and legacy synchronous callers). */
    fun awaitPendingSync(timeoutMs: Long = AWAIT_SYNC_TIMEOUT_MS) {
        val deadline = System.currentTimeMillis() + timeoutMs
        pendingSyncs.values.toList().forEach { task ->
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) return
            runCatching { task.get(remaining, TimeUnit.MILLISECONDS) }
        }
    }

    /** Three-way mirror sync: local copy vs baseline copy vs remote ETag. */
    private fun syncOnce(r: Resolved, mergeRemote: ((ByteArray) -> ByteArray)?): SyncStatus {
        val localFile = r.cacheFile
        if (!localFile.isFile) {
            downloadInitial(r)
            return SyncStatus.SYNCED
        }
        val localBytes = localFile.readBytes()
        val baseFile = baseFile(localFile)
        val baseBytes = if (baseFile.isFile) baseFile.readBytes() else null
        val baseETag = readETag(localFile)
        val client = WebDavClient(r.config)

        val response = try {
            if (baseETag != null && !baseETag.startsWith(WebDavClient.LASTMOD_PREFIX)) {
                client.getIfChanged(r.remoteUrl, baseETag)
            } else {
                client.get(r.remoteUrl)
            }
        } catch (e: WebDavHttpException) {
            if (e.status == 501 || e.status == 400 || e.status == 405) client.get(r.remoteUrl) else throw e
        }
        val remoteChanged = response == null || !response.notModified
        val remoteETag = response?.let { effectiveETag(it.etag, it.lastModified) }
        val decision = WebDavMirror.decide(
            localHash = WebDavMirror.sha256(localBytes),
            baseHash = baseBytes?.let { WebDavMirror.sha256(it) },
            baseETag = baseETag,
            remoteETag = remoteETag,
            remoteChanged = remoteChanged
        )
        log("syncOnce ${r.remoteUrl} decision=$decision remoteChanged=$remoteChanged baseETag=$baseETag remoteETag=$remoteETag")

        return when (decision) {
            WebDavMirror.Decision.NO_OP -> {
                writeState(localFile, SyncStatus.SYNCED)
                log("syncOnce ${r.remoteUrl} NO_OP (304 cache hit)")
                SyncStatus.SYNCED
            }

            WebDavMirror.Decision.DOWNLOAD -> {
                val fresh = response?.takeUnless { it.notModified } ?: client.get(r.remoteUrl)
                if (fresh.bytes.isEmpty()) throw WebDavException("Empty remote database: ${r.remoteUrl}")
                val newETag = effectiveETag(fresh.etag, fresh.lastModified)
                writeAtomically(localFile, fresh.bytes)
                writeAtomically(baseFile, fresh.bytes)
                storeETag(localFile, newETag)
                writeState(localFile, SyncStatus.SYNCED)
                log("syncOnce ${r.remoteUrl} DOWNLOAD ${fresh.bytes.size} bytes etag=$newETag")
                SyncStatus.SYNCED
            }

            WebDavMirror.Decision.UPLOAD -> {
                val newETag = uploadWithCas(client, r, localBytes, baseETag)
                writeAtomically(baseFile, localBytes)
                storeETag(localFile, newETag)
                writeState(localFile, SyncStatus.SYNCED)
                log("syncOnce ${r.remoteUrl} UPLOAD ${localBytes.size} bytes newETag=$newETag")
                SyncStatus.SYNCED
            }

            WebDavMirror.Decision.MERGE -> {
                val remote = response?.takeUnless { it.notModified } ?: client.get(r.remoteUrl)
                val currentRemoteETag = effectiveETag(remote.etag, remote.lastModified)
                val merged = runCatching { mergeRemote?.invoke(remote.bytes) }.getOrNull()
                if (merged == null || merged.isEmpty()) {
                    saveConflictCopy(r, localBytes)
                    writeState(localFile, SyncStatus.CONFLICT, "Remote and local both changed; merge unavailable")
                    log("syncOnce ${r.remoteUrl} CONFLICT -> conflict copy saved")
                    SyncStatus.CONFLICT
                } else {
                    val newETag = uploadWithCas(client, r, merged, currentRemoteETag)
                    writeAtomically(localFile, merged)
                    writeAtomically(baseFile, merged)
                    storeETag(localFile, newETag)
                    writeState(localFile, SyncStatus.SYNCED)
                    log("syncOnce ${r.remoteUrl} MERGE ${merged.size} bytes newETag=$newETag")
                    SyncStatus.SYNCED
                }
            }
        }
    }

    private fun uploadWithCas(
        client: WebDavClient,
        r: Resolved,
        bytes: ByteArray,
        expectedETag: String?
    ): String? {
        repeat(MAX_MERGE_ATTEMPTS) { attempt ->
            try {
                return client.put(r.remoteUrl, bytes, expectedETag)
                    ?: client.head(r.remoteUrl)?.let { effectiveETag(it.etag, it.lastModified) }
            } catch (e: WebDavConflictException) {
                if (attempt == MAX_MERGE_ATTEMPTS - 1) throw e
                // Another client wrote between GET and PUT; refresh the ETag and retry CAS.
                val head = client.head(r.remoteUrl)
                val refreshed = head?.let { effectiveETag(it.etag, it.lastModified) }
                if (refreshed == null || refreshed == expectedETag) throw e
                log("uploadWithCas ${r.remoteUrl} 412, refreshed ETag=$refreshed, retry ${attempt + 1}")
                return client.put(r.remoteUrl, bytes, refreshed)
                    ?: client.head(r.remoteUrl)?.let { effectiveETag(it.etag, it.lastModified) }
            }
        }
        throw WebDavConflictException("CAS upload failed after $MAX_MERGE_ATTEMPTS attempts: ${r.remoteUrl}")
    }

    /** Returns an OutputStream that commits to WebDAV on close() using ETag preconditions. */
    fun openOutputStream(uri: Uri): OutputStream {
        val r = resolve(uri)
        val uploadTemp = File(r.cacheFile.parentFile, ".upload-${System.nanoTime()}.tmp")
        return object : FileOutputStream(uploadTemp) {
            private var closed = false

            override fun close() {
                if (closed) return
                super.close()
                closed = true
                val bytes = uploadTemp.readBytes()
                try {
                    commitLocalThenSync(uri, bytes).get(AWAIT_SYNC_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                } catch (e: Exception) {
                    throw IOException("WebDAV sync failed: ${e.message}", e)
                } finally {
                    uploadTemp.delete()
                }
            }
        }
    }

    /**
     * Backward-compatible synchronous entry point: commits locally and waits for
     * the three-way sync to finish.
     */
    fun uploadWithAutoMerge(
        uri: Uri,
        localBytes: ByteArray,
        mergeRemote: (remoteBytes: ByteArray) -> ByteArray
    ) {
        commitLocalThenSync(uri, localBytes, mergeRemote).get(AWAIT_SYNC_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    private fun saveConflictCopy(r: Resolved, localBytes: ByteArray) {
        val suffix = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val conflictName = r.cacheFile.nameWithoutExtension + ".conflict-$suffix.kdbx"
        val conflictDir = File(context().cacheDir, "$LEGACY_CACHE_ROOT/conflicts")
        conflictDir.mkdirs()
        try {
            writeAtomically(File(conflictDir, conflictName), localBytes)
            val conflictUrl = r.remoteUrl.substringBeforeLast('/') + "/" + conflictName
            WebDavClient(r.config).put(conflictUrl, localBytes, null)
        } catch (_: Exception) {
            // Local conflict copy is still preserved even if uploading it fails
        }
    }

    fun testConnection(config: WebDavConfig, remotePath: String): String {
        val entries = listDirectory(config, remotePath)
        val kdbxCount = entries.count { !it.isDirectory && it.name.endsWith(".kdbx", ignoreCase = true) }
        return "OK (${entries.size} items, $kdbxCount .kdbx)"
    }

    fun clearCache(configId: String) {
        File(context().filesDir, "$MIRROR_ROOT/$configId").deleteRecursively()
        File(context().cacheDir, "$LEGACY_CACHE_ROOT/$configId").deleteRecursively()
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, ".tmp-${System.nanoTime()}")
        FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.flush()
            out.fd.sync()
        }
        if (target.exists() && !target.delete()) {
            tmp.delete()
            throw IOException("Unable to replace cached file: ${target.absolutePath}")
        }
        if (!tmp.renameTo(target)) {
            tmp.delete()
            throw IOException("Unable to commit cached file: ${target.absolutePath}")
        }
    }

    private fun hash(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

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

/**
 * Bridges WebDAV storage into KeePassDX's existing URI stream API.
 * callers do not need to know whether a database lives on SAF or WebDAV.
 *
 * All network I/O happens on the caller's thread; KeePassDX invokes load/save
 * from its background DatabaseTaskNotificationService.
 */
object WebDavSyncManager {

    private const val CACHE_ROOT = "webdav"
    private const val MAX_MERGE_ATTEMPTS = 3
    // Avoid repeating an ETag check inside the same open flow (ensureCached ->
    // credential prompt -> load). Saving always uses ETag CAS, so this short
    // freshness window never weakens conflict protection.
    private const val FRESH_WINDOW_MS = 3000L

    private var appContext: Context? = null
    @Volatile
    private var freshUrl: String? = null
    private var freshUntilMs = 0L

    @JvmStatic
    fun initialize(context: Context) {
        appContext = context.applicationContext
        WebDavLogger.setEnabled(appContext!!, WebDavConfigStore.loadDevMode(appContext!!))
    }

    fun appContextOrNull(): Context? = appContext

    private fun context(): Context =
        appContext ?: throw IllegalStateException("WebDavSyncManager.initialize() was not called")

    private fun resolve(uri: Uri): Resolved {
        val config = WebDavConfigStore.load(context(), uri.webDavConfigId())
        val path = uri.webDavRemotePath()
        return Resolved(config, path, config.resolveRemoteUrl(path), cachedFile(uri))
    }

    private data class Resolved(
        val config: WebDavConfig,
        val path: String,
        val remoteUrl: String,
        val cacheFile: File
    )

    /** Stable local cache file that keeps the original remote filename (used by FileDatabaseInfo). */
    fun cachedFile(uri: Uri): File {
        val configId = uri.webDavConfigId()
        val path = uri.webDavRemotePath()
        val dir = File(context().cacheDir, "$CACHE_ROOT/$configId/${hash(path).take(16)}")
        val name = path.substringAfterLast('/').ifEmpty { "vault.kdbx" }
        return File(dir, name)
    }

    private fun etagFile(cacheFile: File): File = File(cacheFile.parentFile, "${cacheFile.name}.etag")

    fun getStoredETag(uri: Uri): String? {
        val file = etagFile(cachedFile(uri))
        return if (file.exists()) file.readText().trim().ifEmpty { null } else null
    }

    private fun storeETag(cacheFile: File, etag: String?) {
        val file = etagFile(cacheFile)
        if (etag.isNullOrEmpty()) file.delete() else writeAtomically(file, etag.toByteArray(Charsets.UTF_8))
    }

    private fun effectiveETag(etag: String?, lastModified: Long): String? =
        etag ?: lastModified.takeIf { it > 0 }?.let { "${WebDavClient.LASTMOD_PREFIX}$it" }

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

    /** Ensures a local cache exists for a selected remote file (used by FileDatabaseInfo). */
    fun ensureCached(uri: Uri): File {
        val r = resolve(uri)
        if (r.cacheFile.isFile) return r.cacheFile
        return try {
            openInputStream(uri).use { /* download populates cache */ }
            r.cacheFile
        } catch (_: Exception) {
            r.cacheFile
        }
    }

    private fun markFresh(remoteUrl: String) {
        freshUrl = remoteUrl
        freshUntilMs = System.currentTimeMillis() + FRESH_WINDOW_MS
    }

    private fun isFresh(remoteUrl: String): Boolean =
        remoteUrl == freshUrl && System.currentTimeMillis() < freshUntilMs

    private fun log(message: String) {
        appContextOrNull()?.let { WebDavLogger.log(it, message) }
    }

    /**
     * Warms the local cache while the user enters the master password.
     * [knownETag] comes from the PROPFIND directory listing; when it matches
     * the cached ETag the server has not changed and no network call is needed.
     */
    fun prefetch(uri: Uri, knownETag: String? = null) {
        runCatching {
            val r = resolve(uri)
            if (r.cacheFile.isFile && knownETag != null && knownETag == getStoredETag(uri)) {
                markFresh(r.remoteUrl)
                log("prefetch cache matches PROPFIND ETag (no request): ${r.remoteUrl}")
                return
            }
            openInputStream(uri).use { /* download populates cache */ }
        }
    }

    fun openInputStream(uri: Uri): InputStream {
        val r = resolve(uri)
        val client = WebDavClient(r.config)
        val storedETag = getStoredETag(uri)
        try {
            if (isFresh(r.remoteUrl) && r.cacheFile.isFile) {
                log("openInputStream fresh cache (skip network): ${r.remoteUrl}")
                return FileInputStream(r.cacheFile)
            }
            val etagTag = storedETag?.takeIf { !it.startsWith(WebDavClient.LASTMOD_PREFIX) }
            if (r.cacheFile.isFile && etagTag != null) {
                // Single conditional GET: 304 -> reuse cache (1 RTT),
                // 200 -> fresh bytes directly (1 RTT instead of HEAD + GET).
                val conditional = try {
                    client.getIfChanged(r.remoteUrl, etagTag)
                } catch (e: WebDavHttpException) {
                    if (e.status == 501 || e.status == 400 || e.status == 405) null else throw e
                }
                if (conditional != null && conditional.notModified) {
                    log("openInputStream 304 cache hit: ${r.remoteUrl}")
                    markFresh(r.remoteUrl)
                    return FileInputStream(r.cacheFile)
                }
                if (conditional != null) {
                    writeAtomically(r.cacheFile, conditional.bytes)
                    storeETag(r.cacheFile, effectiveETag(conditional.etag, conditional.lastModified))
                    markFresh(r.remoteUrl)
                    return FileInputStream(r.cacheFile)
                }
            } else if (r.cacheFile.isFile && storedETag != null) {
                // Only a Last-Modified fallback tag: HEAD is cheaper than downloading.
                val head = try {
                    client.head(r.remoteUrl)
                } catch (_: WebDavException) {
                    null
                }
                if (head != null && effectiveETag(head.etag, head.lastModified) == storedETag) {
                    log("openInputStream Last-Modified cache hit: ${r.remoteUrl}")
                    markFresh(r.remoteUrl)
                    return FileInputStream(r.cacheFile)
                }
            }
            val response = client.get(r.remoteUrl)
            writeAtomically(r.cacheFile, response.bytes)
            storeETag(r.cacheFile, effectiveETag(response.etag, response.lastModified))
            markFresh(r.remoteUrl)
            return FileInputStream(r.cacheFile)
        } catch (e: WebDavNotFoundException) {
            r.cacheFile.delete()
            storeETag(r.cacheFile, null)
            freshUrl = null
            throw e
        } catch (e: IOException) {
            // Offline fallback: allow opening the last known good local copy
            if (e is WebDavHttpException || e is WebDavAuthException || e is WebDavConflictException) throw e
            if (r.cacheFile.isFile) return FileInputStream(r.cacheFile)
            throw WebDavException("Unable to download ${r.remoteUrl} and no local cache exists", e)
        }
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
                    val etag = uploadOnce(r, bytes, getStoredETag(uri))
                    writeAtomically(r.cacheFile, bytes)
                    storeETag(r.cacheFile, etag)
                    markFresh(r.remoteUrl)
                } catch (e: WebDavConflictException) {
                    saveConflictCopy(r, bytes)
                    throw e
                } finally {
                    uploadTemp.delete()
                }
            }
        }
    }

    /**
     * Uploads local ciphertext; on 412/409 downloads remote ciphertext and asks [mergeRemote]
     * to decrypt & merge both versions, then retries with the fresh ETag. Never blind-overwrites.
     */
    fun uploadWithAutoMerge(
        uri: Uri,
        localBytes: ByteArray,
        mergeRemote: (remoteBytes: ByteArray) -> ByteArray
    ) {
        val r = resolve(uri)
        val client = WebDavClient(r.config)
        var candidate = localBytes
        var expectedETag = getStoredETag(uri)

        repeat(MAX_MERGE_ATTEMPTS) { attempt ->
            try {
                val newETag = client.put(r.remoteUrl, candidate, expectedETag)
                    ?: client.head(r.remoteUrl)?.let { effectiveETag(it.etag, it.lastModified) }
                writeAtomically(r.cacheFile, candidate)
                storeETag(r.cacheFile, newETag)
                markFresh(r.remoteUrl)
                return
            } catch (e: WebDavConflictException) {
                if (attempt == MAX_MERGE_ATTEMPTS - 1) {
                    saveConflictCopy(r, candidate)
                    throw e
                }
                val remote = client.get(r.remoteUrl)
                expectedETag = effectiveETag(remote.etag, remote.lastModified)
                candidate = mergeRemote(remote.bytes)
            }
        }
    }

    private fun uploadOnce(r: Resolved, bytes: ByteArray, expectedETag: String?): String? =
        WebDavClient(r.config).put(r.remoteUrl, bytes, expectedETag)

    private fun saveConflictCopy(r: Resolved, localBytes: ByteArray) {
        val suffix = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val conflictName = r.cacheFile.nameWithoutExtension + ".conflict-$suffix.kdbx"
        val conflictDir = File(context().cacheDir, "$CACHE_ROOT/conflicts")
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
        val dir = File(context().cacheDir, "$CACHE_ROOT/$configId")
        dir.deleteRecursively()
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

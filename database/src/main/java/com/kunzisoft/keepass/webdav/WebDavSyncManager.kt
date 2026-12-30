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

    private var appContext: Context? = null

    @JvmStatic
    fun initialize(context: Context) {
        appContext = context.applicationContext
    }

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

    fun openInputStream(uri: Uri): InputStream {
        val r = resolve(uri)
        val client = WebDavClient(r.config)
        val storedETag = getStoredETag(uri)
        try {
            val remoteETag = try {
                client.head(r.remoteUrl)?.etag
            } catch (_: WebDavException) {
                null // some servers reject HEAD; fall through to GET
            }
            if (remoteETag != null && remoteETag == storedETag && r.cacheFile.isFile) {
                return FileInputStream(r.cacheFile)
            }
            val response = client.get(r.remoteUrl)
            writeAtomically(r.cacheFile, response.bytes)
            storeETag(r.cacheFile, response.etag)
            return FileInputStream(r.cacheFile)
        } catch (e: WebDavNotFoundException) {
            r.cacheFile.delete()
            storeETag(r.cacheFile, null)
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
                writeAtomically(r.cacheFile, candidate)
                storeETag(r.cacheFile, newETag)
                return
            } catch (e: WebDavConflictException) {
                if (attempt == MAX_MERGE_ATTEMPTS - 1) {
                    saveConflictCopy(r, candidate)
                    throw e
                }
                val remote = client.get(r.remoteUrl)
                expectedETag = remote.etag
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
        validateWebDavUrl(config.baseUrl, config.allowHttp)
        val url = config.resolveRemoteUrl(remotePath)
        val client = WebDavClient(config)
        val response = client.get(url)
        return "OK (${response.bytes.size} bytes, ETag=${response.etag ?: "none"})"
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

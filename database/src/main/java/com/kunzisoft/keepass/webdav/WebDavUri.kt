package com.kunzisoft.keepass.webdav

import android.net.Uri
import java.net.URL

const val WEBDAV_SCHEME = "webdav"

fun Uri.withWebDavScheme(): Boolean =
    scheme?.equals(WEBDAV_SCHEME, ignoreCase = true) == true

/**
 * Builds a virtual URI that KeePassDX can persist in its database history:
 * webdav://<configId>/<url-encoded-remote-path>
 * Credentials are never embedded in the URI.
 */
fun buildWebDavUri(configId: String, remotePath: String): Uri {
    require(WebDavConfig.isValidId(configId)) { "Invalid WebDAV config id" }
    val cleaned = normalizeRemotePath(remotePath)
    require(cleaned.isNotEmpty()) { "Empty WebDAV remote path" }
    require(cleaned.split('/').none { it == ".." }) { "Invalid WebDAV remote path" }
    return Uri.parse("$WEBDAV_SCHEME://$configId/${Uri.encode(cleaned)}")
}

fun normalizeRemotePath(path: String): String =
    path.trim().trimStart('/').replace('\\', '/')

fun Uri.webDavConfigId(): String {
    val id = host.orEmpty()
    require(WebDavConfig.isValidId(id)) { "Invalid WebDAV config id in URI: $this" }
    return id
}

fun Uri.webDavRemotePath(): String {
    val raw = path?.removePrefix("/").orEmpty()
    val decoded = Uri.decode(raw)
    val normalized = normalizeRemotePath(decoded)
    require(normalized.isNotEmpty()) { "Missing WebDAV remote path in URI: $this" }
    // Prevent directory traversal
    if (normalized.split('/').any { it == ".." }) {
        throw IllegalArgumentException("Invalid WebDAV remote path: $normalized")
    }
    return normalized
}

/**
 * Percent-encodes only non-ASCII characters in a URL while preserving existing
 * percent-escapes. Fixes IllegalArgumentException on non-ASCII WebDAV URLs
 * (Keepass2Android issue #3030).
 */
fun normalizeWebDavBaseUrl(raw: String): String {
    val trimmed = raw.trim().trimEnd('/')
    return buildString {
        val bytes = trimmed.toByteArray(Charsets.UTF_8)
        var i = 0
        while (i < bytes.size) {
            val v = bytes[i].toInt() and 0xFF
            if (v > 127) {
                append("%%%02X".format(v))
            } else {
                append(v.toChar())
            }
            i++
        }
    }
}

/** Joins a WebDAV base URL with an encoded remote path. */
fun WebDavConfig.resolveRemoteUrl(remotePath: String): String {
    require(baseUrl.startsWith("https://") || (allowHttp && baseUrl.startsWith("http://"))) {
        "WebDAV URL must use HTTPS (or explicitly enable HTTP)"
    }
    val base = normalizeWebDavBaseUrl(baseUrl)
    val encodedSegments = normalizeRemotePath(remotePath)
        .split('/')
        .filter { it.isNotEmpty() && it != "." && it != ".." }
        .joinToString("/") { Uri.encode(it) }
    return "$base/$encodedSegments"
}

fun WebDavConfig.isHttpAllowed(url: String): Boolean =
    url.startsWith("https://", ignoreCase = true) ||
        (allowHttp && url.startsWith("http://", ignoreCase = true))

fun validateWebDavUrl(url: String, allowHttp: Boolean) {
    val parsed = try { URL(url) } catch (e: Exception) {
        throw WebDavException("Invalid WebDAV URL", e)
    }
    when (parsed.protocol.lowercase()) {
        "https" -> { /* allowed */ }
        "http" -> if (!allowHttp) throw WebDavException("HTTPS required; enable HTTP explicitly for LAN servers")
        else -> throw WebDavException("Unsupported protocol: ${parsed.protocol}")
    }
}

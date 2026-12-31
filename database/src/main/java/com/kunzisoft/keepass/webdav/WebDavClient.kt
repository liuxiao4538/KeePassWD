package com.kunzisoft.keepass.webdav

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.ProtocolException
import java.net.URL
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.HostnameVerifier
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Minimal WebDAV HTTP client backed by HttpURLConnection (no extra dependencies).
 * Supports Basic and Digest auth, ETag conditional writes, redirects, and strict TLS by default.
 */
class WebDavClient(private val config: WebDavConfig) {

    data class Response(val bytes: ByteArray, val etag: String?, val lastModified: Long)

    data class Entry(
        val name: String,
        val remotePath: String,
        val isDirectory: Boolean,
        val size: Long?,
        val lastModified: Long?,
        val etag: String?
    )

    private val digestNonceCount = java.util.concurrent.atomic.AtomicInteger(0)

    fun get(url: String): Response = execute("GET", url, null, null, allowNotFound = false)!!

    fun head(url: String): Response? = execute("HEAD", url, null, null, allowNotFound = true)

    /** Lists immediate children of a WebDAV collection using PROPFIND Depth: 1. */
    fun propfind(url: String): List<Entry> {
        require(url.endsWith("/")) { "PROPFIND URL must end with '/': $url" }
        log("PROPFIND $url (Depth: 1)")
        val response = try {
            execute(
                method = "PROPFIND",
                initialUrl = url,
                body = PROPFIND_BODY.toByteArray(Charsets.UTF_8),
                expectedETag = null,
                allowNotFound = false,
                depth = 1,
                contentType = "application/xml; charset=utf-8"
            )!!
        } catch (e: WebDavHttpException) {
            // Some servers (e.g. strict nginx WebDAV configs) reject an explicit
            // <d:prop> list or the XML media type with 501/400/405. Retry once
            // with the minimal RFC 4918 allprop request and text/xml.
            if (e.status != 501 && e.status != 400 && e.status != 405) throw e
            log("PROPFIND explicit properties failed (HTTP ${e.status}), retrying minimal allprop")
            execute(
                method = "PROPFIND",
                initialUrl = url,
                body = PROPFIND_ALLPROP_BODY.toByteArray(Charsets.UTF_8),
                expectedETag = null,
                allowNotFound = false,
                depth = 1,
                contentType = "text/xml; charset=utf-8"
            )!!
        }
        return parsePropfind(response.bytes, url)
    }

    /**
     * Uploads bytes with ETag preconditions:
     * - expectedETag == null -> If-None-Match: * (create only, never overwrite)
     * - expectedETag != null -> If-Match: "<etag>" (or If-Unmodified-Since for lastmod fallback)
     * Returns the new ETag, if the server provided one.
     */
    fun put(url: String, bytes: ByteArray, expectedETag: String?): String? {
        // Never write an empty ciphertext: a truncated/0-byte upload is the primary
        // cause of unrecoverable KDBX corruption on unreliable WebDAV servers.
        require(bytes.isNotEmpty()) { "Refusing to upload an empty database" }
        val response = execute("PUT", url, bytes, expectedETag, allowNotFound = false)
        return response?.etag
    }

    private fun execute(
        method: String,
        initialUrl: String,
        body: ByteArray?,
        expectedETag: String?,
        allowNotFound: Boolean,
        depth: Int? = null,
        contentType: String = "application/octet-stream"
    ): Response? {
        validateWebDavUrl(initialUrl, config.allowHttp)
        var url = initialUrl
        var authScheme: String? = null // "Basic" or "Digest"
        var digestChallenge: Map<String, String>? = null

        for (redirectCount in 0..MAX_REDIRECTS) {
            val connection = openConnection(url, method)
            connection.setRequestProperty("Accept-Encoding", "identity")
            depth?.let { connection.setRequestProperty("Depth", it.toString()) }
            if (expectedETag != null && method == "PUT") {
                if (expectedETag.startsWith(LASTMOD_PREFIX)) {
                    // Servers that omit ETag: fall back to RFC 7232 date-based precondition.
                    val millis = expectedETag.removePrefix(LASTMOD_PREFIX).toLongOrNull()
                    if (millis != null) {
                        connection.setRequestProperty(
                            "If-Unmodified-Since",
                            SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply {
                                timeZone = TimeZone.getTimeZone("GMT")
                            }.format(Date(millis))
                        )
                    }
                } else {
                    // RFC 7232: entity-tags must be quoted; strip weak prefix for strong comparison.
                    val strongTag = expectedETag.removePrefix("W/").trim('"')
                    connection.setRequestProperty("If-Match", "\"$strongTag\"")
                }
            } else if (method == "PUT") {
                connection.setRequestProperty("If-None-Match", "*")
            }
            if (body != null) {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                connection.setRequestProperty("Content-Type", contentType)
            }
            when (authScheme) {
                "Basic" -> connection.setRequestProperty("Authorization", basicAuth())
                "Digest" -> digestChallenge?.let {
                    connection.setRequestProperty("Authorization", digestAuth(method, url, it))
                }
            }

            val started = System.currentTimeMillis()
            log("$method $url depth=$depth body=${body?.size ?: 0} auth=${WebDavLogger.maskAuth(connection.getRequestProperty("Authorization"))}")
            try {
                // Do NOT call connect() before writing a body: OkHttp's HttpURLConnection
                // may dispatch headers before the body is attached, which some WebDAV
                // servers (e.g.坚果云 nginx) answer with HTTP 501.
                if (body != null) {
                    connection.outputStream.use { out: OutputStream -> out.write(body) }
                }
                val status = connection.responseCode
                log("$method $url -> HTTP $status in ${System.currentTimeMillis() - started}ms etag=${connection.getHeaderField("ETag")} lastModified=${connection.getHeaderField("Last-Modified")} wwwAuth=${connection.getHeaderField("WWW-Authenticate")}")
                if (status in 300..399) {
                    val location = connection.getHeaderField("Location")
                        ?: throw WebDavException("Redirect without Location")
                    val next = URL(URL(url), location).toString()
                    // Never follow HTTPS -> HTTP downgrade unless explicitly allowed
                    validateWebDavUrl(next, config.allowHttp)
                    // Keep credentials only on the same origin
                    if (URL(url).host.equals(URL(next).host, ignoreCase = true) &&
                        URL(url).port == URL(next).port
                    ) {
                        // keep authScheme
                    } else {
                        authScheme = null
                        digestChallenge = null
                    }
                    drainQuietly(connection)
                    connection.disconnect()
                    url = next
                    continue
                }

                val challenge = connection.getHeaderField("WWW-Authenticate")
                if (status == HttpURLConnection.HTTP_UNAUTHORIZED) {
                    drainQuietly(connection)
                    connection.disconnect()
                    if (challenge != null && challenge.startsWith("Digest", ignoreCase = true) &&
                        authScheme != "Digest"
                    ) {
                        digestChallenge = parseDigestChallenge(challenge)
                        authScheme = "Digest"
                        continue
                    }
                    if (authScheme == null && config.username.isNotEmpty()) {
                        authScheme = "Basic"
                        continue
                    }
                    throw WebDavAuthException("Authentication failed (401)")
                }
                if (status == HttpURLConnection.HTTP_PRECON_FAILED ||
                    status == HttpURLConnection.HTTP_CONFLICT
                ) {
                    drainQuietly(connection)
                    connection.disconnect()
                    throw WebDavConflictException("Remote database changed (HTTP $status)")
                }
                if (status == HttpURLConnection.HTTP_NOT_FOUND) {
                    drainQuietly(connection)
                    connection.disconnect()
                    if (allowNotFound) return null
                    throw WebDavNotFoundException("Remote file not found (404)")
                }
                if (status >= 400) {
                    val message = try {
                        String(readStream(connection.errorStream, MAX_ERROR_BODY.toLong()), Charsets.UTF_8).take(200)
                    } catch (_: Exception) {
                        ""
                    }
                    log("$method $url error body: ${message.take(300)}")
                    connection.disconnect()
                    throw WebDavHttpException(status, message)
                }

                val etag = connection.getHeaderField("ETag")
                val lastModified = connection.getHeaderFieldDate("Last-Modified", 0L)
                val bytes = when (method) {
                    "HEAD" -> ByteArray(0)
                    else -> readStream(connection.inputStream, MAX_FILE_SIZE)
                }
                connection.disconnect()
                if (method == "GET" && bytes.isEmpty()) {
                    throw WebDavException("Empty response from server for $url")
                }
                return Response(bytes, etag, lastModified)
            } catch (e: IOException) {
                log("$method $url EXCEPTION ${e.javaClass.simpleName}: ${e.message}")
                connection.disconnect()
                if (e is WebDavException) throw e
                throw WebDavException("WebDAV $method failed for $url: ${e.message}", e)
            }
        }
        throw WebDavException("Too many redirects for $url")
    }

    private fun openConnection(url: String, method: String): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.instanceFollowRedirects = false
        setRequestMethod(connection, method)
        connection.connectTimeout = config.connectTimeoutMs
        connection.readTimeout = config.readTimeoutMs
        connection.useCaches = false
        if (connection is HttpsURLConnection && config.allowSelfSignedTls) {
            applyPermissiveTls(connection)
        }
        return connection
    }

    /**
     * Desktop JDK HttpURLConnection whitelists only GET/POST/HEAD/OPTIONS/PUT/DELETE/TRACE
     * and rejects WebDAV methods such as PROPFIND. Android's OkHttp-backed implementation
     * accepts arbitrary verbs, so the reflective fallback only kicks in on JVM runtimes
     * (unit tests / desktop tooling).
     */
    private fun setRequestMethod(connection: HttpURLConnection, method: String) {
        try {
            connection.requestMethod = method
            return
        } catch (e: ProtocolException) {
            var clazz: Class<*>? = connection.javaClass
            while (clazz != null) {
                val field = runCatching { clazz.getDeclaredField("method") }.getOrNull()
                if (field != null && field.type == String::class.java) {
                    field.isAccessible = true
                    field.set(connection, method)
                    return
                }
                clazz = clazz.superclass
            }
            throw e
        }
    }

    private fun applyPermissiveTls(connection: HttpsURLConnection) {
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
        connection.sslSocketFactory = sslContext.socketFactory
        connection.hostnameVerifier = HostnameVerifier { _, _ -> true }
    }

    private fun basicAuth(): String {
        val raw = "${config.username}:${config.password}".toByteArray(Charsets.UTF_8)
        return "Basic " + android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP)
    }

    private fun digestAuth(method: String, url: String, challenge: Map<String, String>): String {
        val realm = challenge["realm"].orEmpty()
        val nonce = challenge["nonce"].orEmpty()
        val opaque = challenge["opaque"]
        val algorithm = (challenge["algorithm"] ?: "MD5").uppercase(Locale.ROOT)
        val qop = challenge["qop"]?.split(',')?.map { it.trim() }?.firstOrNull { it == "auth" }
        val nc = String.format(Locale.ROOT, "%08x", digestNonceCount.incrementAndGet())
        val cnonce = ByteArray(8).also { SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it) }
        val uri = URL(url).let { it.file + if (it.query != null) "?${it.query}" else "" }

        val hash = { s: String -> hash(s, algorithm) }
        var ha1 = hash("${config.username}:$realm:${config.password}")
        if (algorithm.endsWith("-SESS")) {
            ha1 = hash("$ha1:$nonce:$cnonce")
        }
        val ha2 = hash("$method:$uri")
        val response = if (qop != null) {
            hash("$ha1:$nonce:$nc:$cnonce:$qop:$ha2")
        } else {
            hash("$ha1:$nonce:$ha2")
        }
        return buildString {
            append("Digest username=\"${escape(config.username)}\"")
            append(", realm=\"${escape(realm)}\"")
            append(", nonce=\"${escape(nonce)}\"")
            append(", uri=\"${escape(uri)}\"")
            append(", response=\"$response\"")
            append(", algorithm=$algorithm")
            if (qop != null) append(", qop=$qop, nc=$nc, cnonce=\"$cnonce\"")
            if (opaque != null) append(", opaque=\"${escape(opaque)}\"")
        }
    }

    private fun hash(value: String, algorithm: String): String {
        val alg = when {
            algorithm.startsWith("SHA-256") -> "SHA-256"
            algorithm.startsWith("SHA-512") -> "SHA-512"
            else -> "MD5"
        }
        val digest = MessageDigest.getInstance(alg).digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun escape(value: String): String = value.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun parseDigestChallenge(header: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        val content = header.removePrefix("Digest").trim()
        var i = 0
        while (i < content.length) {
            while (i < content.length && (content[i] == ',' || content[i] == ' ')) i++
            val eq = content.indexOf('=', i)
            if (eq < 0) break
            val key = content.substring(i, eq).trim().lowercase(Locale.ROOT)
            var cursor = eq + 1
            while (cursor < content.length && content[cursor] == ' ') cursor++
            val value = if (cursor < content.length && content[cursor] == '"') {
                cursor++
                val start = cursor
                while (cursor < content.length) {
                    if (content[cursor] == '\\') { cursor += 2; continue }
                    if (content[cursor] == '"') break
                    cursor++
                }
                content.substring(start, cursor).replace("\\\"", "\"").replace("\\\\", "\\")
                    .also { if (cursor < content.length) cursor++ }
            } else {
                val start = cursor
                while (cursor < content.length && content[cursor] != ',') cursor++
                content.substring(start, cursor).trim()
            }
            if (key.isNotEmpty()) result[key] = value
            i = cursor
        }
        return result
    }

    /**
     * RFC 4918 multistatus parser. Ignores DTDs and external entities to prevent XXE.
     */
    private fun parsePropfind(xml: ByteArray, directoryUrl: String): List<Entry> {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            try {
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            } catch (_: Exception) {
                // Parser may not support all features; disallow-doctype-decl is the critical one
            }
            setExpandEntityReferences(false)
        }
        val doc = factory.newDocumentBuilder().parse(xml.inputStream())
        val responses = doc.getElementsByTagNameNS("DAV:", "response")
        val basePath = runCatching { URL(directoryUrl).path }.getOrNull()?.trimEnd('/').orEmpty() + "/"
        val entries = mutableListOf<Entry>()

        for (i in 0 until responses.length) {
            val response = responses.item(i) as? Element ?: continue
            val href = directChildText(response, "href") ?: continue
            val rawPath = try {
                URL(URL(directoryUrl), href).path
            } catch (_: Exception) {
                href.substringBefore('?')
            }
            val decoded = try {
                URLDecoder.decode(rawPath, "UTF-8")
            } catch (_: Exception) {
                rawPath
            }
            val relative = when {
                decoded.startsWith(basePath, ignoreCase = true) -> decoded.substring(basePath.length)
                else -> decoded.substringAfterLast('/')
            }.trim('/')
            if (relative.isEmpty() || relative.contains("..")) continue

            val isDirectory = hasCollection(response)
            val size = propText(response, "getcontentlength")?.toLongOrNull()
            val etag = propText(response, "getetag")
            val lastModRaw = propText(response, "getlastmodified")
            val lastModified = parseHttpDate(lastModRaw)
            val name = relative.substringAfterLast('/')
            entries.add(Entry(name, relative + if (isDirectory) "/" else "", isDirectory, size, lastModified, etag))
        }
        return entries.sortedWith(compareBy<Entry> { !it.isDirectory }.thenBy { it.name.lowercase(Locale.ROOT) })
    }

    /** Reads a direct child of d:response (e.g. d:href). */
    private fun directChildText(parent: Element, localName: String): String? {
        val nodes = parent.getElementsByTagNameNS("DAV:", localName)
        for (i in 0 until nodes.length) {
            val node = nodes.item(i) ?: continue
            if (node.parentNode === parent) return node.textContent?.trim()?.ifEmpty { null }
        }
        return null
    }

    /**
     * Reads a DAV property from d:response/d:propstat/d:prop.
     * Servers may return multiple propstat blocks (200 OK and 404 Not Found),
     * so scan all of them and use the first property that carries a value.
     */
    private fun propText(response: Element, localName: String): String? {
        val props = response.getElementsByTagNameNS("DAV:", "prop")
        for (i in 0 until props.length) {
            val prop = props.item(i) as? Element ?: continue
            val nodes = prop.getElementsByTagNameNS("DAV:", localName)
            for (j in 0 until nodes.length) {
                val node = nodes.item(j) ?: continue
                if (node.parentNode === prop) {
                    val text = node.textContent?.trim()?.ifEmpty { null }
                    if (text != null) return text
                }
            }
        }
        return null
    }

    private fun hasCollection(response: Element): Boolean {
        val types = response.getElementsByTagNameNS("DAV:", "resourcetype")
        for (i in 0 until types.length) {
            val type = types.item(i) as? Element ?: continue
            if (type.getElementsByTagNameNS("DAV:", "collection").length > 0) return true
        }
        return false
    }

    private fun parseHttpDate(value: String?): Long? {
        if (value.isNullOrBlank()) return null
        val formats = listOf(
            "EEE, dd MMM yyyy HH:mm:ss 'GMT'",
            "EEE, dd-MMM-yy HH:mm:ss 'GMT'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'"
        )
        for (pattern in formats) {
            try {
                return SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("GMT")
                }.parse(value)?.time
            } catch (_: Exception) {
                // try next format
            }
        }
        return null
    }

    private fun drainQuietly(connection: HttpURLConnection) {
        try {
            readStream(connection.errorStream, MAX_ERROR_BODY.toLong())
        } catch (_: Exception) {
            // ignore
        }
    }

    private fun readStream(input: InputStream, limit: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0L
        input.use { stream ->
            while (true) {
                val read = stream.read(buffer)
                if (read <= 0) break
                total += read
                if (total > limit) throw WebDavException("Remote file exceeds size limit ($limit bytes)")
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray()
    }

    private fun log(message: String) {
        WebDavSyncManager.appContextOrNull()?.let { WebDavLogger.log(it, message) }
    }

    companion object {
        const val LASTMOD_PREFIX = "lastmod:"
        private const val MAX_REDIRECTS = 5
        private const val MAX_FILE_SIZE = 128L * 1024 * 1024
        private const val MAX_ERROR_BODY = 1024
        private const val PROPFIND_BODY =
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                "<d:propfind xmlns:d=\"DAV:\"><d:prop>" +
                "<d:resourcetype/><d:getcontentlength/><d:getlastmodified/><d:getetag/>" +
                "</d:prop></d:propfind>"
        private const val PROPFIND_ALLPROP_BODY =
            "<?xml version=\"1.0\" encoding=\"utf-8\"?><d:propfind xmlns:d=\"DAV:\"/>"
    }
}

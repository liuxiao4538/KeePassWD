package com.kunzisoft.keepass.webdav

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.xml.parsers.DocumentBuilderFactory
import okhttp3.ConnectionPool
import okhttp3.Credentials
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import org.w3c.dom.Element
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * WebDAV HTTP client backed by OkHttp.
 *
 * OkHttp is required because java.net.HttpURLConnection silently rewrites a
 * PROPFIND request with a body to POST when writing the body stream, which
 * makes compliant WebDAV servers (e.g. 坚果云 nginx) answer HTTP 501.
 * OkHttp sends the exact requested verb and supports HTTP/1.1, Basic and
 * Digest auth, ETag conditional writes, redirects and strict TLS by default.
 */
class WebDavClient(private val config: WebDavConfig) {

    data class Response(
        val bytes: ByteArray,
        val etag: String?,
        val lastModified: Long,
        val notModified: Boolean = false
    )

    data class Entry(
        val name: String,
        val remotePath: String,
        val isDirectory: Boolean,
        val size: Long?,
        val lastModified: Long?,
        val etag: String?
    )

    private val digestNonceCount = java.util.concurrent.atomic.AtomicInteger(0)
    internal val client: OkHttpClient = obtainClient()

    private fun obtainClient(): OkHttpClient {
        val key = ClientKey(config.allowSelfSignedTls, config.connectTimeoutMs, config.readTimeoutMs)
        return sharedClients.computeIfAbsent(key) { buildClient() }
    }

    private fun buildClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(config.connectTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
        .readTimeout(config.readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
        .writeTimeout(config.readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
        .connectionPool(sharedConnectionPool)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        // HTTP/1.1 avoids HTTP/2 authentication failures on some servers (Keepass2Android #747)
        .protocols(listOf(Protocol.HTTP_1_1))
        .apply {
            if (config.allowSelfSignedTls) {
                val trustManager = object : X509TrustManager {
                    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                }
                val sslContext = SSLContext.getInstance("TLS")
                sslContext.init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
                sslSocketFactory(sslContext.socketFactory, trustManager)
                hostnameVerifier(HostnameVerifier { _, _ -> true })
            }
        }
        .build()

    fun get(url: String): Response = execute("GET", url, null, null, allowNotFound = false)!!

    /**
     * Conditional GET: returns a Response with [Response.notModified] = true on
     * HTTP 304 (local cache is still current), otherwise fresh bytes.
     * Avoids the extra HEAD round trip and avoids downloading unchanged KDBX files.
     */
    fun getIfChanged(url: String, expectedETag: String): Response? =
        execute("GET", url, null, null, allowNotFound = false, ifNoneMatch = expectedETag)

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
        contentType: String = "application/octet-stream",
        ifNoneMatch: String? = null
    ): Response? {
        validateWebDavUrl(initialUrl, config.allowHttp)
        var url = initialUrl
        // Pre-authenticate Basic to save one 401 round trip on every request.
        // Servers requiring Digest still answer 401 with a Digest challenge and
        // the loop below switches scheme automatically.
        var authScheme: String? = if (config.username.isNotEmpty()) "Basic" else null
        var digestChallenge: Map<String, String>? = null

        for (redirectCount in 0..MAX_REDIRECTS) {
            val requestBody: RequestBody? = body?.let { RequestBody.create(MediaType.parse(contentType), it) }
            val builder = Request.Builder()
                .url(url)
                .header("Accept-Encoding", "identity")
            depth?.let { builder.header("Depth", it.toString()) }
            if (expectedETag != null && method == "PUT") {
                if (expectedETag.startsWith(LASTMOD_PREFIX)) {
                    // Servers that omit ETag: fall back to RFC 7232 date-based precondition.
                    val millis = expectedETag.removePrefix(LASTMOD_PREFIX).toLongOrNull()
                    if (millis != null) {
                        builder.header("If-Unmodified-Since", formatHttpDate(millis))
                    }
                } else {
                    builder.header("If-Match", formatETag(expectedETag))
                }
            } else if (method == "PUT") {
                builder.header("If-None-Match", "*")
            } else if (ifNoneMatch != null && method == "GET") {
                if (ifNoneMatch.startsWith(LASTMOD_PREFIX)) {
                    val millis = ifNoneMatch.removePrefix(LASTMOD_PREFIX).toLongOrNull()
                    if (millis != null) {
                        builder.header("If-Modified-Since", formatHttpDate(millis))
                    }
                } else {
                    builder.header("If-None-Match", formatETag(ifNoneMatch))
                }
            }
            when (authScheme) {
                "Basic" -> builder.header("Authorization", basicAuth())
                "Digest" -> digestChallenge?.let {
                    builder.header("Authorization", digestAuth(method, url, it))
                }
            }
            builder.method(method, requestBody)
            val request = builder.build()

            val started = System.currentTimeMillis()
            log("$method ${request.url()} depth=$depth body=${body?.size ?: 0} auth=${WebDavLogger.maskAuth(request.header("Authorization"))}")
            try {
                val httpResponse = client.newCall(request).execute()
                try {
                    val status = httpResponse.code()
                    log("$method ${request.url()} -> HTTP $status in ${System.currentTimeMillis() - started}ms etag=${httpResponse.header("ETag")} lastModified=${httpResponse.header("Last-Modified")} wwwAuth=${httpResponse.header("WWW-Authenticate")}")
                    if (status in 300..399 && status != 304) {
                        val location = httpResponse.header("Location")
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
                            authScheme = if (config.username.isNotEmpty()) "Basic" else null
                            digestChallenge = null
                        }
                        url = next
                        continue
                    }

                    if (status == 304) {
                        if (method == "GET" && ifNoneMatch != null) {
                            log("$method ${request.url()} -> 304 Not Modified (cache hit)")
                            return Response(
                                ByteArray(0),
                                httpResponse.header("ETag"),
                                httpResponse.header("Last-Modified")?.let { parseHttpDate(it) } ?: 0L,
                                notModified = true
                            )
                        }
                        throw WebDavHttpException(304, "Unexpected 304 Not Modified")
                    }

                    val challenge = httpResponse.header("WWW-Authenticate")
                    if (status == 401) {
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
                    if (status == 412 || status == 409) {
                        throw WebDavConflictException("Remote database changed (HTTP $status)")
                    }
                    if (status == 404) {
                        if (allowNotFound) return null
                        throw WebDavNotFoundException("Remote file not found (404)")
                    }
                    if (status >= 400) {
                        val message = runCatching {
                            httpResponse.body()?.string()?.take(MAX_ERROR_BODY)?.take(200).orEmpty()
                        }.getOrDefault("")
                        log("$method ${request.url()} error body: ${message.take(300)}")
                        throw WebDavHttpException(status, message)
                    }

                    val etag = httpResponse.header("ETag")
                    val lastModified = httpResponse.header("Last-Modified")?.let { parseHttpDate(it) } ?: 0L
                    val bytes = when (method) {
                        "HEAD" -> ByteArray(0)
                        else -> readStream(
                            httpResponse.body()?.byteStream()
                                ?: throw WebDavException("Empty response body for $url"),
                            MAX_FILE_SIZE
                        )
                    }
                    if (method == "GET" && bytes.isEmpty()) {
                        throw WebDavException("Empty response from server for $url")
                    }
                    return Response(bytes, etag, lastModified)
                } finally {
                    httpResponse.close()
                }
            } catch (e: IOException) {
                log("$method ${request.url()} EXCEPTION ${e.javaClass.simpleName}: ${e.message}")
                if (e is WebDavException) throw e
                throw WebDavException("WebDAV $method failed for $url: ${e.message}", e)
            }
        }
        throw WebDavException("Too many redirects for $url")
    }

    private fun basicAuth(): String =
        Credentials.basic(config.username, config.password, Charsets.UTF_8)

    /**
     * Mirror the quoting style of the ETag received from the server. RFC 7232
     * requires quoted entity-tags, but some servers (e.g. 坚果云) issue opaque
     * unquoted ETags and answer 412 / full 200 when quotes are added.
     */
    private fun formatETag(etag: String): String {
        val quoted = etag.startsWith("\"") || etag.startsWith("W/\"") || etag.contains('"')
        val strongTag = etag.removePrefix("W/").trim('"')
        return if (quoted) "\"$strongTag\"" else strongTag
    }

    private fun formatHttpDate(millis: Long): String =
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("GMT")
        }.format(Date(millis))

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

    private data class ClientKey(
        val allowSelfSignedTls: Boolean,
        val connectTimeoutMs: Int,
        val readTimeoutMs: Int
    )

    companion object {
        const val LASTMOD_PREFIX = "lastmod:"
        // Reuse TCP/TLS connections across HEAD/GET/PUT/PROPFIND and across screens.
        // Recreating an OkHttpClient per operation forces a fresh TLS handshake
        // (~150-200 ms on 坚果云) on every single request.
        private val sharedConnectionPool = ConnectionPool(8, 5, TimeUnit.MINUTES)
        private val sharedClients = ConcurrentHashMap<ClientKey, OkHttpClient>()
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

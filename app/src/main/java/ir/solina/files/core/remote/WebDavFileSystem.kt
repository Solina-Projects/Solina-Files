package ir.solina.files.core.remote

import androidx.annotation.StringRes
import com.burgstaller.okhttp.AuthenticationCacheInterceptor
import com.burgstaller.okhttp.CachingAuthenticatorDecorator
import com.burgstaller.okhttp.DispatchingAuthenticator
import com.burgstaller.okhttp.basic.BasicAuthenticator
import com.burgstaller.okhttp.digest.CachingAuthenticator
import com.burgstaller.okhttp.digest.Credentials
import com.burgstaller.okhttp.digest.DigestAuthenticator
import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.w3c.dom.Element
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.net.URLDecoder
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import javax.xml.parsers.DocumentBuilderFactory

class WebDavFileSystem(private val c: RemoteConnection) : RemoteFileSystem {
    override val exactFileSizes: Boolean get() = true

    private val https = c.protocol == RemoteProtocol.WEBDAVS
    private var http: OkHttpClient? = null
    private var trust: PinningTrust? = null

    override fun connect() {
        val builder = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
        if (!c.anonymous) {
            val creds = Credentials(c.username, c.password)
            val cache = ConcurrentHashMap<String, CachingAuthenticator>()
            val auth = DispatchingAuthenticator.Builder()
                .with("digest", DigestAuthenticator(creds))
                .with("basic", BasicAuthenticator(creds))
                .build()
            builder.authenticator(CachingAuthenticatorDecorator(auth, cache)).addInterceptor(AuthenticationCacheInterceptor(cache))
        }
        if (https) {
            val t = PinningTrust(c.hostKey.takeIf { it.isNotBlank() })
            trust = t
            val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(t), null) }
            builder.sslSocketFactory(ssl.socketFactory, t)
            // Keep the platform hostname verifier, including for explicitly trusted certificates.
        }
        http = builder.build()
        val probe = try {
            propfind(c.initialPath.ifBlank { "/" }, depth = 0, allowMissing = true)
        } catch (e: SSLHandshakeException) {
            val t = trust
            throw when {
                t?.changed == true -> RemoteHostKeyChangedException(tr(R.string.remote_certificate_changed), t.presented)
                else -> RemoteConnectException(tr(R.string.remote_tls_failed, e.message), e)
            }
        } catch (e: IOException) {
            throw if (e is RemoteAuthException) e else RemoteConnectException(tr(R.string.remote_cant_reach_reason, "${c.host}:${c.port}", e.message ?: e.javaClass.simpleName), e)
        }
        if (probe.size != 1 || !probe.single().isDirectory ||
            probe.single().path != RemotePaths.commandPath(c.initialPath.ifBlank { "/" }))
            throw IOException(tr(R.string.remote_not_webdav_folder, c.initialPath))
    }

    override fun newlyTrustedHostKey(): String? = trust?.takeIf { it.pin == null && !it.systemTrusted }?.presented

    override val isConnected: Boolean get() = http != null

    private fun client() = http ?: throw IOException(tr(R.string.remote_not_connected))

    private fun url(path: String, folder: Boolean = false): HttpUrl {
        val b = HttpUrl.Builder().scheme(if (https) "https" else "http").host(c.host).port(c.port)
        val segments = RemotePaths.commandPath(path).removePrefix("/").split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) b.addPathSegment("") else segments.forEach { b.addPathSegment(it) }
        if (folder && segments.isNotEmpty()) b.addPathSegment("")
        return b.build()
    }

    private fun call(request: Request): Response {
        var r = client().newCall(request).execute()
        // Only a same-origin slash canonicalization of a read may be followed.
        // Never send authorization or replay a write to a redirected host.
        if (r.code in listOf(301, 302, 307, 308) && request.method in listOf("GET", "PROPFIND")) {
            val next = r.header("Location")?.let { request.url.resolve(it) }
            if (next != null && next.scheme == request.url.scheme && next.host == request.url.host &&
                next.port == request.url.port && next.encodedPath.trimEnd('/') == request.url.encodedPath.trimEnd('/') &&
                next.encodedQuery == request.url.encodedQuery) {
                r.close()
                r = client().newCall(request.newBuilder().url(next).build()).execute()
            }
        }
        if (r.code == 401) {
            r.close()
            throw RemoteAuthException(if (c.anonymous) tr(R.string.remote_needs_login) else tr(R.string.remote_wrong_login))
        }
        return r
    }

    private fun fail(r: Response, @StringRes what: Int): Nothing {
        val code = r.code
        r.close()
        throw when (code) {
            403 -> IOException(tr(R.string.remote_access_denied))
            404 -> IOException(tr(R.string.remote_not_found))
            405 -> IOException(tr(R.string.remote_not_allowed_here, tr(what)))
            409 -> IOException(tr(R.string.remote_parent_missing))
            412 -> IOException(tr(R.string.remote_already_exists))
            423 -> IOException(tr(R.string.remote_locked))
            507 -> IOException(tr(R.string.remote_server_full))
            else -> IOException(tr(R.string.common_failed, tr(what), "HTTP $code"))
        }
    }

    private fun propfind(path: String, depth: Int, allowMissing: Boolean = false): List<RemoteEntry> {
        val body = PROPFIND_BODY.toRequestBody(XML)
        val r = call(Request.Builder().url(url(path, folder = depth == 1)).method("PROPFIND", body)
            .header("Depth", depth.toString()).build())
        r.use {
            if (r.code == 404 && allowMissing) return emptyList()
            if (r.code != 207) fail(r, R.string.remote_op_listing)
            return parseMultistatus(r.body.byteStream(), strict = true, origin = r.request.url)
        }
    }

    override fun list(path: String): List<RemoteEntry> = listForSync(path)

    override fun listForSync(path: String): List<RemoteEntry> {
        val self = RemotePaths.commandPath(path)
        val entries = propfind(path, depth = 1)
        val own = entries.filter { it.path == self }
        if (own.size != 1 || !own.single().isDirectory) throw IOException(tr(R.string.sync_preview_unreadable, path))
        return RemotePaths.checkedListing(self, entries.filter { it.path != self })
    }

    override fun stat(path: String): RemoteEntry? {
        val entries = propfind(path, depth = 0, allowMissing = true)
        if (entries.isEmpty()) return null
        if (entries.size != 1 || entries.single().path != RemotePaths.commandPath(path))
            throw IOException(tr(R.string.remote_unsafe_listing))
        return entries.single()
    }

    private fun get(path: String): Response {
        val r = call(Request.Builder().url(url(path)).header("Accept-Encoding", "identity").get().build())
        if (r.code != 200) fail(r, R.string.remote_op_download)
        val encoding = r.header("Content-Encoding")
        if (!encoding.isNullOrBlank() && !encoding.equals("identity", true)) {
            r.close()
            throw IOException(tr(R.string.remote_stream_invalid))
        }
        return r
    }

    override fun openInput(path: String): InputStream {
        val r = get(path)
        return object : FilterInputStream(r.body.byteStream()) {
            override fun close() {
                try { super.close() } finally { r.close() }
            }
        }
    }

    private fun receive(path: String, into: OutputStream, expected: Long, hashing: Boolean, onBytes: (Long) -> Unit): RemoteReceipt =
        get(path).use { r ->
            val length = r.body.contentLength()
            if (expected >= 0 && length >= 0 && expected != length)
                throw IOException(tr(R.string.remote_stream_invalid))
            if (expected < 0 && length < 0 && r.protocol in listOf(Protocol.HTTP_1_0, Protocol.HTTP_1_1) &&
                !r.header("Transfer-Encoding").equals("chunked", true))
                throw IOException(tr(R.string.remote_stream_invalid))
            r.body.byteStream().use { RemoteStreamPump.copy(it, into, if (expected >= 0) expected else length, hashing, onBytes = onBytes) }
        }

    override fun download(path: String, into: OutputStream, onBytes: (Long) -> Unit) {
        receive(path, into, -1, false, onBytes)
    }

    override fun downloadChecked(path: String, into: OutputStream, expected: Long, onBytes: (Long) -> Unit): RemoteReceipt =
        receive(path, into, expected, true, onBytes)

    override fun upload(from: InputStream, path: String, onBytes: (Long) -> Unit) =
        put(from, path, onBytes, false)

    override fun uploadForSync(from: InputStream, path: String, onBytes: (Long) -> Unit) =
        put(from, path, onBytes, true)

    private fun put(from: InputStream, path: String, onBytes: (Long) -> Unit, createOnly: Boolean) {
        val body = object : RequestBody() {
            override fun contentType() = OCTET
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                // OkHttp owns the request sink and its lifetime.
                RemoteStreamPump.copy(from, sink.outputStream(), onBytes = onBytes)
            }
        }
        call(Request.Builder().url(url(path)).put(body).apply { if (createOnly) header("If-None-Match", "*") }.build()).use { r -> if (!r.isSuccessful) fail(r, R.string.remote_op_upload) }
    }

    override fun mkdir(path: String) {
        call(Request.Builder().url(url(path, folder = true)).method("MKCOL", null).build()).use { r -> if (r.code != 201) fail(r, R.string.remote_op_mkdir) }
    }

    override fun delete(path: String, recursive: Boolean) {
        val e = stat(path) ?: throw IOException(tr(R.string.remote_not_found))
        if (e.isDirectory && !recursive && list(path).isNotEmpty()) throw IOException(tr(R.string.remote_folder_not_empty))
        call(Request.Builder().url(url(path, e.isDirectory)).delete().build()).use { r -> if (!r.isSuccessful) fail(r, R.string.remote_op_delete) }
    }

    override val syncNoReplaceRename: Boolean get() = true

    override fun rename(from: String, to: String) {
        val folder = stat(from)?.isDirectory == true
        val request = Request.Builder().url(url(from, folder)).method("MOVE", null)
            .header("Destination", url(to, folder).toString())
            .header("Overwrite", "F")
            .build()
        call(request).use { r -> if (r.code != 201 && r.code != 204) fail(r, R.string.remote_op_rename) }
    }

    override fun close() {
        http?.let {
            it.dispatcher.executorService.shutdown()
            it.connectionPool.evictAll()
        }
        http = null
    }

    private class PinningTrust(val pin: String?) : X509TrustManager {
        private val system: X509TrustManager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(null as KeyStore?) }.trustManagers.filterIsInstance<X509TrustManager>().first()
        @Volatile var presented: String? = null
        @Volatile var systemTrusted = false
        @Volatile var changed = false

        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = throw CertificateException("No client certificates")

        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
            presented = fingerprint(chain[0])
            systemTrusted = runCatching { system.checkServerTrusted(chain, authType) }.isSuccess
            if (systemTrusted && pin == null) return
            chain[0].checkValidity()
            when {
                pin != null && pin == presented -> return
                else -> {
                    changed = true
                    throw CertificateException("Certificate changed: $presented")
                }
            }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers
    }

    companion object {
        private val XML = "application/xml; charset=utf-8".toMediaType()
        private val OCTET = "application/octet-stream".toMediaType()
        private const val PROPFIND_BODY =
            """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/><d:getlastmodified/></d:prop></d:propfind>"""

        fun fingerprint(cert: X509Certificate): String =
            MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString(":") { "%02X".format(Locale.ROOT, it) }

        private const val MAX_XML = 8 * 1024 * 1024

        private fun invalidListing(): Nothing = throw IOException(tr(R.string.remote_unsafe_listing))

        private fun children(element: Element, local: String): List<Element> =
            (0 until element.childNodes.length).mapNotNull { element.childNodes.item(it) as? Element }
                .filter { it.namespaceURI == "DAV:" && it.localName == local }

        /**
         * Bounded UTF-8 only; reject all DTDs before the platform parser and
         * disable external resolution independently of parser-specific features.
         */
        internal fun parseMultistatus(xml: InputStream, strict: Boolean = false, origin: HttpUrl? = null): List<RemoteEntry> {
            val raw = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            var empty = 0
            while (true) {
                val n = xml.read(buffer)
                if (n < 0) break
                if (n == 0) { if (++empty >= 16) invalidListing(); continue }
                empty = 0
                if (n > MAX_XML - raw.size()) invalidListing()
                raw.write(buffer, 0, n)
            }
            val bytes = raw.toByteArray()
            NativeDavListing.parse(bytes, strict)?.let { rows ->
                val paths = HashSet<String>()
                return rows.map { row ->
                    val path = decodeHref(row.href, origin)
                    if (!paths.add(path)) invalidListing()
                    RemoteEntry(RemotePaths.name(path).ifEmpty { "/" }, path, row.directory, row.size, parseDate(row.modified))
                }
            }
            val text = try {
                Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            } catch (_: Exception) { invalidListing() }
            if ("<!DOCTYPE" in text || '\u0000' in text) invalidListing()
            val doc = try {
                DocumentBuilderFactory.newInstance().apply {
                    isNamespaceAware = true
                    // Android and desktop DOM providers differ in optional feature support.
                    runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                    runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                    runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
                    isExpandEntityReferences = false
                }.newDocumentBuilder().apply {
                    setEntityResolver { _, _ -> throw SAXException("External entities are forbidden") }
                }.parse(InputSource(StringReader(text.removePrefix("\uFEFF"))))
            } catch (_: Exception) { invalidListing() }
            val root = doc.documentElement ?: invalidListing()
            if (root.namespaceURI != "DAV:" || root.localName != "multistatus") invalidListing()
            val responses = children(root, "response")
            if (responses.size > 50_000) invalidListing()
            val out = ArrayList<RemoteEntry>()
            val paths = HashSet<String>()
            for (r in responses) {
                val href = children(r, "href").singleOrNull()?.textContent?.trim()
                if (href.isNullOrEmpty()) invalidListing()
                val path = decodeHref(href, origin)
                if (!paths.add(path)) invalidListing()
                val responseStatus = children(r, "status").singleOrNull()?.textContent
                if (responseStatus != null && !successful(responseStatus)) invalidListing()
                var isDir = false
                var typeKnown = false
                var sizeKnown = false
                var size = 0L
                var modified = 0L
                for (ps in children(r, "propstat")) {
                    if (!successful(children(ps, "status").singleOrNull()?.textContent.orEmpty())) continue
                    val props = children(ps, "prop").singleOrNull() ?: invalidListing()
                    for (type in children(props, "resourcetype")) {
                        val dir = children(type, "collection").isNotEmpty()
                        if (typeKnown && isDir != dir) invalidListing()
                        isDir = dir; typeKnown = true
                    }
                    for (length in children(props, "getcontentlength")) {
                        val n = length.textContent.trim().toLongOrNull() ?: invalidListing()
                        if (n < 0 || (sizeKnown && n != size)) invalidListing()
                        size = n; sizeKnown = true
                    }
                    children(props, "getlastmodified").singleOrNull()?.textContent?.trim()?.let { modified = parseDate(it) }
                }
                if (strict && (!typeKnown || (!isDir && !sizeKnown))) invalidListing()
                out += RemoteEntry(RemotePaths.name(path).ifEmpty { "/" }, path, isDir, if (isDir) 0 else size, modified)
            }
            return out
        }

        private fun successful(status: String) = Regex("""HTTP/\d+(?:\.\d+)? 200(?:\s.*)?""").matches(status.trim())

        internal fun decodeHref(href: String, origin: HttpUrl? = null): String {
            val uri = try { URI(href) } catch (_: Exception) { invalidListing() }
            if (uri.rawQuery != null || uri.rawFragment != null || uri.rawUserInfo != null) invalidListing()
            if (uri.isAbsolute || uri.rawAuthority != null) {
                if (origin == null || uri.scheme != origin.scheme || !uri.host.equals(origin.host, true) ||
                    (if (uri.port < 0) if (uri.scheme == "https") 443 else 80 else uri.port) != origin.port)
                    invalidListing()
            }
            val raw = uri.rawPath ?: invalidListing()
            if (!raw.startsWith('/') || Regex("(?i)%2f|%5c").containsMatchIn(raw)) invalidListing()
            val decoded = try { URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") } catch (_: Exception) { invalidListing() }
            if (decoded.contains('\uFFFD') || decoded.removePrefix("/").trimEnd('/').split('/').any {
                it.isNotEmpty() && !RemotePaths.validChild(it)
            } || "//" in decoded) invalidListing()
            return RemotePaths.commandPath(decoded)
        }

        private fun parseDate(text: String): Long = runCatching {
            SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply { timeZone = TimeZone.getTimeZone("GMT") }.parse(text)?.time
        }.getOrNull() ?: 0L
    }
}

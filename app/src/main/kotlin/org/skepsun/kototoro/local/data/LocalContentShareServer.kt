package org.skepsun.kototoro.local.data

import android.content.Context
import android.net.Uri
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.skepsun.kototoro.core.util.ext.printStackTraceDebug
import org.skepsun.kototoro.local.data.input.LocalContentParser
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentPage
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.util.runCatchingCancellable
import org.skepsun.kototoro.video.dlna.NetworkUtils
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.SecureRandom
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Phone-side LAN server that exposes local downloaded content to a linked TV.
 * Bound to the LAN interface only; every request must carry the token exchanged over the
 * authenticated pairing channel. No directory listing without token.
 */
@Singleton
class LocalContentShareServer @Inject constructor(
    @ApplicationContext private val context: Context,
    private val localMangaRepository: LocalMangaRepository,
    private val storageManager: LocalStorageManager,
) {
    private val lock = Any()
    @Volatile private var server: Server? = null
    @Volatile private var token: String = loadOrCreateToken()

    // Persisted so a manifest exchanged during sync stays valid across app restarts;
    // the preferred fixed port below keeps the advertised endpoint stable too.
    private fun loadOrCreateToken(): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_TOKEN, null)
        if (saved != null && TOKEN_PATTERN.matches(saved)) return saved
        val created = generateToken()
        prefs.edit().putString(KEY_TOKEN, created).apply()
        return created
    }

    val currentToken: String get() = token
    val isRunning: Boolean get() = server != null

    fun ensureStarted(): Int = synchronized(lock) {
        server?.let { return it.listeningPort }
        val ip = NetworkUtils.getWifiIpAddress(context)
            ?: throw IllegalStateException("No LAN address")
        var http: Server? = null
        var lastError: Exception? = null
        for (port in PREFERRED_PORTS) {
            try {
                val candidate = Server(ip, port)
                candidate.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
                http = candidate
                break
            } catch (e: Exception) {
                lastError = e
            }
        }
        if (http == null) {
            val fallback = Server(ip, 0)
            fallback.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            http = fallback
        }
        server = http
        startSsdp(ip, http.listeningPort)
        Log.i(TAG, "Local content share server started on $ip:${http.listeningPort}")
        http.listeningPort
    }

    fun stop() = synchronized(lock) {
        runCatching { server?.stop() }
        server = null
        stopSsdp()
    }

    fun rotateToken(): String = synchronized(lock) {
        token = generateToken()
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_TOKEN, token).apply()
        token
    }

    fun endpoint(): Pair<String, Int>? {
        val s = server ?: return null
        return (s.hostName.ifBlank { NetworkUtils.getWifiIpAddress(context) ?: return null }) to s.listeningPort
    }

    @Volatile private var ssdpThread: Thread? = null

    private fun startSsdp(ip: String, port: Int) {
        stopSsdp()
        val t = Thread({
            try {
                val group = java.net.InetAddress.getByName("239.255.255.250")
                val socket = java.net.DatagramSocket()
                socket.reuseAddress = true
                val uuid = "uuid:kototoro-${android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID) ?: "local"}"
                fun notifyBytes(nt: String, location: String, usn: String): ByteArray = buildString {
                    append("NOTIFY * HTTP/1.1\r\n")
                    append("HOST: 239.255.255.250:1900\r\n")
                    append("CACHE-CONTROL: max-age=1800\r\n")
                    append("LOCATION: $location\r\n")
                    append("NT: $nt\r\n")
                    append("NTS: ssdp:alive\r\n")
                    append("USN: $usn\r\n\r\n")
                }.toByteArray()
                while (!Thread.currentThread().isInterrupted) {
                    val dlnaLocation = "http://$ip:$port/dlna/description.xml?token=$token"
                    val manifestLocation = "http://$ip:$port/v1/manifest?token=$token"
                    val packets = listOf(
                        notifyBytes("upnp:rootdevice", dlnaLocation, "$uuid::upnp:rootdevice"),
                        notifyBytes("urn:schemas-upnp-org:device:MediaServer:1", dlnaLocation, "$uuid::urn:schemas-upnp-org:device:MediaServer:1"),
                        notifyBytes("urn:schemas-upnp-org:service:ContentDirectory:1", dlnaLocation, "$uuid::urn:schemas-upnp-org:service:ContentDirectory:1"),
                        notifyBytes("urn:schemas-upnp-org:service:ConnectionManager:1", dlnaLocation, "$uuid::urn:schemas-upnp-org:service:ConnectionManager:1"),
                        notifyBytes("urn:kototoro:service:LocalContent:1", manifestLocation, "$uuid::urn:kototoro:service:LocalContent:1"),
                    )
                    for (bytes in packets) {
                        runCatching { socket.send(java.net.DatagramPacket(bytes, bytes.size, group, 1900)) }
                    }
                    Thread.sleep(30_000)
                }
                socket.close()
            } catch (_: InterruptedException) {
            } catch (e: Exception) {
                Log.w(TAG, "SSDP announce stopped: ${e.message}")
            }
        }, "kototoro-ssdp")
        t.isDaemon = true
        ssdpThread = t
        t.start()
    }

    private fun stopSsdp() {
        ssdpThread?.interrupt()
        ssdpThread = null
    }

    private fun authorizeDlna(session: NanoHTTPD.IHTTPSession): Boolean {
        val provided = session.parms["token"] ?: session.headers["x-kototoro-token"]
        return provided != null && constantTimeEquals(provided, token)
    }

    private fun authorize(session: NanoHTTPD.IHTTPSession): Boolean {
        val q = session.parameters["token"]?.firstOrNull()
        val h = session.headers["x-kototoro-token"]
        val provided = q ?: h
        return provided != null && constantTimeEquals(provided, token)
    }

    private inner class Server(val hostName: String, port: Int = 0) : NanoHTTPD(hostName, port) {
        override fun serve(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
            if (session.uri.startsWith("/dlna/")) {
                val body = if (session.method == NanoHTTPD.Method.POST) {
                    runCatching { session.inputStream?.readBytes()?.decodeToString() ?: "" }.getOrDefault("")
                } else {
                    ""
                }
                if (!authorizeDlna(session)) {
                    return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.UNAUTHORIZED, "text/plain", "unauthorized")
                }
                return try {
                    serveDlna(session, body)
                } catch (e: Exception) {
                    e.printStackTraceDebug()
                    NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.INTERNAL_ERROR, "text/plain", "error")
                }
            }
            if (!authorize(session)) {
                return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.UNAUTHORIZED, "text/plain", "unauthorized")
            }
            return try {
                when {
                    session.uri == "/v1/ping" -> NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "application/json", "{\"ok\":true}")
                    session.uri == "/v1/manifest" -> serveManifest()
                    session.uri.startsWith("/v1/manga/") -> serveMangaDetails(session.uri.removePrefix("/v1/manga/").substringBefore('/'))
                    session.uri.startsWith("/v1/chapter-pages/") -> serveChapterPages(session)
                    session.uri.startsWith("/v1/page/") -> servePage(session)
                    session.uri.startsWith("/v1/file/") -> serveFile(session)
                    session.uri.startsWith("/v1/cover/") -> serveCover(session.uri.removePrefix("/v1/cover/").substringBefore('/'))
                    else -> NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "not found")
                }
            } catch (e: Exception) {
                e.printStackTraceDebug()
                NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.INTERNAL_ERROR, "text/plain", "error")
            }
        }

        private fun serveManifest(): NanoHTTPD.Response {
            val items = runBlocking {
                runCatchingCancellable {
                    localMangaRepository.getAll(SortOrder.UPDATED, null)
                }.getOrDefault(emptyList())
            }
            val arr = JSONArray()
            for (m in items) {
                val o = JSONObject()
                o.put("id", m.id)
                o.put("title", m.title)
                o.put("url", m.url)
                o.put("publicUrl", m.publicUrl)
                o.put("coverUrl", m.coverUrl)
                o.put("largeCoverUrl", m.largeCoverUrl)
                o.put("source", m.source.name)
                o.put("nsfw", m.isNsfw)
                o.put("chapters", m.chapters?.size ?: 0)
                arr.put(o)
            }
            return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "application/json; charset=utf-8", arr.toString())
        }

        private fun serveMangaDetails(idStr: String): NanoHTTPD.Response {
            val id = idStr.toLongOrNull() ?: return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "text/plain", "bad id")
            val manga = runBlocking { findLocalById(id) }
                ?: return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "not found")
            val details = runBlocking { runCatchingCancellable { localMangaRepository.getDetails(manga) }.getOrDefault(manga) }
            val o = JSONObject()
            o.put("id", details.id)
            o.put("title", details.title)
            o.put("url", details.url)
            o.put("publicUrl", details.publicUrl)
            o.put("coverUrl", details.coverUrl)
            o.put("largeCoverUrl", details.largeCoverUrl)
            o.put("source", details.source.name)
            o.put("nsfw", details.isNsfw)
            val chapters = JSONArray()
            for (ch in details.chapters.orEmpty()) {
                val c = JSONObject()
                c.put("id", ch.id)
                c.put("title", ch.title ?: "")
                c.put("number", ch.number)
                c.put("volume", ch.volume)
                c.put("url", ch.url)
                c.put("scanlator", ch.scanlator)
                c.put("uploadDate", ch.uploadDate)
                c.put("branch", ch.branch)
                chapters.put(c)
            }
            o.put("chapters", chapters)
            return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "application/json; charset=utf-8", o.toString())
        }

        private fun servePage(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
            val parts = session.uri.removePrefix("/v1/page/").split("/").filter { it.isNotEmpty() }
            if (parts.size < 3) return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "text/plain", "bad path")
            val mangaId = parts[0].toLongOrNull() ?: return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "text/plain", "bad id")
            val chapterId = parts[1].toLongOrNull() ?: return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "text/plain", "bad chapter")
            val pageIndex = parts[2].toIntOrNull() ?: return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "text/plain", "bad page")
            val manga = runBlocking { findLocalById(mangaId) } ?: return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "not found")
            val details = runBlocking { runCatchingCancellable { localMangaRepository.getDetails(manga) }.getOrDefault(manga) }
            val chapter = details.chapters.orEmpty().find { it.id == chapterId }
                ?: return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "chapter not found")
            val pages = runBlocking { runCatchingCancellable { localMangaRepository.getPages(chapter) }.getOrDefault(emptyList()) }
            val page = pages.getOrNull(pageIndex)
            if (page != null) {
                return serveChapterFile(page.url, session.headers["range"])
            }
            // Fallback for local video/single-file chapters: serve the chapter URL itself.
            if (pageIndex == 0) {
                return serveChapterFile(chapter.url, session.headers["range"])
            }
            return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "page not found")
        }

        private fun servePageUrl(page: ContentPage): NanoHTTPD.Response {
            return serveChapterFile(page.url, null)
        }

        private fun serveChapterFile(url: String, rangeHeader: String?): NanoHTTPD.Response {
            val uri = Uri.parse(url)
            return when (uri.scheme) {
                "file" -> serveLocalFile(File(requireNotNull(uri.path)), rangeHeader)
                "content" -> {
                    val input = context.contentResolver.openInputStream(uri) ?: return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "not found")
                    val type = context.contentResolver.getType(uri) ?: guessType(url)
                    // content:// streams don't support range here; chunked is still playable for some players.
                    NanoHTTPD.newChunkedResponse(NanoHTTPD.Response.Status.OK, type, input)
                }
                "zip", "cbz" -> serveZipEntry(uri)
                else -> {
                    val f = File(url)
                    if (f.exists()) serveLocalFile(f, rangeHeader) else NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "unsupported")
                }
            }
        }

        private fun serveZipEntry(uri: Uri): NanoHTTPD.Response {
            val raw = uri.schemeSpecificPart ?: uri.toString().removePrefix("zip://")
            val parts = raw.split('#', limit = 2)
            val zipPath = parts.getOrNull(0)?.removePrefix("//") ?: return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "text/plain", "bad zip")
            val entryName = parts.getOrNull(1) ?: return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "text/plain", "bad entry")
            val zipFile = File(zipPath)
            if (!zipFile.exists()) return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "not found")
            val zip = java.util.zip.ZipFile(zipFile)
            val entry = zip.getEntry(entryName) ?: run { zip.close(); return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "not found") }
            val input = zip.getInputStream(entry)
            val wrapped = object : java.io.FilterInputStream(input) {
                override fun close() {
                    try { super.close() } finally { zip.close() }
                }
            }
            return NanoHTTPD.newChunkedResponse(NanoHTTPD.Response.Status.OK, guessType(entryName), wrapped)
        }

        private fun serveCover(idStr: String): NanoHTTPD.Response {
            val id = idStr.toLongOrNull() ?: return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "text/plain", "bad id")
            val manga = runBlocking { findLocalById(id) } ?: return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "not found")
            val url = manga.largeCoverUrl ?: manga.coverUrl
            if (url.isNullOrBlank()) return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "no cover")
            val uri = Uri.parse(url)
            return when (uri.scheme) {
                "file" -> serveLocalFile(File(requireNotNull(uri.path)), null)
                "content" -> {
                    val input = context.contentResolver.openInputStream(uri) ?: return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "not found")
                    val type = context.contentResolver.getType(uri) ?: guessType(url)
                    NanoHTTPD.newChunkedResponse(NanoHTTPD.Response.Status.OK, type, input)
                }
                else -> {
                    val f = File(url)
                    if (f.exists()) serveLocalFile(f, null) else NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "not found")
                }
            }
        }

        private fun serveFile(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
            val id = session.uri.removePrefix("/v1/file/").substringBefore('/').toLongOrNull()
                ?: return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "text/plain", "bad id")
            val manga = runBlocking { findLocalById(id) } ?: return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "not found")
            val uri = Uri.parse(manga.url)
            val file = when (uri.scheme) {
                "file" -> File(requireNotNull(uri.path))
                null, "" -> File(manga.url)
                else -> {
                    if (uri.scheme == "content") {
                        val input = context.contentResolver.openInputStream(uri) ?: return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "not found")
                        val type = context.contentResolver.getType(uri) ?: "application/octet-stream"
                        return NanoHTTPD.newChunkedResponse(NanoHTTPD.Response.Status.OK, type, input)
                    }
                    return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "not found")
                }
            }
            if (!file.exists()) return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "not found")
            return serveLocalFile(file, session.headers["range"])
        }

        private fun serveLocalFile(file: File, rangeHeader: String?): NanoHTTPD.Response {
            val len = file.length()
            val type = guessType(file.name)
            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                val range = rangeHeader.removePrefix("bytes=").trim()
                val start = range.substringBefore('-').toLongOrNull() ?: 0L
                val end = range.substringAfter('-', "").toLongOrNull()?.takeIf { it > 0 } ?: (len - 1)
                val safeStart = start.coerceIn(0L, (len - 1).coerceAtLeast(0L))
                val safeEnd = end.coerceIn(safeStart, (len - 1).coerceAtLeast(0L))
                val chunkLen = (safeEnd - safeStart + 1).coerceAtLeast(0L)
                val raf = RandomAccessFile(file, "r")
                raf.seek(safeStart)
                val input = object : InputStream() {
                    private var remaining = chunkLen
                    override fun read(): Int {
                        if (remaining <= 0) return -1
                        val b = raf.read()
                        if (b >= 0) remaining--
                        return b
                    }
                    override fun read(b: ByteArray, off: Int, cnt: Int): Int {
                        if (remaining <= 0) return -1
                        val toRead = minOf(cnt.toLong(), remaining).toInt()
                        val n = raf.read(b, off, toRead)
                        if (n > 0) remaining -= n
                        return n
                    }
                    override fun close() { raf.close() }
                }
                val resp = NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.PARTIAL_CONTENT, type, input, chunkLen)
                resp.addHeader("Accept-Ranges", "bytes")
                resp.addHeader("Content-Range", "bytes $safeStart-$safeEnd/$len")
                resp.addHeader("Content-Length", chunkLen.toString())
                return resp
            }
            val input = FileInputStream(file)
            val resp = NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, type, input, len)
            resp.addHeader("Accept-Ranges", "bytes")
            return resp
        }

        private fun baseUrl(session: NanoHTTPD.IHTTPSession): String {
            val host = session.headers["host"] ?: endpoint()?.let { "${it.first}:${it.second}" } ?: hostName
            return "http://$host"
        }

        private fun serveChapterPages(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
            val parts = session.uri.removePrefix("/v1/chapter-pages/").split("/").filter { it.isNotEmpty() }
            if (parts.size < 2) return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "text/plain", "bad path")
            val mangaId = parts[0].toLongOrNull() ?: return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "text/plain", "bad id")
            val chapterId = parts[1].toLongOrNull() ?: return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "text/plain", "bad chapter")
            val manga = runBlocking { findLocalById(mangaId) } ?: return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "not found")
            val details = runBlocking { runCatchingCancellable { localMangaRepository.getDetails(manga) }.getOrDefault(manga) }
            val chapter = details.chapters.orEmpty().find { it.id == chapterId }
                ?: return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "chapter not found")
            val pages = runBlocking { runCatchingCancellable { localMangaRepository.getPages(chapter) }.getOrDefault(emptyList()) }
            val base = baseUrl(session)
            val arr = JSONArray()
            if (pages.isEmpty()) {
                // Video/local chapters may not expose "pages"; serve the chapter file itself.
                val o = JSONObject()
                o.put("index", 0)
                o.put("url", "$base/v1/page/$mangaId/$chapterId/0?token=$token")
                o.put("preview", JSONObject.NULL)
                arr.put(o)
            } else {
                for ((index, _) in pages.withIndex()) {
                    val o = JSONObject()
                    o.put("index", index)
                    o.put("url", "$base/v1/page/$mangaId/$chapterId/$index?token=$token")
                    o.put("preview", JSONObject.NULL)
                    arr.put(o)
                }
            }
            return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "application/json; charset=utf-8", arr.toString())
        }

        private fun serveDlna(session: NanoHTTPD.IHTTPSession, body: String): NanoHTTPD.Response {
            return when {
                session.uri == "/dlna/description.xml" -> serveDescription(session)
                session.uri == "/dlna/cds.xml" -> NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.OK, "text/xml; charset=utf-8", cdsScpdXml(),
                )
                session.uri.startsWith("/dlna/cds") -> serveCdsSoap(session, body)
                session.uri.startsWith("/dlna/cm") -> serveCmSoap(session, body)
                else -> NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "not found")
            }
        }

        private fun serveDescription(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
            val base = baseUrl(session)
            val udn = "uuid:kototoro-" + (android.provider.Settings.Secure.getString(
                context.contentResolver, android.provider.Settings.Secure.ANDROID_ID,
            ) ?: "local")
            val friendly = xmlEscape(android.os.Build.MODEL ?: "Kototoro")
            val xml = buildString {
                append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
                append("<root xmlns=\"urn:schemas-upnp-org:device-1-0\">")
                append("<specVersion><major>1</major><minor>0</minor></specVersion>")
                append("<device>")
                append("<deviceType>urn:schemas-upnp-org:device:MediaServer:1</deviceType>")
                append("<friendlyName>$friendly</friendlyName>")
                append("<manufacturer>Kototoro</manufacturer>")
                append("<modelName>Kototoro Phone Library</modelName>")
                append("<UDN>$udn</UDN>")
                append("<serviceList>")
                append("<service>")
                append("<serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType>")
                append("<serviceId>urn:upnp-org:serviceId:ContentDirectory</serviceId>")
                append("<controlURL>$base/dlna/cds?token=$token</controlURL>")
                append("<eventSubURL>$base/dlna/cds?token=$token</eventSubURL>")
                append("<SCPDURL>$base/dlna/cds.xml?token=$token</SCPDURL>")
                append("</service>")
                append("<service>")
                append("<serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType>")
                append("<serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId>")
                append("<controlURL>$base/dlna/cm?token=$token</controlURL>")
                append("<eventSubURL>$base/dlna/cm?token=$token</eventSubURL>")
                append("<SCPDURL>$base/dlna/cds.xml?token=$token</SCPDURL>")
                append("</service>")
                append("</serviceList>")
                append("</device></root>")
            }
            return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "text/xml; charset=utf-8", xml)
        }

        private fun cdsScpdXml(): String = buildString {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
            append("<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\">")
            append("<specVersion><major>1</major><minor>0</minor></specVersion>")
            append("<actionList>")
            append("<action><name>Browse</name>")
            append("<argument><name>ObjectID</name><relatedStateVariable>A_ARG_TYPE_ObjectID</relatedStateVariable><direction>in</direction></argument>")
            append("<argument><name>BrowseFlag</name><relatedStateVariable>A_ARG_TYPE_BrowseFlag</relatedStateVariable><direction>in</direction></argument>")
            append("<argument><name>Filter</name><relatedStateVariable>A_ARG_TYPE_Filter</relatedStateVariable><direction>in</direction></argument>")
            append("<argument><name>StartingIndex</name><relatedStateVariable>A_ARG_TYPE_Index</relatedStateVariable><direction>in</direction></argument>")
            append("<argument><name>RequestedCount</name><relatedStateVariable>A_ARG_TYPE_Count</relatedStateVariable><direction>in</direction></argument>")
            append("<argument><name>SortCriteria</name><relatedStateVariable>A_ARG_TYPE_SortCriteria</relatedStateVariable><direction>in</direction></argument>")
            append("<argument><name>Result</name><relatedStateVariable>A_ARG_TYPE_Result</relatedStateVariable><direction>out</direction></argument>")
            append("<argument><name>NumberReturned</name><relatedStateVariable>A_ARG_TYPE_Count</relatedStateVariable><direction>out</direction></argument>")
            append("<argument><name>TotalMatches</name><relatedStateVariable>A_ARG_TYPE_Count</relatedStateVariable><direction>out</direction></argument>")
            append("<argument><name>UpdateID</name><relatedStateVariable>SystemUpdateID</relatedStateVariable><direction>out</direction></argument>")
            append("</action>")
            append("<action><name>GetSearchCapabilities</name><argument><name>SearchCapabilities</name><relatedStateVariable>SearchCapabilities</relatedStateVariable><direction>out</direction></argument></action>")
            append("<action><name>GetSortCapabilities</name><argument><name>SortCapabilities</name><relatedStateVariable>SortCapabilities</relatedStateVariable><direction>out</direction></argument></action>")
            append("<action><name>GetSystemUpdateID</name><argument><name>Id</name><relatedStateVariable>SystemUpdateID</relatedStateVariable><direction>out</direction></argument></action>")
            append("</actionList>")
            append("<serviceStateTable>")
            append("<stateVariable sendEvents=\"yes\"><name>SystemUpdateID</name><dataType>ui4</dataType></stateVariable>")
            append("<stateVariable><name>SearchCapabilities</name><dataType>string</dataType></stateVariable>")
            append("<stateVariable><name>SortCapabilities</name><dataType>string</dataType></stateVariable>")
            append("<stateVariable><name>A_ARG_TYPE_ObjectID</name><dataType>string</dataType></stateVariable>")
            append("<stateVariable><name>A_ARG_TYPE_Result</name><dataType>string</dataType></stateVariable>")
            append("<stateVariable><name>A_ARG_TYPE_BrowseFlag</name><dataType>string</dataType></stateVariable>")
            append("<stateVariable><name>A_ARG_TYPE_Filter</name><dataType>string</dataType></stateVariable>")
            append("<stateVariable><name>A_ARG_TYPE_SortCriteria</name><dataType>string</dataType></stateVariable>")
            append("<stateVariable><name>A_ARG_TYPE_Index</name><dataType>ui4</dataType></stateVariable>")
            append("<stateVariable><name>A_ARG_TYPE_Count</name><dataType>ui4</dataType></stateVariable>")
            append("</serviceStateTable></scpd>")
        }

        private fun soapArg(body: String, name: String): String? {
            return Regex("<" + name + ">([^<]*)</" + name + ">").find(body)?.groupValues?.get(1)
        }

        private fun soapResponse(action: String, serviceType: String, inner: String): NanoHTTPD.Response {
            val xml = buildString {
                append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
                append("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">")
                append("<s:Body>")
                append("<u:" + action + "Response xmlns:u=\"" + serviceType + "\">")
                append(inner)
                append("</u:" + action + "Response>")
                append("</s:Body></s:Envelope>")
            }
            val resp = NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "text/xml; charset=\"utf-8\"", xml)
            resp.addHeader("EXT", "")
            return resp
        }

        private fun serveCdsSoap(session: NanoHTTPD.IHTTPSession, body: String): NanoHTTPD.Response {
            val service = "urn:schemas-upnp-org:service:ContentDirectory:1"
            return when {
                body.contains("GetSearchCapabilities") -> soapResponse(
                    "GetSearchCapabilities", service,
                    "<SearchCapabilities>dc:title,upnp:class</SearchCapabilities>",
                )
                body.contains("GetSortCapabilities") -> soapResponse(
                    "GetSortCapabilities", service,
                    "<SortCapabilities>+dc:title</SortCapabilities>",
                )
                body.contains("GetSystemUpdateID") -> soapResponse(
                    "GetSystemUpdateID", service, "<Id>1</Id>",
                )
                body.contains("Browse") -> {
                    val objectId = soapArg(body, "ObjectID") ?: "0"
                    val didl = dlnaBrowse(session, objectId)
                    val itemCount = Regex("<item ").findAll(didl).count()
                    val count = if (itemCount > 0) itemCount.toString() else Regex("<childCount=\"\\d+\"").find(didl)?.groupValues?.get(1)
                    val inner = buildString {
                        append("<Result>").append(xmlEscape(didl)).append("</Result>")
                        append("<NumberReturned>").append(count ?: "0").append("</NumberReturned>")
                        append("<TotalMatches>").append(count ?: "0").append("</TotalMatches>")
                        append("<UpdateID>1</UpdateID>")
                    }
                    soapResponse("Browse", service, inner)
                }
                else -> NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_IMPLEMENTED, "text/plain", "unsupported action")
            }
        }

        private fun serveCmSoap(session: NanoHTTPD.IHTTPSession, body: String): NanoHTTPD.Response {
            val service = "urn:schemas-upnp-org:service:ConnectionManager:1"
            val protocols = "<Protocol>http-get:*:image/jpeg:*</Protocol>" +
                "<Protocol>http-get:*:image/png:*</Protocol>" +
                "<Protocol>http-get:*:video/mp4:*</Protocol>" +
                "<Protocol>http-get:*:video/x-matroska:*</Protocol>" +
                "<Protocol>http-get:*:video/webm:*</Protocol>" +
                "<Protocol>http-get:*:application/vnd.comicbook+zip:*</Protocol>" +
                "<Protocol>http-get:*:application/pdf:*</Protocol>"
            return when {
                body.contains("GetProtocolInfo") -> soapResponse(
                    "GetProtocolInfo", service,
                    "<SourceProtocolInfo>$protocols</SourceProtocolInfo><SinkProtocolInfo>$protocols</SinkProtocolInfo>",
                )
                body.contains("GetCurrentConnectionInfo") -> soapResponse(
                    "GetCurrentConnectionInfo", service,
                    "<RcsID>0</RcsID><AVTransportID>0</AVTransportID><ProtocolInfo>http-get:*:image/jpeg:*</ProtocolInfo>" +
                        "<PeerConnectionManager></PeerConnectionManager><PeerConnectionID>-1</PeerConnectionID>" +
                        "<Direction>Output</Direction><Status>OK</Status>",
                )
                body.contains("GetCurrentConnectionIDs") -> soapResponse(
                    "GetCurrentConnectionIDs", service, "<ConnectionIDs>0</ConnectionIDs>",
                )
                else -> NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_IMPLEMENTED, "text/plain", "unsupported action")
            }
        }

        private fun dlnaBrowse(session: NanoHTTPD.IHTTPSession, objectId: String): String {
            val base = baseUrl(session)
            val ns = "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
                "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" " +
                "xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\""
            val items = runBlocking { runCatchingCancellable { localMangaRepository.getAll(SortOrder.UPDATED, null) }.getOrDefault(emptyList()) }
            return if (objectId == "0") {
                buildString {
                    append("<DIDL-Lite ").append(ns).append(">")
                    append("<container id=\"0\" parentID=\"-1\" restricted=\"1\" childCount=\"")
                    append(items.size).append("\">")
                    append("<dc:title>Phone downloads</dc:title>")
                    append("<upnp:class>object.container</upnp:class>")
                    append("</container>")
                    for (m in items) {
                        append("<container id=\"manga-").append(m.id).append("\" parentID=\"0\" restricted=\"1\">")
                        append("<dc:title>").append(xmlEscape(m.title)).append("</dc:title>")
                        append("<upnp:class>object.container</upnp:class>")
                        append("<upnp:albumArtURI>").append(base).append("/v1/cover/").append(m.id)
                            .append("?token=").append(token).append("</upnp:albumArtURI>")
                        append("</container>")
                    }
                    append("</DIDL-Lite>")
                }
            } else if (objectId.startsWith("manga-")) {
                val mangaId = objectId.removePrefix("manga-").toLongOrNull()
                val manga = items.firstOrNull { it.id == mangaId }
                if (manga == null) {
                    "<DIDL-Lite $ns></DIDL-Lite>"
                } else {
                    val details = runBlocking { runCatchingCancellable { localMangaRepository.getDetails(manga) }.getOrDefault(manga) }
                    val chapters = details.chapters.orEmpty()
                    buildString {
                        append("<DIDL-Lite ").append(ns).append(">")
                        for (ch in chapters) {
                            val chTitle = ch.title ?: ("Chapter " + ch.number)
                            append("<item id=\"manga-").append(mangaId).append("-chapter-").append(ch.id)
                                .append("\" parentID=\"manga-").append(mangaId).append("\" restricted=\"1\">")
                            append("<dc:title>").append(xmlEscape(manga.title + " - " + chTitle)).append("</dc:title>")
                            append("<upnp:class>object.item.imageItem.photo</upnp:class>")
                            append("<res protocolInfo=\"http-get:*:image/*:*\">")
                            append(base).append("/v1/page/").append(mangaId).append("/").append(ch.id)
                                .append("/0?token=").append(token).append("</res>")
                            append("<res protocolInfo=\"http-get:*:application/vnd.comicbook+zip:*\">")
                            append(base).append("/v1/file/").append(mangaId).append("?token=").append(token).append("</res>")
                            append("</item>")
                        }
                        append("</DIDL-Lite>")
                    }
                }
            } else {
                "<DIDL-Lite $ns></DIDL-Lite>"
            }
        }
    }

    private suspend fun findLocalById(id: Long): org.skepsun.kototoro.parsers.model.Content? {
        val all = runCatchingCancellable { localMangaRepository.getAll(SortOrder.UPDATED, null) }.getOrDefault(emptyList())
        return all.find { it.id == id }
    }

    private fun guessType(name: String): String {
        val lower = name.lowercase(Locale.ROOT)
        return when {
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".gif") -> "image/gif"
            lower.endsWith(".avif") -> "image/avif"
            lower.endsWith(".mp4") || lower.endsWith(".m4v") -> "video/mp4"
            lower.endsWith(".mkv") -> "video/x-matroska"
            lower.endsWith(".webm") -> "video/webm"
            lower.endsWith(".avi") -> "video/x-msvideo"
            lower.endsWith(".mov") -> "video/quicktime"
            lower.endsWith(".ts") -> "video/mp2t"
            lower.endsWith(".cbz") || lower.endsWith(".zip") -> "application/vnd.comicbook+zip"
            lower.endsWith(".pdf") -> "application/pdf"
            lower.endsWith(".epub") -> "application/epub+zip"
            lower.endsWith(".json") -> "application/json"
            else -> "application/octet-stream"
        }
    }

    private fun xmlEscape(value: String): String = buildString {
        for (c in value) {
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(c)
            }
        }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var r = 0
        for (i in a.indices) r = r or (a[i].code xor b[i].code)
        return r == 0
    }

    companion object {
        private const val TAG = "LocalShareServer"
        private const val PREFS_NAME = "local_share_server"
        private const val KEY_TOKEN = "token"
        private val TOKEN_PATTERN = Regex("[0-9a-f]{64}")
        private val PREFERRED_PORTS = 41801..41810
        private fun generateToken(): String {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}

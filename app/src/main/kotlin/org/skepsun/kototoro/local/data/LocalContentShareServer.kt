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
    @Volatile private var token: String = generateToken()

    val currentToken: String get() = token
    val isRunning: Boolean get() = server != null

    fun ensureStarted(): Int = synchronized(lock) {
        server?.let { return it.listeningPort }
        val ip = NetworkUtils.getWifiIpAddress(context)
            ?: throw IllegalStateException("No LAN address")
        val http = Server(ip)
        http.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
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
                val msg = buildString {
                    append("NOTIFY * HTTP/1.1\r\n")
                    append("HOST: 239.255.255.250:1900\r\n")
                    append("CACHE-CONTROL: max-age=1800\r\n")
                    append("LOCATION: http://$ip:$port/v1/manifest\r\n")
                    append("NT: urn:kototoro:service:LocalContent:1\r\n")
                    append("NTS: ssdp:alive\r\n")
                    append("USN: $uuid::urn:kototoro:service:LocalContent:1\r\n\r\n")
                }.toByteArray()
                val packet = java.net.DatagramPacket(msg, msg.size, group, 1900)
                while (!Thread.currentThread().isInterrupted) {
                    runCatching { socket.send(packet) }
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

    private fun authorize(session: NanoHTTPD.IHTTPSession): Boolean {
        val q = session.parameters["token"]?.firstOrNull()
        val h = session.headers["x-kototoro-token"]
        val provided = q ?: h
        return provided != null && constantTimeEquals(provided, token)
    }

    private inner class Server(val hostName: String) : NanoHTTPD(hostName, 0) {
        override fun serve(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
            if (!authorize(session)) {
                return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.UNAUTHORIZED, "text/plain", "unauthorized")
            }
            return try {
                when {
                    session.uri == "/v1/ping" -> NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "application/json", "{\"ok\":true}")
                    session.uri == "/v1/manifest" -> serveManifest()
                    session.uri.startsWith("/v1/manga/") -> serveMangaDetails(session.uri.removePrefix("/v1/manga/").substringBefore('/'))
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
                    localMangaRepository.getList(0, SortOrder.UPDATED, null)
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
            val page = pages.getOrNull(pageIndex) ?: return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "page not found")
            return servePageUrl(page)
        }

        private fun servePageUrl(page: ContentPage): NanoHTTPD.Response {
            val url = page.url
            val uri = Uri.parse(url)
            return when (uri.scheme) {
                "file" -> serveLocalFile(File(requireNotNull(uri.path)), null)
                "content" -> {
                    val input = context.contentResolver.openInputStream(uri) ?: return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "not found")
                    val type = context.contentResolver.getType(uri) ?: guessType(url)
                    NanoHTTPD.newChunkedResponse(NanoHTTPD.Response.Status.OK, type, input)
                }
                "zip", "cbz" -> serveZipEntry(uri)
                else -> {
                    val f = File(url)
                    if (f.exists()) serveLocalFile(f, null) else NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "unsupported")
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
    }

    private suspend fun findLocalById(id: Long): org.skepsun.kototoro.parsers.model.Content? {
        val all = runCatchingCancellable { localMangaRepository.getList(0, SortOrder.UPDATED, null) }.getOrDefault(emptyList())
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
            lower.endsWith(".cbz") || lower.endsWith(".zip") -> "application/vnd.comicbook+zip"
            lower.endsWith(".pdf") -> "application/pdf"
            lower.endsWith(".epub") -> "application/epub+zip"
            lower.endsWith(".json") -> "application/json"
            else -> "application/octet-stream"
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
        private fun generateToken(): String {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}

package com.kisskh

import com.lagradost.api.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Dekriptor dan proxy HTTP lokal (`127.0.0.1`) untuk subtitle terenkripsi Kisskh
 * (`.txt`, `.txt1`, `.txt2`, `.txt3`, dan ekstensi non-plain lainnya).
 *
 * Cara kerja player Kisskh:
 * - Struktur SRT/VTT (nomor cue, timestamp `-->`, baris kosong) tetap plaintext.
 * - Setiap baris teks cue dienkripsi AES-128-CBC (PKCS5Padding) lalu di-encode Base64.
 * - Pemilihan kunci berdasarkan ekstensi file:
 *   - `.txt`  -> key/iv b1
 *   - `.txt1` -> key/iv b2
 *   - lainnya -> key/iv b3 (`.txt2`, `.txt3`, dst.)
 * - Jika kunci utama gagal (atau menghasilkan UTF-8 tidak valid), dekriptor mencoba
 *   kunci lain sebagai fallback.
 *
 * Proxy loopback dipakai agar subtitle tetap terdekripsi baik pada link HLS/MP4
 * utama, link `ThirdParty`, downloader, maupun versi CloudStream yang berbeda.
 */
object KisskhSubtitleProxy {
    private const val TAG = "KisskhSubtitleProxy"

    private const val MAX_SESSIONS = 256
    private const val MAX_CACHE_ENTRIES = 32
    private const val MAX_CACHE_BYTES = 16 * 1024 * 1024L

    private data class KeyIv(val key: ByteArray, val iv: ByteArray)

    private val KEY_TXT = KeyIv(
        key = "8056483646328763".toByteArray(Charsets.UTF_8),
        iv = "6852612370185273".toByteArray(Charsets.UTF_8)
    )
    private val KEY_TXT1 = KeyIv(
        key = "AmSmZVcH93UQUezi".toByteArray(Charsets.UTF_8),
        iv = "ReBKWW8cqdjPEnF6".toByteArray(Charsets.UTF_8)
    )
    private val KEY_OTHER = KeyIv(
        key = "sWODXX04QRTkHdlZ".toByteArray(Charsets.UTF_8),
        iv = "8pwhapJeC4hrS9hO".toByteArray(Charsets.UTF_8)
    )

    private val ALL_KEYS = listOf(KEY_TXT, KEY_TXT1, KEY_OTHER)
    private val PLAIN_EXTENSIONS = setOf("srt", "vtt", "ass", "ssa", "sub")
    private val BASE64_LINE_REGEX = Regex("^[A-Za-z0-9+/]+={0,2}$")
    private val DIGITS_ONLY_REGEX = Regex("^\\d+$")

    private data class SubtitleSession(
        val url: String,
        val extension: String,
        val headers: Map<String, String>
    )

    private data class CachedSubtitle(
        val contentType: String,
        val bytes: ByteArray
    )

    private val sessions: MutableMap<String, SubtitleSession> = Collections.synchronizedMap(
        object : LinkedHashMap<String, SubtitleSession>(MAX_SESSIONS, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, SubtitleSession>?
            ): Boolean = size > MAX_SESSIONS
        }
    )

    private val cacheLock = Any()
    private val cache = LinkedHashMap<String, CachedSubtitle>(MAX_CACHE_ENTRIES, 0.75f, true)
    private var cacheBytes = 0L

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    @Volatile
    private var port: Int = 0

    @Volatile
    private var serverSocket: ServerSocket? = null

    /** Ambil ekstensi dari segmen path terakhir (tanpa query string / fragment). */
    fun subtitleExtension(url: String): String {
        val clean = url.substringBefore('?').substringBefore('#')
        val lastSegment = clean.substringAfterLast('/')
        val dotIndex = lastSegment.lastIndexOf('.')
        return if (dotIndex == -1) "" else lastSegment.substring(dotIndex + 1).lowercase()
    }

    /** True jika URL subtitle menggunakan ekstensi terenkripsi Kisskh (bukan srt/vtt/ass/ssa/sub). */
    fun isEncryptedSubtitle(url: String): Boolean {
        val ext = subtitleExtension(url)
        return ext.isNotEmpty() && ext !in PLAIN_EXTENSIONS
    }

    /** Daftarkan URL subtitle terenkripsi ke proxy lokal dan kembalikan URL loopback `.srt`. */
    fun registerSubtitle(
        url: String,
        headers: Map<String, String>
    ): String? {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return null
        if (!ensureStarted()) return null
        val sid = sessionIdFor(url)
        val ext = subtitleExtension(url)
        sessions[sid] = SubtitleSession(url = url, extension = ext, headers = headers)
        return "http://127.0.0.1:$port/kisskh/$sid.srt"
    }

    /**
     * Dekripsi isi file subtitle berdasarkan ekstensi sumber.
     * Baris struktur (nomor cue, timestamp, WEBVTT, NOTE) dan baris plaintext dibiarkan utuh.
     */
    fun decryptSubtitle(rawBody: String, extension: String): String {
        val normalized = rawBody.removePrefix("\uFEFF")
        val orderedKeys = when (extension.lowercase()) {
            "txt" -> listOf(KEY_TXT, KEY_TXT1, KEY_OTHER)
            "txt1" -> listOf(KEY_TXT1, KEY_TXT, KEY_OTHER)
            else -> listOf(KEY_OTHER, KEY_TXT1, KEY_TXT)
        }

        val lines = normalized.split(Regex("\\r?\\n"))
        return lines.joinToString("\n") { line ->
            val trimmed = line.trim()
            if (isStructuralLine(trimmed) || !isCiphertextLine(trimmed)) {
                line
            } else {
                decryptLine(trimmed, orderedKeys) ?: line
            }
        }
    }

    private fun isStructuralLine(trimmed: String): Boolean {
        return trimmed.isEmpty() ||
            trimmed == "WEBVTT" ||
            trimmed.startsWith("WEBVTT ") ||
            trimmed.startsWith("NOTE ") ||
            trimmed == "NOTE" ||
            "-->" in trimmed ||
            DIGITS_ONLY_REGEX.matches(trimmed)
    }

    private fun isCiphertextLine(trimmed: String): Boolean {
        // Ciphertext AES-128-CBC minimal 16 byte -> minimal 24 karakter Base64, kelipatan 4.
        return trimmed.length >= 24 &&
            trimmed.length % 4 == 0 &&
            BASE64_LINE_REGEX.matches(trimmed)
    }

    private fun decryptLine(b64Line: String, orderedKeys: List<KeyIv>): String? {
        val encryptedBytes = try {
            Base64.getDecoder().decode(b64Line)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (encryptedBytes.isEmpty() || encryptedBytes.size % 16 != 0) return null

        val keysToTry = orderedKeys.ifEmpty { ALL_KEYS }
        for (pair in keysToTry) {
            try {
                val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(
                    javax.crypto.Cipher.DECRYPT_MODE,
                    javax.crypto.spec.SecretKeySpec(pair.key, "AES"),
                    javax.crypto.spec.IvParameterSpec(pair.iv)
                )
                val decryptedBytes = cipher.doFinal(encryptedBytes)
                val decoded = decodeStrictUtf8(decryptedBytes) ?: continue
                if (looksReadable(decoded)) {
                    return decoded
                }
            } catch (_: Exception) {
                // Coba kunci berikutnya
            }
        }
        return null
    }

    private fun decodeStrictUtf8(bytes: ByteArray): String? {
        return try {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Exception) {
            null
        }
    }

    private fun looksReadable(text: String): Boolean {
        if (text.isEmpty()) return false
        if (text.length == 1) {
            val code = text[0].code
            return code >= 32 && code != 0xFFFD
        }
        var printable = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (cp == 9 || cp == 10 || cp == 13 || (cp >= 32 && cp != 0xFFFD)) {
                printable++
            }
        }
        val total = text.codePointCount(0, text.length)
        return total > 0 && printable.toDouble() / total > 0.9
    }

    private fun sessionIdFor(url: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(url.toByteArray(Charsets.UTF_8))
        return buildString(16) {
            for (i in 0 until 8) {
                val b = digest[i].toInt() and 0xFF
                append("0123456789abcdef"[b ushr 4])
                append("0123456789abcdef"[b and 0x0F])
            }
        }
    }

    private fun ensureStarted(): Boolean {
        if (port > 0 && serverSocket?.isClosed == false) return true
        synchronized(this) {
            if (port > 0 && serverSocket?.isClosed == false) return true
            return try {
                val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
                serverSocket = socket
                port = socket.localPort
                thread(isDaemon = true, name = "kisskh-sub-proxy") {
                    try {
                        while (!socket.isClosed) {
                            val client = try {
                                socket.accept()
                            } catch (_: Exception) {
                                break
                            }
                            thread(isDaemon = true, name = "kisskh-sub-worker") {
                                handleClient(client)
                            }
                        }
                    } finally {
                        synchronized(this@KisskhSubtitleProxy) {
                            if (serverSocket === socket) {
                                port = 0
                                serverSocket = null
                            }
                        }
                    }
                }
                Log.d(TAG, "KisskhSubtitleProxy aktif di 127.0.0.1:$port")
                true
            } catch (e: Exception) {
                Log.e(TAG, "Gagal menjalankan KisskhSubtitleProxy: ${e.message}")
                false
            }
        }
    }

    private fun handleClient(client: Socket) {
        client.use { socket ->
            try {
                socket.soTimeout = 20_000
                val input = BufferedInputStream(socket.getInputStream())
                val requestLine = readHttpLine(input) ?: return
                val parts = requestLine.split(' ')
                val method = parts.getOrNull(0)?.uppercase() ?: return
                val target = parts.getOrNull(1).orEmpty()

                // Buang sisa header request
                while (true) {
                    val line = readHttpLine(input) ?: break
                    if (line.isEmpty()) break
                }

                val out = socket.getOutputStream()
                if (method != "GET" && method != "HEAD") {
                    writeStatus(out, 405, "Method Not Allowed")
                    return
                }

                val path = target.substringBefore('?')
                if (!path.startsWith("/kisskh/") || !path.endsWith(".srt")) {
                    writeStatus(out, 404, "Not Found")
                    return
                }

                val sid = path.removePrefix("/kisskh/").removeSuffix(".srt")
                val session = sessions[sid]
                if (session == null) {
                    writeStatus(out, 404, "Not Found")
                    return
                }

                val payload = getOrFetchDecrypted(sid, session)
                if (payload == null) {
                    writeStatus(out, 502, "Bad Gateway")
                    return
                }

                writeOk(out, payload.contentType, payload.bytes, headOnly = (method == "HEAD"))
            } catch (e: Exception) {
                Log.e(TAG, "Error handling subtitle request: ${e.message}")
            }
        }
    }

    private fun getOrFetchDecrypted(sid: String, session: SubtitleSession): CachedSubtitle? {
        synchronized(cacheLock) {
            cache[sid]?.let { return it }
        }

        val rawBody = fetchRemote(session.url, session.headers) ?: return null
        val decrypted = decryptSubtitle(rawBody, session.extension)
        val bytes = decrypted.toByteArray(Charsets.UTF_8)
        val contentType = if (decrypted.startsWith("WEBVTT")) {
            "text/vtt; charset=utf-8"
        } else {
            "application/x-subrip; charset=utf-8"
        }
        val entry = CachedSubtitle(contentType = contentType, bytes = bytes)

        if (bytes.size <= MAX_CACHE_BYTES / 2) {
            synchronized(cacheLock) {
                cache.put(sid, entry)?.let { old -> cacheBytes -= old.bytes.size }
                cacheBytes += bytes.size
                val iter = cache.entries.iterator()
                while (iter.hasNext() && (cache.size > MAX_CACHE_ENTRIES || cacheBytes > MAX_CACHE_BYTES)) {
                    val evicted = iter.next()
                    cacheBytes -= evicted.value.bytes.size
                    iter.remove()
                }
            }
        }

        return entry
    }

    private fun fetchRemote(url: String, headers: Map<String, String>): String? {
        return try {
            val reqBuilder = Request.Builder().url(url).get()
            headers.forEach { (k, v) -> reqBuilder.header(k, v) }
            httpClient.newCall(reqBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.e(TAG, "Gagal unduh subtitle HTTP ${response.code}: $url")
                    return null
                }
                response.body?.string()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Exception unduh subtitle $url: ${e.message}")
            null
        }
    }

    private fun readHttpLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > 8192) return null
        }
        return sb.toString()
    }

    private fun writeStatus(out: OutputStream, code: Int, reason: String) {
        val header = "HTTP/1.1 $code $reason\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    private fun writeOk(out: OutputStream, contentType: String, body: ByteArray, headOnly: Boolean) {
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.ISO_8859_1))
        if (!headOnly) out.write(body)
        out.flush()
    }
}

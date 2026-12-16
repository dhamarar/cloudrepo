package com.mitaku

import com.lagradost.api.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Proxy HTTP lokal (`127.0.0.1`) dengan akselerasi multi-koneksi HTTP Range +
 * lookahead prefetch untuk mempercepat pemutaran segmen HLS Byse (`SprintCDN`).
 *
 * Cara kerja:
 * 1. `GET /variant.m3u8?sid=<id>` -> mengambil playlist varian dari CDN, menulis ulang
 *    URL setiap segmen ke `/seg.ts?sid=<id>&idx=<n>`, dan langsung memicu prefetch
 *    segmen awal (`0`, `1`).
 * 2. `GET /seg.ts?sid=<id>&idx=<n>` -> mengunduh segmen memakai hingga 4 koneksi
 *    `Range` paralel (probe 512 KB pertama + 3 chunk paralel sisanya) agar batas
 *    kecepatan per-koneksi CDN (`&sp=...`) tidak memicu buffering, sekaligus melakukan
 *    prefetch 2 segmen berikutnya di latar belakang.
 */
object MitakuByseProxy {
    private const val TAG = "MitakuByseProxy"

    private const val MAX_SESSIONS = 24
    private const val MAX_CACHE_BYTES = 48 * 1024 * 1024L // 48 MB batas RAM cache
    private const val PREFETCH_AHEAD = 2
    private const val PREFETCH_CONCURRENCY = 2
    private const val PROBE_CHUNK_BYTES = 512 * 1024L
    private const val MIN_SIZE_FOR_MULTI_RANGE = 1024 * 1024L
    private const val PARALLEL_REMAINING_CHUNKS = 3
    private const val STREAM_BUFFER_SIZE = 64 * 1024

    private data class VariantSession(
        val id: String,
        val variantUrl: String,
        val headers: Map<String, String>,
        @Volatile var segmentUrls: List<String> = emptyList(),
        @Volatile var cachedPlaylist: String? = null
    )

    private data class SegKey(val sid: String, val idx: Int)

    private data class CachedSegment(
        val key: SegKey,
        val bytes: ByteArray,
        val size: Int
    )

    private val sessions: MutableMap<String, VariantSession> = Collections.synchronizedMap(
        object : LinkedHashMap<String, VariantSession>(MAX_SESSIONS, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, VariantSession>?): Boolean {
                return size > MAX_SESSIONS
            }
        }
    )

    private val cacheLock = Any()
    private val segmentCache = LinkedHashMap<SegKey, CachedSegment>(16, 0.75f, true)
    private var currentCacheBytes = 0L

    private val inFlight = ConcurrentHashMap<SegKey, Deferred<ByteArray?>>()
    private val prefetchSemaphore = Semaphore(PREFETCH_CONCURRENCY)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val httpClient: OkHttpClient by lazy {
        val dispatcher = Dispatcher().apply {
            maxRequests = 24
            maxRequestsPerHost = 12
        }
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(16, 2, TimeUnit.MINUTES))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    @Volatile
    private var port: Int = 0

    fun registerVariant(
        variantUrl: String,
        headers: Map<String, String>
    ): String? {
        if (!ensureStarted()) return null
        val sid = UUID.randomUUID().toString().replace("-", "").take(16)
        sessions[sid] = VariantSession(
            id = sid,
            variantUrl = variantUrl,
            headers = headers
        )
        return "http://127.0.0.1:$port/variant.m3u8?sid=$sid"
    }

    private fun ensureStarted(): Boolean {
        if (port > 0) return true
        synchronized(this) {
            if (port > 0) return true
            return try {
                val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
                port = server.localPort
                scope.launch {
                    while (isActive) {
                        val client = try {
                            server.accept()
                        } catch (e: Exception) {
                            Log.e(TAG, "accept berhenti: ${e.message}")
                            break
                        }
                        launch { handleClient(client) }
                    }
                    synchronized(this@MitakuByseProxy) { port = 0 }
                }
                Log.d(TAG, "MitakuByseProxy aktif di 127.0.0.1:$port")
                true
            } catch (e: Exception) {
                Log.e(TAG, "gagal menjalankan proxy: ${e.message}")
                false
            }
        }
    }

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = 30_000
            val input = BufferedInputStream(client.getInputStream())
            val requestLine = readLine(input) ?: return
            val reqParts = requestLine.split(" ")
            val method = reqParts.getOrNull(0)?.uppercase() ?: "GET"
            val target = reqParts.getOrNull(1) ?: return

            var rangeHeader: String? = null
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Range:", ignoreCase = true)) {
                    rangeHeader = line.substringAfter(':').trim()
                }
            }

            val out = client.getOutputStream()
            val path = target.substringBefore('?')
            val params = parseQuery(target.substringAfter('?', ""))
            val sid = params["sid"]
            val session = sid?.let { sessions[it] }

            if (session == null) {
                writeStatus(out, 404)
                out.flush()
                return
            }

            when {
                path.endsWith("/variant.m3u8") -> {
                    val playlist = runBlocking { getOrBuildPlaylist(session) }
                    if (playlist == null) {
                        writeStatus(out, 502)
                    } else {
                        writeBody(
                            out,
                            "application/vnd.apple.mpegurl",
                            playlist.toByteArray(Charsets.UTF_8),
                            rangeHeader,
                            method == "HEAD"
                        )
                    }
                }
                path.endsWith("/seg.ts") -> {
                    val idx = params["idx"]?.toIntOrNull()
                    if (idx == null || idx < 0) {
                        writeStatus(out, 400)
                    } else {
                        val bytes = runBlocking { getOrDownloadSegment(session, idx) }
                        if (bytes == null) {
                            writeStatus(out, 502)
                        } else {
                            // Picu prefetch lookahead dan bersihkan segmen lama
                            evictBehind(session.id, idx - 1)
                            triggerPrefetch(session, idx + 1)
                            writeBody(
                                out,
                                "video/mp2t",
                                bytes,
                                rangeHeader,
                                method == "HEAD"
                            )
                        }
                    }
                }
                else -> writeStatus(out, 404)
            }
            out.flush()
        } catch (e: Exception) {
            Log.w(TAG, "handleClient error: ${e.message}")
        } finally {
            runCatching { client.close() }
        }
    }

    private suspend fun getOrBuildPlaylist(session: VariantSession): String? {
        session.cachedPlaylist?.let { return it }

        val rawText = fetchText(session.variantUrl, session.headers) ?: return null
        val baseUrl = URL(session.variantUrl)
        val segs = mutableListOf<String>()
        val outLines = mutableListOf<String>()

        for (rawLine in rawText.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                if (line.startsWith("#EXT-X-MAP:", ignoreCase = true)) {
                    val uriMatch = Regex("""URI=["']([^"']+)["']""").find(line)
                    if (uriMatch != null) {
                        val resolved = resolveUrl(baseUrl, uriMatch.groupValues[1])
                        val mapIdx = segs.size
                        segs.add(resolved)
                        val localUri = "http://127.0.0.1:$port/seg.ts?sid=${session.id}&idx=$mapIdx"
                        outLines.add(line.replace(uriMatch.groupValues[1], localUri))
                        continue
                    }
                }
                outLines.add(line)
            } else {
                val resolved = resolveUrl(baseUrl, line)
                val segIdx = segs.size
                segs.add(resolved)
                outLines.add("http://127.0.0.1:$port/seg.ts?sid=${session.id}&idx=$segIdx")
            }
        }

        if (segs.isEmpty()) return null
        val rewritten = outLines.joinToString("\n") + "\n"
        session.segmentUrls = segs
        session.cachedPlaylist = rewritten

        // Langsung prefetch segmen awal agar playback start instan
        triggerPrefetch(session, 0)
        return rewritten
    }

    private fun triggerPrefetch(session: VariantSession, startIdx: Int) {
        val total = session.segmentUrls.size
        if (total == 0) return
        val endIdx = minOf(startIdx + PREFETCH_AHEAD - 1, total - 1)
        for (idx in startIdx..endIdx) {
            val key = SegKey(session.id, idx)
            if (getCached(key) != null || inFlight.containsKey(key)) continue
            scope.launch {
                prefetchSemaphore.withPermit {
                    if (getCached(key) == null) {
                        getOrDownloadSegment(session, idx)
                    }
                }
            }
        }
    }

    private suspend fun getOrDownloadSegment(session: VariantSession, idx: Int): ByteArray? {
        val key = SegKey(session.id, idx)
        getCached(key)?.let { return it }

        val segUrl = session.segmentUrls.getOrNull(idx) ?: return null

        val newDeferred = CompletableDeferred<ByteArray?>()
        val existing = inFlight.putIfAbsent(key, newDeferred)
        if (existing != null) {
            return existing.await()
        }

        return try {
            val data = downloadSegmentMultiRange(segUrl, session.headers)
            if (data != null && data.isNotEmpty()) {
                putCache(key, data)
            }
            newDeferred.complete(data)
            data
        } catch (e: Exception) {
            Log.w(TAG, "Gagal unduh seg[$idx]: ${e.message}")
            newDeferred.complete(null)
            null
        } finally {
            inFlight.remove(key, newDeferred)
        }
    }

    private suspend fun downloadSegmentMultiRange(
        url: String,
        headers: Map<String, String>
    ): ByteArray? {
        // Langkah 1: Probe 512 KB pertama dengan Range untuk mendapat data awal + total ukuran
        val probeReq = Request.Builder().url(url).apply {
            headers.forEach { (k, v) -> header(k, v) }
            header("Range", "bytes=0-${PROBE_CHUNK_BYTES - 1}")
        }.build()

        val probeResult = runCatching {
            httpClient.newCall(probeReq).execute().use { resp ->
                if (resp.code == 200) {
                    val full = resp.body?.bytes()
                    return@use Triple(200, full, full?.size?.toLong() ?: 0L)
                }
                if (resp.code == 206) {
                    val cr = resp.header("Content-Range").orEmpty()
                    val totalSize = cr.substringAfter('/', "").trim().toLongOrNull() ?: 0L
                    val firstChunk = resp.body?.bytes()
                    return@use Triple(206, firstChunk, totalSize)
                }
                null
            }
        }.getOrNull()

        if (probeResult != null) {
            val (code, firstBytes, totalSize) = probeResult
            if (code == 200 && firstBytes != null) {
                return firstBytes
            }
            if (code == 206 && firstBytes != null && totalSize > 0L) {
                if (firstBytes.size.toLong() >= totalSize) {
                    return firstBytes
                }
                if (totalSize < MIN_SIZE_FOR_MULTI_RANGE || totalSize > Int.MAX_VALUE) {
                    // Unduh sisa dengan 1 request saja jika segmen kecil
                    val rest = fetchRange(url, headers, firstBytes.size.toLong(), totalSize - 1)
                    if (rest != null && firstBytes.size + rest.size == totalSize.toInt()) {
                        val out = ByteArray(totalSize.toInt())
                        System.arraycopy(firstBytes, 0, out, 0, firstBytes.size)
                        System.arraycopy(rest, 0, out, firstBytes.size, rest.size)
                        return out
                    }
                } else {
                    // Unduh sisa bytes secara paralel dengan 3 koneksi Range
                    val totalInt = totalSize.toInt()
                    val output = ByteArray(totalInt)
                    System.arraycopy(firstBytes, 0, output, 0, firstBytes.size)

                    val remStart = firstBytes.size.toLong()
                    val remLen = totalSize - remStart
                    val chunkLen = (remLen + PARALLEL_REMAINING_CHUNKS - 1) / PARALLEL_REMAINING_CHUNKS
                    val ranges = mutableListOf<Pair<Long, Long>>()
                    var cur = remStart
                    while (cur < totalSize) {
                        val end = minOf(cur + chunkLen - 1, totalSize - 1)
                        ranges.add(cur to end)
                        cur = end + 1
                    }

                    val allOk = coroutineScope {
                        ranges.map { (start, end) ->
                            async(Dispatchers.IO) {
                                val expectedLen = (end - start + 1).toInt()
                                val part = fetchRangeWithRetry(url, headers, start, end)
                                if (part != null && part.size == expectedLen) {
                                    System.arraycopy(part, 0, output, start.toInt(), part.size)
                                    true
                                } else {
                                    false
                                }
                            }
                        }.awaitAll().all { it }
                    }

                    if (allOk) {
                        return output
                    }
                }
            }
        }

        // Fallback single-stream GET penuh
        return fetchFullBytes(url, headers)
    }

    private fun fetchRangeWithRetry(
        url: String,
        headers: Map<String, String>,
        start: Long,
        end: Long
    ): ByteArray? {
        repeat(2) { attempt ->
            val res = fetchRange(url, headers, start, end)
            if (res != null) return res
            if (attempt == 0) Thread.sleep(200)
        }
        return null
    }

    private fun fetchRange(
        url: String,
        headers: Map<String, String>,
        start: Long,
        end: Long
    ): ByteArray? = runCatching {
        val req = Request.Builder().url(url).apply {
            headers.forEach { (k, v) -> header(k, v) }
            header("Range", "bytes=$start-$end")
        }.build()
        httpClient.newCall(req).execute().use { resp ->
            if (resp.code == 206 || resp.code == 200) {
                resp.body?.bytes()
            } else {
                null
            }
        }
    }.getOrNull()

    private fun fetchFullBytes(url: String, headers: Map<String, String>): ByteArray? = runCatching {
        val req = Request.Builder().url(url).apply {
            headers.forEach { (k, v) -> header(k, v) }
        }.build()
        httpClient.newCall(req).execute().use { resp ->
            if (resp.isSuccessful) resp.body?.bytes() else null
        }
    }.getOrNull()

    private fun fetchText(url: String, headers: Map<String, String>): String? =
        fetchFullBytes(url, headers)?.toString(Charsets.UTF_8)

    private fun getCached(key: SegKey): ByteArray? = synchronized(cacheLock) {
        segmentCache[key]?.bytes
    }

    private fun putCache(key: SegKey, bytes: ByteArray) {
        if (bytes.size > MAX_CACHE_BYTES / 2) return
        synchronized(cacheLock) {
            segmentCache.remove(key)?.let { currentCacheBytes -= it.size }
            while (currentCacheBytes + bytes.size > MAX_CACHE_BYTES && segmentCache.isNotEmpty()) {
                val oldestKey = segmentCache.entries.first().key
                segmentCache.remove(oldestKey)?.let { currentCacheBytes -= it.size }
            }
            segmentCache[key] = CachedSegment(key, bytes, bytes.size)
            currentCacheBytes += bytes.size
        }
    }

    private fun evictBehind(sid: String, beforeIdx: Int) {
        if (beforeIdx <= 0) return
        synchronized(cacheLock) {
            val it = segmentCache.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.key.sid == sid && entry.key.idx < beforeIdx) {
                    currentCacheBytes -= entry.value.size
                    it.remove()
                }
            }
        }
    }

    private fun resolveUrl(base: URL, raw: String): String {
        return runCatching { URL(base, raw).toString() }.getOrDefault(raw)
    }

    private fun writeStatus(out: OutputStream, code: Int) {
        val reason = when (code) {
            400 -> "Bad Request"
            404 -> "Not Found"
            else -> "Bad Gateway"
        }
        out.write(
            "HTTP/1.1 $code $reason\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                .toByteArray(Charsets.US_ASCII)
        )
    }

    private fun writeBody(
        out: OutputStream,
        contentType: String,
        body: ByteArray,
        rangeHeader: String?,
        headOnly: Boolean
    ) {
        val total = body.size
        var start = 0
        var end = total - 1
        var status = "200 OK"

        if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=")) {
            val spec = rangeHeader.removePrefix("bytes=").substringBefore(',').trim()
            val s = spec.substringBefore('-').toIntOrNull()
            val e = spec.substringAfter('-', "").toIntOrNull()
            if (s != null && s in 0 until total) {
                start = s
                end = if (e != null && e >= s) minOf(e, total - 1) else total - 1
                status = "206 Partial Content"
            }
        }

        val length = maxOf(0, end - start + 1)
        val header = buildString {
            append("HTTP/1.1 ").append(status).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(length).append("\r\n")
            append("Accept-Ranges: bytes\r\n")
            if (status.startsWith("206")) {
                append("Content-Range: bytes ").append(start).append('-').append(end)
                    .append('/').append(total).append("\r\n")
            }
            append("Access-Control-Allow-Origin: *\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (!headOnly && length > 0) {
            var pos = start
            while (pos <= end) {
                val n = minOf(STREAM_BUFFER_SIZE, end - pos + 1)
                out.write(body, pos, n)
                pos += n
            }
        }
    }

    private fun readLine(input: InputStream): String? {
        val builder = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (builder.isEmpty()) null else builder.toString()
            if (b == '\n'.code) {
                val len = builder.length
                if (len > 0 && builder[len - 1] == '\r') {
                    builder.setLength(len - 1)
                }
                return builder.toString()
            }
            builder.append(b.toChar())
        }
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        return query.split('&').mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) null
            else decode(pair.substring(0, idx)) to decode(pair.substring(idx + 1))
        }.toMap()
    }

    private fun encode(v: String): String = URLEncoder.encode(v, "UTF-8")
    private fun decode(v: String): String = runCatching { URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)
}

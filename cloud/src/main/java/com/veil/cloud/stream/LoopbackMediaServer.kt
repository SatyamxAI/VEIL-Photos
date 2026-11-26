package com.veil.cloud.stream

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong

/**
 * Ephemeral 127.0.0.1 HTTP Range server that streams a single Android ContentResolver media item
 * (or test file) in fixed 64 KiB chunks without copying multi-GB videos to disk or buffering in RAM.
 */
class LoopbackMediaServer(
    private val openStream: () -> StreamDescriptor,
) : Closeable {

    data class StreamDescriptor(
        val fileName: String,
        val lengthBytes: Long,
        val streamFactory: (offset: Long) -> InputStream,
    )

    companion object {
        private const val BufferBytes = 64 * 1024

        fun fromContentUri(
            resolver: ContentResolver,
            uri: Uri,
            fileName: String,
            knownSize: Long = -1L,
        ): LoopbackMediaServer {
            val probedSize = if (knownSize >= 0L) knownSize else probeLength(resolver, uri)
            return LoopbackMediaServer {
                StreamDescriptor(
                    fileName = fileName,
                    lengthBytes = probedSize,
                    streamFactory = { offset ->
                        val pfd = resolver.openAssetFileDescriptor(uri, "r")
                            ?: throw IllegalStateException("Cannot open $uri")
                        val input = pfd.createInputStream()
                        try {
                            if (offset > 0L) {
                                skipFully(input, offset)
                            }
                            object : BufferedInputStream(input, BufferBytes) {
                                override fun close() {
                                    try {
                                        super.close()
                                    } finally {
                                        runCatching { pfd.close() }
                                    }
                                }
                            }
                        } catch (t: Throwable) {
                            runCatching { input.close() }
                            runCatching { pfd.close() }
                            throw t
                        }
                    },
                )
            }
        }

        fun fromFile(file: File): LoopbackMediaServer = LoopbackMediaServer {
            StreamDescriptor(
                fileName = file.name,
                lengthBytes = file.length(),
                streamFactory = { offset ->
                    val fis = FileInputStream(file)
                    if (offset > 0L) fis.channel.position(offset)
                    BufferedInputStream(fis, BufferBytes)
                },
            )
        }

        private fun probeLength(resolver: ContentResolver, uri: Uri): Long {
            resolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                if (afd.length >= 0L) return afd.length
                val stat = afd.parcelFileDescriptor.statSize
                if (stat >= 0L) return stat
            }
            return -1L
        }

        private fun skipFully(input: InputStream, bytesToSkip: Long) {
            var remaining = bytesToSkip
            val scratch = ByteArray(8192)
            while (remaining > 0L) {
                val skipped = input.skip(remaining)
                if (skipped > 0L) {
                    remaining -= skipped
                    continue
                }
                val read = input.read(scratch, 0, minOf(scratch.size.toLong(), remaining).toInt())
                if (read < 0) break
                remaining -= read
            }
        }
    }

    private val token: String = ByteArray(24).also { SecureRandom().nextBytes(it) }.let {
        Base64.getUrlEncoder().withoutPadding().encodeToString(it)
    }

    private val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _bytesServed = AtomicLong(0L)

    val port: Int get() = socket.localPort
    val bytesServed: Long get() = _bytesServed.get()

    /** Base URL usable as rclone `http` remote `url` (e.g. `http://127.0.0.1:<port>/<token>/`). */
    val baseUrl: String get() = "http://127.0.0.1:$port/$token/"

    fun start() {
        scope.launch {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                launch { handleClient(client) }
            }
        }
    }

    private fun handleClient(client: Socket) {
        client.use { sock ->
            val reader = sock.getInputStream().bufferedReader(StandardCharsets.US_ASCII)
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore('?')

            var rangeHeader: String? = null
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Range:", ignoreCase = true)) {
                    rangeHeader = line.substringAfter(':').trim()
                }
            }

            val out = BufferedOutputStream(sock.getOutputStream(), BufferBytes)
            val descriptor = openStream()
            val expectedExactPath = "/$token/${descriptor.fileName}"
            val expectedDirPath = "/$token/"

            if (path != expectedExactPath && path != expectedDirPath) {
                writeStatus(out, "404 Not Found", 0L, null)
                out.flush()
                return
            }

            if (path == expectedDirPath) {
                val html = "<html><body><a href=\"${descriptor.fileName}\">${descriptor.fileName}</a></body></html>"
                    .toByteArray(StandardCharsets.UTF_8)
                out.write("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${html.size}\r\nConnection: close\r\n\r\n".toByteArray())
                if (method != "HEAD") out.write(html)
                out.flush()
                return
            }

            val total = descriptor.lengthBytes
            val range = parseRange(rangeHeader, total)
            if (rangeHeader != null && range == null && total >= 0L) {
                writeStatus(out, "416 Range Not Satisfiable", 0L, "bytes */$total")
                out.flush()
                return
            }

            val start = range?.first ?: 0L
            val end = range?.second ?: if (total > 0L) total - 1L else -1L
            val contentLength = if (end >= start && total >= 0L) (end - start + 1L) else total
            val status = if (range != null) "206 Partial Content" else "200 OK"
            val contentRange = if (range != null && total >= 0L) "bytes $start-$end/$total" else null

            writeStatus(out, status, contentLength, contentRange)
            if (method == "HEAD") {
                out.flush()
                return
            }

            descriptor.streamFactory(start).use { input ->
                val buffer = ByteArray(BufferBytes)
                var remaining = if (contentLength >= 0L) contentLength else Long.MAX_VALUE
                while (remaining > 0L) {
                    val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                    val n = input.read(buffer, 0, toRead)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    _bytesServed.addAndGet(n.toLong())
                    if (contentLength >= 0L) remaining -= n
                }
            }
            out.flush()
        }
    }

    private fun parseRange(header: String?, total: Long): Pair<Long, Long>? {
        if (header == null || !header.startsWith("bytes=", ignoreCase = true) || total <= 0L) return null
        val spec = header.substringAfter('=').trim().substringBefore(',')
        val startStr = spec.substringBefore('-')
        val endStr = spec.substringAfter('-', "")
        val start = startStr.toLongOrNull() ?: return null
        val end = if (endStr.isEmpty()) total - 1L else (endStr.toLongOrNull() ?: return null)
        if (start < 0L || end < start || start >= total) return null
        return start to minOf(end, total - 1L)
    }

    private fun writeStatus(out: BufferedOutputStream, status: String, contentLength: Long, contentRange: String?) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append("\r\n")
        sb.append("Accept-Ranges: bytes\r\n")
        if (contentLength >= 0L) sb.append("Content-Length: ").append(contentLength).append("\r\n")
        if (contentRange != null) sb.append("Content-Range: ").append(contentRange).append("\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
    }

    override fun close() {
        runCatching { socket.close() }
        scope.cancel()
    }
}

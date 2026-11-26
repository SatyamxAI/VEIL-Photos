package com.veil.cloud.stream

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

class LoopbackMediaServerTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun servesFullStreamRangeRequestsAndRejectsInvalidTokens() {
        val file = temp.newFile("video_probe.bin")
        val total = 4 * 1024 * 1024 + 137 // >4 MiB non-aligned size
        val pattern = ByteArray(total) { i -> ((i * 17 + 3) and 0xFF).toByte() }
        FileOutputStream(file).use { it.write(pattern) }

        LoopbackMediaServer.fromFile(file).use { server ->
            server.start()

            // Wrong token rejected with 404
            val badConn = (URL("http://127.0.0.1:${server.port}/wrong_token/${file.name}").openConnection() as HttpURLConnection)
            assertEquals(404, badConn.responseCode)

            // HEAD returns exact length
            val fileUrl = URL(server.baseUrl + file.name)
            val headConn = (fileUrl.openConnection() as HttpURLConnection).apply { requestMethod = "HEAD" }
            assertEquals(200, headConn.responseCode)
            assertEquals(total.toLong(), headConn.contentLengthLong)

            // Partial Range 100..2099
            val rangeConn = (fileUrl.openConnection() as HttpURLConnection).apply {
                setRequestProperty("Range", "bytes=100-2099")
            }
            assertEquals(206, rangeConn.responseCode)
            val slice = rangeConn.inputStream.use { it.readBytes() }
            assertArrayEquals(pattern.copyOfRange(100, 2100), slice)

            // Full GET SHA-256 parity
            val fullConn = (fileUrl.openConnection() as HttpURLConnection)
            assertEquals(200, fullConn.responseCode)
            val streamedHash = sha256(fullConn.inputStream.use { it.readBytes() })
            assertEquals(sha256(pattern), streamedHash)
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

package com.veil.cloud.poc

import android.content.Context
import android.net.Uri
import android.os.Debug
import android.provider.OpenableColumns
import com.veil.cloud.rclone.RcResponse
import com.veil.cloud.rclone.RcTransport
import com.veil.cloud.security.LogSanitizer
import com.veil.cloud.stream.LoopbackMediaServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID

/**
 * Executes the testable Phase 1 (P0) checklist against librclone / veilbridge:
 * - RC endpoint registration verification
 * - Bounded-memory upload/download SHA-256 verification
 * - Async job/status polling and job/stop cancellation recovery
 * - Scoped Storage FD vs Loopback HTTP streaming benchmark
 * - Drime (+ optional Crypt) smoke test
 * - Log redaction verification
 */
class Phase1PocRunner(
    private val context: Context,
    private val transport: RcTransport,
) {

    data class StepResult(
        val name: String,
        val passed: Boolean,
        val summary: String,
    )

    suspend fun probeRcEndpoints(): StepResult = withContext(Dispatchers.IO) {
        val stage = transport.stagingDir()
        val probes = listOf(
            "core/version" to "{}",
            "core/stats" to "{}",
            "config/listremotes" to "{}",
            "job/list" to "{}",
            "operations/list" to JSONObject().put("fs", stage.absolutePath).put("remote", "").toString(),
        )
        val lines = mutableListOf<String>()
        var allOk = true
        for ((method, payload) in probes) {
            val res = transport.rpc(method, payload)
            if (!res.isOk) allOk = false
            lines += "$method -> HTTP ${res.status}"
        }
        lines += "Registered RC methods: ${transport.registeredMethodsCount()}"
        StepResult("P1.3 RC Endpoint Probe", allOk, lines.joinToString("\n"))
    }

    suspend fun runLocalRoundtripAndCancellation(sizeMiB: Int = 24): StepResult = withContext(Dispatchers.IO) {
        val workDir = File(transport.stagingDir(), "poc_roundtrip").apply { deleteRecursively(); mkdirs() }
        val srcFile = File(workDir, "sample_${sizeMiB}m.bin")
        val dstUploadDir = File(workDir, "remote_dst").apply { mkdirs() }
        val dstDownloadDir = File(workDir, "download_dst").apply { mkdirs() }
        val httpRemote = "veil_poc_http_${UUID.randomUUID().toString().take(8)}"

        return@withContext try {
            writeDeterministicFile(srcFile, sizeMiB * 1024L * 1024L)
            val srcHash = sha256(srcFile)
            val heapBefore = usedMemoryBytes()

            LoopbackMediaServer.fromFile(srcFile).use { server ->
                server.start()
                val createOk = createHttpRemote(httpRemote, server.baseUrl)
                if (!createOk.isOk) {
                    return@withContext StepResult("P1.4/P1.5 Loopback & Cancel", false, "http remote create failed: ${createOk.output}")
                }

                // 1) Cancellation + recovery check
                val cancelTarget = File(dstUploadDir, "cancelled.bin")
                val cancelJobRes = startCopyFileAsync("$httpRemote:", srcFile.name, dstUploadDir.absolutePath, cancelTarget.name)
                val cancelJobId = cancelJobRes.jsonOrNull()?.optLong("jobid", -1L) ?: -1L
                var cancelPassed = cancelJobId > 0L
                val cancelStart = System.currentTimeMillis()
                if (cancelPassed) {
                    delay(80)
                    val stopRes = transport.stopJob(cancelJobId)
                    val finalStatus = awaitJob(cancelJobId, timeoutMs = 5_000L)
                    val stopDuration = System.currentTimeMillis() - cancelStart
                    cancelPassed = stopRes.isOk && finalStatus != null && finalStatus.optBoolean("finished", false)
                    if (!cancelPassed) {
                        return@withContext StepResult(
                            "P1.4/P1.5 Loopback & Cancel",
                            false,
                            "job/stop failed after ${stopDuration}ms: stop=${stopRes.status}, status=$finalStatus",
                        )
                    }
                }

                // 2) Full roundtrip upload + download after cancellation in same Go process
                val uploadedName = "uploaded.bin"
                val upRes = startCopyFileAsync("$httpRemote:", srcFile.name, dstUploadDir.absolutePath, uploadedName)
                val upJobId = upRes.jsonOrNull()?.optLong("jobid", -1L) ?: -1L
                val upStatus = if (upJobId > 0L) awaitJob(upJobId, timeoutMs = 60_000L) else null
                val upOk = upStatus?.optBoolean("success", false) == true

                val downRes = transport.rpc(
                    "operations/copyfile",
                    JSONObject()
                        .put("srcFs", dstUploadDir.absolutePath)
                        .put("srcRemote", uploadedName)
                        .put("dstFs", dstDownloadDir.absolutePath)
                        .put("dstRemote", "restored.bin")
                        .toString(),
                )
                val restored = File(dstDownloadDir, "restored.bin")
                val downHash = if (restored.exists()) sha256(restored) else ""
                val heapDeltaMiB = (usedMemoryBytes() - heapBefore) / (1024.0 * 1024.0)
                val passed = cancelPassed && upOk && downRes.isOk && srcHash == downHash
                StepResult(
                    "P1.4/P1.5 Loopback & Cancel",
                    passed,
                    "cancel_recovery=$cancelPassed, upload=$upOk, sha256_match=${srcHash == downHash}, served=${server.bytesServed}B, heap_delta=${"%.1f".format(heapDeltaMiB)} MiB",
                )
            }
        } finally {
            runCatching { deleteRemote(httpRemote) }
            workDir.deleteRecursively()
        }
    }

    suspend fun benchmarkContentUri(uri: Uri): StepResult = withContext(Dispatchers.IO) {
        val workDir = File(transport.stagingDir(), "poc_uri").apply { deleteRecursively(); mkdirs() }
        val fileName = resolveDisplayName(uri)
        val outDir = File(workDir, "out").apply { mkdirs() }
        val httpRemote = "veil_poc_uri_${UUID.randomUUID().toString().take(8)}"

        return@withContext try {
            val expectedHash = context.contentResolver.openInputStream(uri)?.use { sha256Stream(it) }
                ?: return@withContext StepResult("P1.6 ContentResolver Benchmark", false, "Failed to open $uri")

            // Test A: /proc/self/fd/<fd> probe
            var fdNote = "skipped"
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                val fdRes = transport.rpc(
                    "operations/copyfile",
                    JSONObject()
                        .put("srcFs", "/proc/self/fd")
                        .put("srcRemote", pfd.fd.toString())
                        .put("dstFs", outDir.absolutePath)
                        .put("dstRemote", "fd_copy")
                        .toString(),
                )
                val fdCopy = File(outDir, "fd_copy")
                val fdMatch = fdRes.isOk && fdCopy.exists() && sha256(fdCopy) == expectedHash
                fdCopy.delete()
                fdNote = "status=${fdRes.status}, sha256_match=$fdMatch"
            }

            // Test B: Authenticated Loopback HTTP streaming benchmark
            val heapBefore = usedMemoryBytes()
            val nativeBefore = Debug.getNativeHeapAllocatedSize()
            val t0 = System.currentTimeMillis()
            var streamPassed = false
            var bytesServed = 0L
            LoopbackMediaServer.fromContentUri(context.contentResolver, uri, fileName).use { server ->
                server.start()
                val created = createHttpRemote(httpRemote, server.baseUrl)
                if (created.isOk) {
                    val jobRes = startCopyFileAsync("$httpRemote:", fileName, outDir.absolutePath, "loopback_copy")
                    val jobId = jobRes.jsonOrNull()?.optLong("jobid", -1L) ?: -1L
                    val status = if (jobId > 0L) awaitJob(jobId, timeoutMs = 180_000L) else null
                    val outFile = File(outDir, "loopback_copy")
                    streamPassed = status?.optBoolean("success", false) == true && outFile.exists() && sha256(outFile) == expectedHash
                }
                bytesServed = server.bytesServed
            }
            val elapsedMs = System.currentTimeMillis() - t0
            val jvmDeltaMiB = (usedMemoryBytes() - heapBefore) / (1024.0 * 1024.0)
            val nativeDeltaMiB = (Debug.getNativeHeapAllocatedSize() - nativeBefore) / (1024.0 * 1024.0)

            StepResult(
                "P1.6 ContentResolver Benchmark",
                streamPassed,
                "file=$fileName\n/proc/self/fd -> $fdNote\nloopback_stream -> passed=$streamPassed, bytes=$bytesServed, ${elapsedMs}ms, jvm_delta=${"%.1f".format(jvmDeltaMiB)} MiB, native_delta=${"%.1f".format(nativeDeltaMiB)} MiB",
            )
        } finally {
            runCatching { deleteRemote(httpRemote) }
            workDir.deleteRecursively()
        }
    }

    suspend fun runDrimeSmokeTest(apiToken: String, cryptPassword: String?): StepResult = withContext(Dispatchers.IO) {
        if (apiToken.isBlank()) {
            return@withContext StepResult("P1.4 Drime Smoke Test", false, "Drime API access token required")
        }
        val remoteBase = "veil_drime_poc_${UUID.randomUUID().toString().take(8)}"
        val remoteCrypt = "${remoteBase}_crypt"
        val useCrypt = !cryptPassword.isNullOrBlank()
        val targetRemote = if (useCrypt) remoteCrypt else remoteBase
        val workDir = File(transport.stagingDir(), "poc_drime").apply { deleteRecursively(); mkdirs() }
        val localIn = File(workDir, "veil_poc_probe.txt")
        val localOutDir = File(workDir, "down").apply { mkdirs() }

        return@withContext try {
            localIn.writeText("VEIL Phase 1 Drime PoC payload ${UUID.randomUUID()}\n")
            val expectedHash = sha256(localIn)

            val drimeParams = JSONObject().put("access_token", apiToken.trim())
            val createBase = transport.rpc(
                "config/create",
                JSONObject().put("name", remoteBase).put("type", "drime").put("parameters", drimeParams).toString(),
            )
            if (!createBase.isOk) {
                val safeMsg = LogSanitizer.scrubValues(createBase.output, listOf(apiToken))
                return@withContext StepResult("P1.4 Drime Smoke Test", false, "Drime config failed: $safeMsg")
            }

            if (useCrypt) {
                val obscured = transport.obscure(cryptPassword!!)
                val cryptParams = JSONObject()
                    .put("remote", "$remoteBase:VEIL_POC_TEST")
                    .put("filename_encryption", "standard")
                    .put("directory_name_encryption", "true")
                    .put("password", obscured)
                val createCrypt = transport.rpc(
                    "config/create",
                    JSONObject().put("name", remoteCrypt).put("type", "crypt").put("parameters", cryptParams).toString(),
                )
                if (!createCrypt.isOk) {
                    val safeMsg = LogSanitizer.scrubValues(createCrypt.output, listOf(apiToken, cryptPassword))
                    return@withContext StepResult("P1.4 Drime Smoke Test", false, "Crypt config failed: $safeMsg")
                }
            }

            val remoteFolder = if (useCrypt) "$targetRemote:" else "$targetRemote:VEIL_POC_TEST"
            val aboutRes = transport.rpc("operations/about", JSONObject().put("fs", "$remoteBase:").toString())
            val upRes = startCopyFileAsync(workDir.absolutePath, localIn.name, remoteFolder, localIn.name)
            val upJob = upRes.jsonOrNull()?.optLong("jobid", -1L) ?: -1L
            val upStatus = if (upJob > 0L) awaitJob(upJob, timeoutMs = 120_000L) else null
            val upOk = upStatus?.optBoolean("success", false) == true

            val downRes = transport.rpc(
                "operations/copyfile",
                JSONObject()
                    .put("srcFs", remoteFolder)
                    .put("srcRemote", localIn.name)
                    .put("dstFs", localOutDir.absolutePath)
                    .put("dstRemote", "downloaded.txt")
                    .toString(),
            )
            val downloaded = File(localOutDir, "downloaded.txt")
            val match = downloaded.exists() && sha256(downloaded) == expectedHash
            val cleanupRes = transport.rpc(
                "operations/deletefile",
                JSONObject().put("fs", remoteFolder).put("remote", localIn.name).toString(),
            )

            val summary = "crypt=$useCrypt, about=${aboutRes.status}, upload=$upOk, download=${downRes.status}, sha256_match=$match, cleanup=${cleanupRes.status}"
            StepResult("P1.4 Drime Smoke Test", upOk && match, LogSanitizer.scrubValues(summary, listOfNotNull(apiToken, cryptPassword)))
        } finally {
            runCatching { deleteRemote(remoteCrypt) }
            runCatching { deleteRemote(remoteBase) }
            workDir.deleteRecursively()
        }
    }

    fun verifyLogRedaction(): StepResult {
        val sampleSecret = "SECRET_DRIME_TOKEN_987654"
        val sampleCrypt = "CryptPassphrase!2026"
        val payload = JSONObject()
            .put("name", "drime")
            .put("parameters", JSONObject().put("access_token", sampleSecret).put("password", sampleCrypt))
            .toString()
        val scrubbed = LogSanitizer.scrubValues(payload, listOf(sampleSecret, sampleCrypt))
        val passed = sampleSecret !in scrubbed && sampleCrypt !in scrubbed && "[REDACTED]" in scrubbed
        return StepResult("P1.7 Log Sanitization", passed, "scrubbed=$scrubbed")
    }

    private suspend fun createHttpRemote(name: String, url: String): RcResponse =
        transport.rpc(
            "config/create",
            JSONObject()
                .put("name", name)
                .put("type", "http")
                .put("parameters", JSONObject().put("url", url))
                .toString(),
        )

    private suspend fun deleteRemote(name: String) {
        transport.rpc("config/delete", JSONObject().put("name", name).toString())
    }

    private suspend fun startCopyFileAsync(srcFs: String, srcRemote: String, dstFs: String, dstRemote: String): RcResponse =
        transport.rpc(
            "operations/copyfile",
            JSONObject()
                .put("srcFs", srcFs)
                .put("srcRemote", srcRemote)
                .put("dstFs", dstFs)
                .put("dstRemote", dstRemote)
                .put("_async", true)
                .toString(),
        )

    private suspend fun awaitJob(jobId: Long, timeoutMs: Long): JSONObject? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val res = transport.rpc("job/status", JSONObject().put("jobid", jobId).toString())
            val obj = res.jsonOrNull()
            if (obj != null && obj.optBoolean("finished", false)) return obj
            delay(150L)
        }
        return null
    }

    private fun resolveDisplayName(uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val name = c.getString(0)
                if (!name.isNullOrBlank()) return name
            }
        }
        return "media_probe.bin"
    }

    private fun writeDeterministicFile(file: File, totalBytes: Long) {
        val chunk = ByteArray(64 * 1024) { i -> ((i * 31) and 0xFF).toByte() }
        FileOutputStream(file).use { out ->
            var remaining = totalBytes
            while (remaining > 0L) {
                val n = minOf(chunk.size.toLong(), remaining).toInt()
                out.write(chunk, 0, n)
                remaining -= n
            }
        }
    }

    private fun sha256(file: File): String = FileInputStream(file).use { sha256Stream(it) }

    private fun sha256Stream(input: java.io.InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            digest.update(buf, 0, n)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun usedMemoryBytes(): Long {
        val rt = Runtime.getRuntime()
        return rt.totalMemory() - rt.freeMemory()
    }
}

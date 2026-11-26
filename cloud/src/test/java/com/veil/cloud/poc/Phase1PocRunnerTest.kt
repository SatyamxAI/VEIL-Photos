package com.veil.cloud.poc

import android.content.Context
import com.veil.cloud.rclone.RcResponse
import com.veil.cloud.rclone.RcTransport
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
class Phase1PocRunnerTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun pocRunnerVerifiesProbesRoundtripCancelAndLogSanitization() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val fake = FakeRcTransport(temp.newFolder("stage"))
        val runner = Phase1PocRunner(context, fake)

        val probe = runner.probeRcEndpoints()
        assertTrue(probe.summary, probe.passed)

        val redaction = runner.verifyLogRedaction()
        assertTrue(redaction.summary, redaction.passed)

        val roundtrip = runner.runLocalRoundtripAndCancellation(sizeMiB = 2)
        assertTrue(roundtrip.summary, roundtrip.passed)
    }

    private class FakeRcTransport(private val stage: File) : RcTransport {
        private val remotes = ConcurrentHashMap<String, String>()
        private val jobs = ConcurrentHashMap<Long, JSONObject>()
        private val nextId = AtomicLong(1L)

        override suspend fun ensureInitialized(logLevel: String, memLimitMiB: Long): String = ""

        override suspend fun rpc(method: String, inputJson: String): RcResponse {
            val req = JSONObject(inputJson)
            return when (method) {
                "core/version", "core/stats", "config/listremotes", "job/list", "operations/list" ->
                    RcResponse(200, "{}")
                "config/create" -> {
                    val name = req.getString("name")
                    val url = req.getJSONObject("parameters").optString("url", "")
                    remotes[name] = url
                    RcResponse(200, "{}")
                }
                "config/delete" -> {
                    remotes.remove(req.getString("name"))
                    RcResponse(200, "{}")
                }
                "operations/copyfile" -> {
                    val srcFs = req.getString("srcFs")
                    val srcRemote = req.getString("srcRemote")
                    val dstFs = req.getString("dstFs")
                    val dstRemote = req.getString("dstRemote")
                    val dstFile = File(dstFs, dstRemote).apply { parentFile?.mkdirs() }
                    val async = req.optBoolean("_async", false)
                    val jobId = nextId.getAndIncrement()
                    if (srcFs.endsWith(":")) {
                        val base = remotes[srcFs.removeSuffix(":")] ?: return RcResponse(500, "{}")
                        val conn = URL(base + srcRemote).openConnection() as HttpURLConnection
                        conn.inputStream.use { inp -> dstFile.outputStream().use { out -> inp.copyTo(out) } }
                    } else {
                        File(srcFs, srcRemote).copyTo(dstFile, overwrite = true)
                    }
                    jobs[jobId] = JSONObject().put("id", jobId).put("finished", true).put("success", true)
                    if (async) RcResponse(200, JSONObject().put("jobid", jobId).toString()) else RcResponse(200, "{}")
                }
                "job/status" -> {
                    val id = req.getLong("jobid")
                    val status = jobs[id] ?: JSONObject().put("id", id).put("finished", true).put("success", true)
                    RcResponse(200, status.toString())
                }
                "job/stop" -> {
                    val id = req.getLong("jobid")
                    jobs[id] = JSONObject().put("id", id).put("finished", true).put("success", false).put("error", "stopped")
                    RcResponse(200, "{}")
                }
                else -> RcResponse(404, """{"error":"unknown"}""")
            }
        }

        override fun obscure(plain: String): String = "obs_$plain"
        override fun setConfigPassword(password: String) = Unit
        override fun registeredMethodsCount(): Int = 42
        override fun configFilePath(): String = File(stage, "rclone.conf").absolutePath
        override fun stagingDir(): File = stage.apply { mkdirs() }
    }
}

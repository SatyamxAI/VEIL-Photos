package com.veil.cloud.rclone

import android.content.Context
import com.veil.cloud.security.LogSanitizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.veil.rclone.veilbridge.Veilbridge
import java.io.File

data class RcResponse(
    val status: Int,
    val output: String,
) {
    val isOk: Boolean get() = status in 200..299

    fun jsonOrNull(): JSONObject? = runCatching { JSONObject(output) }.getOrNull()
}

/**
 * Abstraction over librclone RPC calls so production drives gomobile JNI while unit tests run
 * against deterministic in-memory fakes without native .so loading.
 */
interface RcTransport {
    suspend fun ensureInitialized(logLevel: String = "NOTICE", memLimitMiB: Long = 192L): String
    suspend fun rpc(method: String, inputJson: String = "{}"): RcResponse
    suspend fun stopJob(jobId: Long): RcResponse =
        rpc("job/stop", JSONObject().put("jobid", jobId).toString())

    fun obscure(plain: String): String
    fun setConfigPassword(password: String)
    fun registeredMethodsCount(): Int
    fun configFilePath(): String
    fun stagingDir(): File
}

/**
 * Production bridge to librclone (veilbridge.aar). Enforces Dispatchers.IO execution, Android
 * private paths under noBackupFilesDir, Go memory bounds, and secret-scrubbed diagnostics.
 */
class GomobileRcTransport(
    context: Context,
    private val configFileName: String = "veil_rclone.conf",
) : RcTransport {

    private val appContext = context.applicationContext
    private val initMutex = Mutex()

    @Volatile
    private var initialized = false

    private val configFile = File(appContext.noBackupFilesDir, configFileName)
    private val rcloneCacheDir = File(appContext.cacheDir, "rclone_cache")
    private val rcloneTempDir = File(appContext.noBackupFilesDir, "veil_stage")

    override suspend fun ensureInitialized(logLevel: String, memLimitMiB: Long): String {
        if (initialized) return ""
        return initMutex.withLock {
            if (initialized) return@withLock ""
            withContext(Dispatchers.IO) {
                appContext.noBackupFilesDir.mkdirs()
                rcloneCacheDir.mkdirs()
                rcloneTempDir.mkdirs()
                val cfgErr = Veilbridge.veilConfigureEnvironment(
                    configFile.absolutePath,
                    rcloneCacheDir.absolutePath,
                    rcloneTempDir.absolutePath,
                    logLevel,
                    memLimitMiB,
                )
                if (cfgErr.isNotEmpty()) return@withContext cfgErr
                Veilbridge.rcloneInitialize()
                initialized = true
                ""
            }
        }
    }

    override suspend fun rpc(method: String, inputJson: String): RcResponse {
        val err = ensureInitialized()
        if (err.isNotEmpty()) {
            return RcResponse(500, JSONObject().put("error", LogSanitizer.redact(err)).toString())
        }
        return withContext(Dispatchers.IO) {
            val res = Veilbridge.rcloneRPC(method, inputJson)
            RcResponse(status = res.status.toInt(), output = res.output)
        }
    }

    override fun obscure(plain: String): String = Veilbridge.veilObscure(plain)

    override fun setConfigPassword(password: String) {
        Veilbridge.veilSetConfigPassword(password)
    }

    override fun registeredMethodsCount(): Int = Veilbridge.veilRegisteredMethodsCount().toInt()

    override fun configFilePath(): String = configFile.absolutePath

    override fun stagingDir(): File = rcloneTempDir.apply { mkdirs() }
}

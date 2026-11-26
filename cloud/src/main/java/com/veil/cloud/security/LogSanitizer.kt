package com.veil.cloud.security

import org.json.JSONArray
import org.json.JSONObject

/**
 * Redacts credentials, tokens, passphrases, and secret config fields before diagnostics leave
 * memory or hit Android logs.
 */
object LogSanitizer {

    private val SensitiveKeys = setOf(
        "token",
        "access_token",
        "refresh_token",
        "pass",
        "password",
        "password2",
        "salt",
        "key",
        "api_key",
        "secret",
        "secret_access_key",
        "client_secret",
        "authorization",
        "config_data",
    )

    private val InlineSecretRegex = Regex(
        """(?i)(bearer\s+)[A-Za-z0-9._~+/=-]+|("(?:token|access_token|refresh_token|pass|password|password2|key|api_key|secret|secret_access_key|client_secret)"\s*:\s*)"[^"]*"""",
    )

    /** Returns a sanitized copy of a JSON payload or raw log string with secret values masked. */
    fun redact(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.startsWith("{")) {
            runCatching {
                val obj = JSONObject(trimmed)
                redactObject(obj)
                return obj.toString()
            }
        }
        return InlineSecretRegex.replace(raw) { match ->
            val bearerPrefix = match.groupValues.getOrNull(1).orEmpty()
            val jsonKeyPrefix = match.groupValues.getOrNull(2).orEmpty()
            when {
                bearerPrefix.isNotEmpty() -> "${bearerPrefix}[REDACTED]"
                jsonKeyPrefix.isNotEmpty() -> "$jsonKeyPrefix\"[REDACTED]\""
                else -> "[REDACTED]"
            }
        }
    }

    /** Replaces registered raw secrets if present verbatim inside arbitrary text. */
    fun scrubValues(text: String, secrets: Collection<String>): String {
        var result = redact(text)
        for (secret in secrets) {
            if (secret.length >= 4) {
                result = result.replace(secret, "[REDACTED]")
            }
        }
        return result
    }

    private fun redactObject(obj: JSONObject) {
        val keys = obj.keys().asSequence().toList()
        for (key in keys) {
            val value = obj.opt(key)
            if (key.lowercase() in SensitiveKeys) {
                obj.put(key, "[REDACTED]")
            } else {
                when (value) {
                    is JSONObject -> redactObject(value)
                    is JSONArray -> redactArray(value)
                }
            }
        }
    }

    private fun redactArray(arr: JSONArray) {
        for (i in 0 until arr.length()) {
            when (val item = arr.opt(i)) {
                is JSONObject -> redactObject(item)
                is JSONArray -> redactArray(item)
            }
        }
    }
}

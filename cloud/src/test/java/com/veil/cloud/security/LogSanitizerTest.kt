package com.veil.cloud.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogSanitizerTest {

    @Test
    fun nestedJsonSecretsAreRedacted() {
        val raw = """
            {
              "name": "drime_1",
              "parameters": {
                "access_token": "tok_super_secret_123",
                "password": "my_crypt_password",
                "nested": {
                  "refresh_token": "ref_456"
                },
                "safe": "visible"
              }
            }
        """.trimIndent()

        val sanitized = LogSanitizer.redact(raw)
        assertFalse(sanitized.contains("tok_super_secret_123"))
        assertFalse(sanitized.contains("my_crypt_password"))
        assertFalse(sanitized.contains("ref_456"))
        assertTrue(sanitized.contains("visible"))
        assertTrue(sanitized.contains("[REDACTED]"))
    }

    @Test
    fun bearerHeaderAndRawSecretsAreScrubbed() {
        val secret = "DrimeApiKey_XYZ987"
        val line = "Authorization: Bearer abc.def.ghi token=$secret"
        val scrubbed = LogSanitizer.scrubValues(line, listOf(secret))
        assertFalse(scrubbed.contains("abc.def.ghi"))
        assertFalse(scrubbed.contains(secret))
        assertTrue(scrubbed.contains("[REDACTED]"))
    }
}

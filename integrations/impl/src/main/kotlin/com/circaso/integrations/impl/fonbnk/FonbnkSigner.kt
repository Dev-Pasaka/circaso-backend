package com.circaso.integrations.impl.fonbnk

import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Signs a request to Fonbnk: base64 of HMAC-SHA256 over `{timestamp in ms}:{path with its query, exactly as sent}`,
 * keyed with the base64-decoded API secret. The body is not part of it. A signature is good for 60 seconds.
 */
internal class FonbnkSigner private constructor(private val key: SecretKeySpec) {
    fun sign(timestampMillis: Long, pathAndQuery: String): String {
        val mac = Mac.getInstance(HMAC).apply { init(key) }
        return Base64.getEncoder().encodeToString(mac.doFinal("$timestampMillis:$pathAndQuery".toByteArray()))
    }

    override fun toString(): String = "FonbnkSigner(***)"

    companion object {
        private const val HMAC = "HmacSHA256"
        private const val BASE64_GROUP = 4

        /**
         * A signer for [secret], which the dashboard shows with or without its `=` padding; null when it isn't base64,
         * so that a badly pasted secret makes the partner unavailable instead of stopping the server.
         */
        fun of(secret: String): FonbnkSigner? {
            val bare = secret.trim().trimEnd('=')
            val padded = bare + "=".repeat((BASE64_GROUP - bare.length % BASE64_GROUP) % BASE64_GROUP)
            val key = runCatching { Base64.getDecoder().decode(padded) }.getOrNull()
            return key?.takeIf { it.isNotEmpty() }?.let { FonbnkSigner(SecretKeySpec(it, HMAC)) }
        }
    }
}

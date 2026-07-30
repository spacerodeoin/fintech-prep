package dev.prep.pinning

import java.security.MessageDigest
import java.security.PublicKey
import java.util.Base64

/**
 * Computes the pin value for a public key.
 *
 * `PublicKey.getEncoded()` on an X.509 key already returns the DER-encoded
 * SubjectPublicKeyInfo — the exact bytes that must be hashed. Hash those with SHA-256,
 * base64 the digest, prefix `sha256/`.
 *
 * The equivalent from a shell, useful to cross-check against production:
 *
 * ```
 * openssl s_client -servername api.example.com -connect api.example.com:443 \
 *   | openssl x509 -pubkey -noout \
 *   | openssl pkey -pubin -outform der \
 *   | openssl dgst -sha256 -binary \
 *   | openssl enc -base64
 * ```
 */
object SpkiPin {

    const val PREFIX = "sha256/"

    fun of(publicKey: PublicKey): Spki {
        // getEncoded() on an X.509 key is already the DER SubjectPublicKeyInfo — hash
        // exactly those bytes, not the certificate and not the raw curve point. It is
        // documented to return null for keys that do not support encoding (hardware-backed
        // / PKCS#11); Kotlin types that as ByteArray! so the compiler cannot catch it. Fail
        // loudly rather than NPE deep in a handshake.
        val encoded = publicKey.encoded
            ?: throw IllegalArgumentException("public key does not support encoding; cannot pin it")
        val digest = MessageDigest.getInstance("SHA-256").digest(encoded)
        return Spki(PREFIX + Base64.getEncoder().encodeToString(digest))
    }
}

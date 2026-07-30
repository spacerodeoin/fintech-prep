package dev.prep.pinning

import java.security.PublicKey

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
        TODO("Session 4: implement me")
    }
}

package dev.prep.pinning

import org.junit.jupiter.api.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SpkiPinTest {

    companion object {
        // Generated once: keygen is the expensive part of this class.
        private fun keyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()

        private val keyA: KeyPair = keyPair()
        private val keyB: KeyPair = keyPair()
    }

    @Test
    fun `the same key always produces the same pin`() {
        // If this ever varies, a rebuild of the same certificate breaks the pin.
        assertEquals(SpkiPin.of(keyA.public), SpkiPin.of(keyA.public))
    }

    @Test
    fun `different keys produce different pins`() {
        assertNotEquals(SpkiPin.of(keyA.public), SpkiPin.of(keyB.public))
    }

    @Test
    fun `the pin carries the sha256 prefix expected on the wire`() {
        assertTrue(
            SpkiPin.of(keyA.public).value.startsWith(SpkiPin.PREFIX),
            "OkHttp and HPKP both expect the algorithm prefix",
        )
    }

    @Test
    fun `the digest is a base64 encoded sha256`() {
        // 32 raw bytes -> 44 base64 characters including the single '=' pad.
        val digest = SpkiPin.of(keyA.public).value.removePrefix(SpkiPin.PREFIX)
        assertEquals(44, digest.length, "got '$digest'")
        assertTrue(digest.endsWith("="), "a 32-byte digest always pads once; got '$digest'")
    }

    @Test
    fun `the pin hashes the encoded SubjectPublicKeyInfo`() {
        // Cross-check against the openssl pipeline documented on SpkiPin: the bytes fed
        // to SHA-256 must be exactly PublicKey.encoded, not the certificate, and not the
        // raw curve point.
        val expected = java.security.MessageDigest.getInstance("SHA-256")
            .digest(keyA.public.encoded)
            .let { java.util.Base64.getEncoder().encodeToString(it) }
        assertEquals(SpkiPin.PREFIX + expected, SpkiPin.of(keyA.public).value)
    }
}

package com.kesho.linksync.core.security

import com.goterl.lazysodium.LazySodiumAndroid
import com.goterl.lazysodium.SodiumAndroid
import com.goterl.lazysodium.interfaces.AEAD
import java.nio.ByteBuffer

/**
 * Handles XChaCha20-Poly1305 encryption/decryption for an established session.
 * Matches the Windows implementation in crypto.rs.
 *
 * BUG-H2 COMPATIBILITY NOTES:
 * - Key Exchange: Both sides use raw X25519 Diffie-Hellman (RFC 7748).
 *   Android: lazysodium.cryptoScalarMult() — clamps scalar internally.
 *   Windows: x25519_dalek::StaticSecret::diffie_hellman() — clamps scalar internally.
 *   Both produce identical 32-byte shared secrets from the same key pairs.
 *
 * - Encryption: Both use XChaCha20-Poly1305 (RFC 7539 extended nonce variant).
 *   Android: lazysodium.cryptoAeadXChaCha20Poly1305IetfEncrypt()
 *   Windows: chacha20poly1305::XChaCha20Poly1305
 *   Wire format: [24-byte nonce][ciphertext + 16-byte auth tag]
 *
 * - Both implementations use IETF variant with 24-byte nonces and 16-byte auth tags.
 */
class SecureSession(private val sharedSecret: ByteArray) {
    private val sodium = LazySodiumAndroid(SodiumAndroid())

    init {
        require(sharedSecret.size == 32) { "Shared secret must be exactly 32 bytes (XChaCha20-Poly1305 key length)" }
    }

    /**
     * Encrypts plaintext and prepends a random 24-byte nonce.
     */
    fun encrypt(plaintext: ByteArray): ByteArray {
        val nonce = sodium.randomBytesBuf(AEAD.XCHACHA20POLY1305_IETF_NPUBBYTES)
        val ciphertext = ByteArray(plaintext.size + AEAD.XCHACHA20POLY1305_IETF_ABYTES)
        
        val res = sodium.cryptoAeadXChaCha20Poly1305IetfEncrypt(
            ciphertext,
            null,
            plaintext,
            plaintext.size.toLong(),
            null,
            0L,
            null,
            nonce,
            sharedSecret
        )
        
        if (!res) throw Exception("Encryption failed")

        // Concat: Nonce (24) + Ciphertext
        return ByteBuffer.allocate(nonce.size + ciphertext.size)
            .put(nonce)
            .put(ciphertext)
            .array()
    }

    /**
     * Decrypts a payload that has a 24-byte nonce prepended.
     */
    fun decrypt(data: ByteArray): ByteArray {
        val minExpected = AEAD.XCHACHA20POLY1305_IETF_NPUBBYTES + AEAD.XCHACHA20POLY1305_IETF_ABYTES
        if (data.size < minExpected) {
            throw IllegalArgumentException("Payload too short: expected at least $minExpected bytes (nonce + auth tag), but got ${data.size}")
        }

        val nonce = data.sliceArray(0 until AEAD.XCHACHA20POLY1305_IETF_NPUBBYTES)
        val ciphertext = data.sliceArray(AEAD.XCHACHA20POLY1305_IETF_NPUBBYTES until data.size)
        
        val plaintext = ByteArray(ciphertext.size - AEAD.XCHACHA20POLY1305_IETF_ABYTES)
        
        val res = sodium.cryptoAeadXChaCha20Poly1305IetfDecrypt(
            plaintext,
            null,
            null,
            ciphertext,
            ciphertext.size.toLong(),
            null,
            0L,
            nonce,
            sharedSecret
        )

        if (!res) throw Exception("Decryption failed (invalid key or tampered data)")
        return plaintext
    }
}

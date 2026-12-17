package com.ramnotes.ram_notes.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec

object DeviceIdentity {
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "ram_notes_device_ecdsa"
    const val MAX_CLOCK_SKEW_MS = 30_000L

    private val random = SecureRandom()

    private fun ensureKeyPair(): KeyStore.PrivateKeyEntry {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = ks.getEntry(KEY_ALIAS, null) as? KeyStore.PrivateKeyEntry
        if (existing != null) return existing

        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
        )
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .build()
        kpg.initialize(spec)
        kpg.generateKeyPair()
        return ks.getEntry(KEY_ALIAS, null) as KeyStore.PrivateKeyEntry
    }

    fun getDeviceId(): String {
        val pubBytes = ensureKeyPair().certificate.publicKey.encoded
        return computeDeviceId(pubBytes)
    }

    fun getPublicKeyB64(): String {
        val pubBytes = ensureKeyPair().certificate.publicKey.encoded
        return Base64.encodeToString(pubBytes, Base64.NO_WRAP)
    }

    fun signPayload(tsMs: Long, nonce: String, body: ByteArray): String {
        val priv: PrivateKey = ensureKeyPair().privateKey
        val msg = buildSigningMessage(tsMs, nonce, body)
        val sig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(priv)
            update(msg.toByteArray(Charsets.UTF_8))
        }.sign()
        return Base64.encodeToString(sig, Base64.NO_WRAP)
    }

    fun verifySignature(
        spkiB64: String,
        tsMs: Long,
        nonce: String,
        body: ByteArray,
        sigB64: String
    ): Boolean {
        return try {
            val pubBytes = Base64.decode(spkiB64.trim(), Base64.DEFAULT)
            val pubKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(pubBytes))
            val sigBytes = Base64.decode(sigB64.trim(), Base64.DEFAULT)
            val msg = buildSigningMessage(tsMs, nonce, body)
            Signature.getInstance("SHA256withECDSA").apply {
                initVerify(pubKey)
                update(msg.toByteArray(Charsets.UTF_8))
            }.verify(sigBytes)
        } catch (_: Exception) {
            false
        }
    }

    fun decodeB64UrlToStdB64(b64Url: String): String? {
        return try {
            val raw = Base64.decode(b64Url.trim(), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
            Base64.encodeToString(raw, Base64.NO_WRAP)
        } catch (_: Exception) {
            null
        }
    }

    fun computeDeviceId(spkiBytes: ByteArray): String {
        return sha256Hex(spkiBytes).substring(0, 16)
    }

    fun sha256Hex(data: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(data)
        return toHex(digest)
    }

    fun randomHex16(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        return toHex(bytes)
    }

    private fun buildSigningMessage(tsMs: Long, nonce: String, body: ByteArray): String {
        return "$tsMs:$nonce:${sha256Hex(body)}"
    }

    private fun toHex(bytes: ByteArray): String {
        val hexChars = "0123456789abcdef"
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(hexChars[v ushr 4])
            sb.append(hexChars[v and 0x0F])
        }
        return sb.toString()
    }
}

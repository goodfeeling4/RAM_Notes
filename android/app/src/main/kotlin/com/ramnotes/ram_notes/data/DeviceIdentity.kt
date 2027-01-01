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
    private val keyLock = Any()

    @Volatile
    private var cachedKeyPair: KeyStore.PrivateKeyEntry? = null
    @Volatile
    private var cachedDeviceId: String? = null
    @Volatile
    private var cachedPublicKeyB64: String? = null

    private fun ensureKeyPair(): KeyStore.PrivateKeyEntry {
        cachedKeyPair?.let { return it }
        return synchronized(keyLock) {
            cachedKeyPair?.let { return@synchronized it }
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val existing = ks.getEntry(KEY_ALIAS, null) as? KeyStore.PrivateKeyEntry
            if (existing != null) {
                cachedKeyPair = existing
                return@synchronized existing
            }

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
            (ks.getEntry(KEY_ALIAS, null) as KeyStore.PrivateKeyEntry).also {
                cachedKeyPair = it
            }
        }
    }

    fun getDeviceId(): String {
        cachedDeviceId?.let { return it }
        val pubBytes = ensureKeyPair().certificate.publicKey.encoded
        return computeDeviceId(pubBytes).also { cachedDeviceId = it }
    }

    fun regenerate() {
        synchronized(keyLock) {
            cachedKeyPair = null
            cachedDeviceId = null
            cachedPublicKeyB64 = null
            SyncCipher.clearUnwrappedCache()
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            if (ks.containsAlias(KEY_ALIAS)) {
                ks.deleteEntry(KEY_ALIAS)
            }
            ensureKeyPair()
        }
    }

    fun getPublicKeyB64(): String {
        cachedPublicKeyB64?.let { return it }
        val pubBytes = ensureKeyPair().certificate.publicKey.encoded
        return Base64.encodeToString(pubBytes, Base64.NO_WRAP).also { cachedPublicKeyB64 = it }
    }

    fun signPayload(
        direction: String,
        method: String,
        path: String,
        tsMs: Long,
        nonce: String,
        enc: String,
        iv: String,
        body: ByteArray
    ): String {
        val priv: PrivateKey = ensureKeyPair().privateKey
        val msg = buildSigningMessage(direction, method, path, getDeviceId(), tsMs, nonce, enc, iv, body)
        val sig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(priv)
            update(msg.toByteArray(Charsets.UTF_8))
        }.sign()
        return Base64.encodeToString(sig, Base64.NO_WRAP)
    }

    fun isValidEcPublicKey(spkiBytes: ByteArray): Boolean {
        return try {
            val pk = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spkiBytes))
            pk != null
        } catch (_: Exception) {
            false
        }
    }

    fun verifySignature(
        spkiB64: String,
        direction: String,
        method: String,
        path: String,
        senderId: String,
        tsMs: Long,
        nonce: String,
        enc: String,
        iv: String,
        body: ByteArray,
        sigB64: String
    ): Boolean {
        return try {
            val pubBytes = Base64.decode(spkiB64.trim(), Base64.DEFAULT)
            val pubKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(pubBytes))
            val sigBytes = Base64.decode(sigB64.trim(), Base64.DEFAULT)
            val msg = buildSigningMessage(direction, method, path, senderId, tsMs, nonce, enc, iv, body)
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

    private fun buildSigningMessage(
        direction: String,
        method: String,
        path: String,
        senderId: String,
        tsMs: Long,
        nonce: String,
        enc: String,
        iv: String,
        body: ByteArray
    ): String {
        return "$direction:$method:$path:$senderId:$tsMs:$nonce:$enc:$iv:${sha256Hex(body)}"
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

// --- HKDF-SHA256 + Ephemeral ECDH + KeyStore Key-Wrapping + AES-256-GCM ---
object SyncCipher {
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val WRAP_KEY_ALIAS = "ram_notes_db_wrap_key"
    private const val WRAPPED_PREFIX = "ks1:"
    private val random = SecureRandom()
    private val wrapKeyLock = Any()

    @Volatile
    private var cachedWrapKey: javax.crypto.SecretKey? = null
    private val unwrappedCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun clearUnwrappedCache() {
        unwrappedCache.clear()
    }

    fun generateEphemeralEcdhPair(): java.security.KeyPair {
        return KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
    }

    fun ecdhSecret(privKey: PrivateKey, peerSpkiB64: String): ByteArray {
        val kf = KeyFactory.getInstance("EC")
        val peerPub = kf.generatePublic(
            X509EncodedKeySpec(Base64.decode(peerSpkiB64.trim(), Base64.DEFAULT))
        )
        val ka = javax.crypto.KeyAgreement.getInstance("ECDH")
        ka.init(privKey)
        ka.doPhase(peerPub, true)
        return ka.generateSecret()
    }

    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, len: Int = 32): ByteArray {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        val actualSalt = if (salt.isEmpty()) ByteArray(32) else salt
        mac.init(javax.crypto.spec.SecretKeySpec(actualSalt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)

        val out = ByteArray(len)
        var t = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < len) {
            mac.init(javax.crypto.spec.SecretKeySpec(prk, "HmacSHA256"))
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            val copyLen = minOf(t.size, len - offset)
            System.arraycopy(t, 0, out, offset, copyLen)
            offset += copyLen
            counter++
        }
        return out
    }

    fun hkdfDeriveB64(ikmB64: String, salt: ByteArray, info: ByteArray): String {
        val ikm = Base64.decode(ikmB64.trim(), Base64.DEFAULT)
        return Base64.encodeToString(hkdfSha256(ikm, salt, info), Base64.NO_WRAP)
    }

    private fun getOrCreateWrapKey(): javax.crypto.SecretKey {
        cachedWrapKey?.let { return it }
        return synchronized(wrapKeyLock) {
            cachedWrapKey?.let { return@synchronized it }
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val existing = ks.getKey(WRAP_KEY_ALIAS, null) as? javax.crypto.SecretKey
            if (existing != null) {
                cachedWrapKey = existing
                return@synchronized existing
            }
            val kg = javax.crypto.KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES,
                KEYSTORE_PROVIDER
            )
            val spec = KeyGenParameterSpec.Builder(
                WRAP_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            kg.init(spec)
            kg.generateKey().also { cachedWrapKey = it }
        }
    }

    fun wrapKeyForStorage(rawKeyB64: String): String {
        if (rawKeyB64.isBlank()) return ""
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, getOrCreateWrapKey())
        val ct = cipher.doFinal(rawKeyB64.toByteArray(Charsets.UTF_8))
        val ivB64 = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val ctB64 = Base64.encodeToString(ct, Base64.NO_WRAP)
        return "$WRAPPED_PREFIX$ivB64:$ctB64"
    }

    fun unwrapKeyFromStorage(stored: String): String {
        if (stored.isBlank()) return ""
        // Reject unwrapped legacy plaintext keys rather than silently downgrading.
        if (!stored.startsWith(WRAPPED_PREFIX)) return ""
        unwrappedCache[stored]?.let { return it }
        val parts = stored.removePrefix(WRAPPED_PREFIX).split(":", limit = 2)
        if (parts.size != 2) return ""
        val iv = Base64.decode(parts[0], Base64.DEFAULT)
        if (iv.size != 12) return ""
        val ct = Base64.decode(parts[1], Base64.DEFAULT)
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            javax.crypto.Cipher.DECRYPT_MODE,
            getOrCreateWrapKey(),
            javax.crypto.spec.GCMParameterSpec(128, iv)
        )
        return String(cipher.doFinal(ct), Charsets.UTF_8).also { unwrappedCache[stored] = it }
    }

    fun buildAesAad(
        direction: String,
        method: String,
        path: String,
        senderId: String,
        tsMs: Long,
        nonce: String
    ): ByteArray {
        return "$direction:$method:$path:$senderId:$tsMs:$nonce".toByteArray(Charsets.UTF_8)
    }

    fun encryptAesGcm(
        aesKeyB64: String,
        plaintext: ByteArray,
        aad: ByteArray = ByteArray(0)
    ): Pair<String, ByteArray> {
        val keyBytes = Base64.decode(aesKeyB64.trim(), Base64.DEFAULT)
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            javax.crypto.Cipher.ENCRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(keyBytes, "AES"),
            javax.crypto.spec.GCMParameterSpec(128, iv)
        )
        if (aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }
        val ct = cipher.doFinal(plaintext)
        return Base64.encodeToString(iv, Base64.NO_WRAP) to ct
    }

    fun decryptAesGcm(
        aesKeyB64: String,
        ivB64: String,
        ciphertext: ByteArray,
        aad: ByteArray = ByteArray(0)
    ): ByteArray {
        val keyBytes = Base64.decode(aesKeyB64.trim(), Base64.DEFAULT)
        val iv = Base64.decode(ivB64.trim(), Base64.DEFAULT)
        if (iv.size != 12) {
            throw IllegalArgumentException("Invalid AES-GCM IV length")
        }
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            javax.crypto.Cipher.DECRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(keyBytes, "AES"),
            javax.crypto.spec.GCMParameterSpec(128, iv)
        )
        if (aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }
        return cipher.doFinal(ciphertext)
    }
}

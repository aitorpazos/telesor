package dev.telesor.crypto

import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** P-256 ECDH authenticated by a 256-bit out-of-band token (NOT a short password).
 * HKDF-SHA256 separates directions and transport epochs; ordered AES-GCM records reject replay.
 * Each instance is single-peer/single-epoch. Never persist its keys or reuse a transport epoch.
 */
class SessionCrypto {
    private val pair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()
    val publicKeyBase64: String get() = Base64.getEncoder().encodeToString(pair.public.encoded)
    private var root: ByteArray? = null
    private var lowKey = false
    private var tx: ByteArray? = null
    private var rx: ByteArray? = null
    private var sent = 0L
    private var received = 0L

    fun deriveSessionKey(remotePublicKeyBase64: String, pairingCode: String) {
        check(root == null) { "Pairing keys already installed; create a new session" }
        val token = tokenBytes(pairingCode)
        require(remotePublicKeyBase64 != publicKeyBase64) { "Reflected public key" }
        val remote = KeyFactory.getInstance("EC").generatePublic(
            X509EncodedKeySpec(Base64.getDecoder().decode(remotePublicKeyBase64)))
        val ec = remote as java.security.interfaces.ECPublicKey
        val local = pair.public as java.security.interfaces.ECPublicKey
        require(ec.params.order == local.params.order && ec.params.generator == local.params.generator &&
            ec.params.curve == local.params.curve) { "Unsupported curve" }
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(pair.private)
        agreement.doPhase(remote, true)
        val secret = agreement.generateSecret()
        lowKey = publicKeyBase64 < remotePublicKeyBase64
        val keys = listOf(publicKeyBase64, remotePublicKeyBase64).sorted()
        install(hkdf(secret, token, transcript("telesor-pair-v2", *keys.toTypedArray())))
        secret.fill(0)
        token.fill(0)
    }

    private fun install(material: ByteArray) {
        root = material
        val lo = hkdf(material, ByteArray(32), "v2-low-to-high".toByteArray())
        val hi = hkdf(material, ByteArray(32), "v2-high-to-low".toByteArray())
        tx = if (lowKey) lo else hi
        rx = if (lowKey) hi else lo
    }

    fun forTransport(localNonce: ByteArray, remoteNonce: ByteArray): SessionCrypto {
        require(localNonce.size == 32 && remoteNonce.size == 32 && !localNonce.contentEquals(remoteNonce))
        val salt = if (lowKey) localNonce + remoteNonce else remoteNonce + localNonce
        return SessionCrypto().also {
            it.lowKey = lowKey
            it.install(hkdf(checkNotNull(root), salt, "telesor-tcp-v2".toByteArray()))
        }
    }

    @Synchronized
    fun encrypt(plaintext: ByteArray, aad: ByteArray = byteArrayOf()): ByteArray {
        check(sent < Long.MAX_VALUE) { "Record counter exhausted" }
        val sequence = ByteBuffer.allocate(8).putLong(sent).array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(checkNotNull(tx), "AES"),
            GCMParameterSpec(128, ByteArray(4) + sequence))
        cipher.updateAAD(sequence + aad)
        val ciphertext = cipher.doFinal(plaintext)
        sent++
        return sequence + ciphertext
    }

    @Synchronized
    fun decrypt(data: ByteArray, aad: ByteArray = byteArrayOf()): ByteArray {
        require(data.size >= 24) { "Truncated record" }
        val sequence = data.copyOfRange(0, 8)
        require(ByteBuffer.wrap(sequence).long == received && received < Long.MAX_VALUE) { "Replayed or out-of-order record" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(checkNotNull(rx), "AES"),
            GCMParameterSpec(128, ByteArray(4) + sequence))
        cipher.updateAAD(sequence + aad)
        val plaintext = cipher.doFinal(data, 8, data.size - 8)
        received++
        return plaintext
    }

    fun hasSessionKey(): Boolean = root != null

    companion object {
        const val RECORD_OVERHEAD = 24
        fun generatePairingCode(): String = ByteArray(32).also { SecureRandom().nextBytes(it) }.toHex()
        fun validToken(token: String): Boolean = token.matches(Regex("[0-9a-fA-F]{64}"))
        private fun tokenBytes(token: String): ByteArray {
            require(validToken(token)) { "A 64-hex-character pairing token is required; legacy short codes are unsafe" }
            return token.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        }
        fun proof(token: String, vararg fields: String): String = hmac(tokenBytes(token), transcript(*fields)).toHex()
        fun verifyProof(token: String, proof: String, vararg fields: String) {
            require(proof.length == 64 && MessageDigest.isEqual(
                proof.lowercase().toByteArray(), proof(token, *fields).toByteArray())) { "Pairing authentication failed" }
        }
        private fun transcript(vararg fields: String): ByteArray = fields.fold(byteArrayOf()) { acc, field ->
            val data = field.toByteArray(Charsets.UTF_8)
            acc + ByteBuffer.allocate(4).putInt(data.size).array() + data
        }
        private fun hmac(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256")); doFinal(data)
        }
        // RFC 5869, one SHA256 block gives the required 32 bytes.
        private fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray =
            hmac(hmac(salt, ikm), info + byteArrayOf(1))
        private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
    }
}

package dev.telesor.crypto

import org.junit.Assert.*
import org.junit.Test

class SessionCryptoTest {

    private val tokenA = "11".repeat(32)
    private val tokenB = "22".repeat(32)

    @Test
    fun `generatePairingCode returns 64-hex token`() {
        repeat(100) {
            val code = SessionCrypto.generatePairingCode()
            assertEquals("Token must be 256-bit", 64, code.length)
            assertTrue("Token must be hex", SessionCrypto.validToken(code))
        }
    }

    @Test
    fun `validToken rejects short codes and non-hex`() {
        assertFalse(SessionCrypto.validToken("123456"))
        assertFalse(SessionCrypto.validToken("zz".repeat(32)))
        assertFalse(SessionCrypto.validToken("11".repeat(31)))
        assertTrue(SessionCrypto.validToken("AB".repeat(32)))
    }

    @Test
    fun `publicKeyBase64 is non-empty and valid base64`() {
        val crypto = SessionCrypto()
        val pubKey = crypto.publicKeyBase64
        assertTrue("Public key should not be blank", pubKey.isNotBlank())
        val decoded = java.util.Base64.getDecoder().decode(pubKey)
        assertTrue("Decoded key should have bytes", decoded.isNotEmpty())
    }

    @Test
    fun `two instances can derive same session key and encrypt-decrypt`() {
        val alice = SessionCrypto()
        val bob = SessionCrypto()

        alice.deriveSessionKey(bob.publicKeyBase64, tokenA)
        bob.deriveSessionKey(alice.publicKeyBase64, tokenA)

        assertTrue(alice.hasSessionKey())
        assertTrue(bob.hasSessionKey())

        val plaintext = "Hello from Alice!".toByteArray()
        val decrypted = bob.decrypt(alice.encrypt(plaintext))
        assertArrayEquals(plaintext, decrypted)

        val plaintext2 = "Hello from Bob!".toByteArray()
        val decrypted2 = alice.decrypt(bob.encrypt(plaintext2))
        assertArrayEquals(plaintext2, decrypted2)
    }

    @Test
    fun `different tokens produce incompatible keys`() {
        val alice = SessionCrypto()
        val bob = SessionCrypto()

        alice.deriveSessionKey(bob.publicKeyBase64, tokenA)
        bob.deriveSessionKey(alice.publicKeyBase64, tokenB)

        val encrypted = alice.encrypt("Secret message".toByteArray())
        try {
            bob.decrypt(encrypted)
            fail("Decryption should fail with mismatched token")
        } catch (e: Exception) {
            // Expected: AEADBadTagException or similar
        }
    }

    @Test
    fun `invalid token format is rejected`() {
        val alice = SessionCrypto()
        val bob = SessionCrypto()
        try {
            alice.deriveSessionKey(bob.publicKeyBase64, "123456")
            fail("Legacy short codes must be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("64-hex"))
        }
    }

    @Test
    fun `reflected public key is rejected`() {
        val alice = SessionCrypto()
        try {
            alice.deriveSessionKey(alice.publicKeyBase64, tokenA)
            fail("Self key agreement must be rejected")
        } catch (e: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun `second derivation on same instance is rejected`() {
        val alice = SessionCrypto()
        val bob = SessionCrypto()
        alice.deriveSessionKey(bob.publicKeyBase64, tokenA)
        try {
            alice.deriveSessionKey(bob.publicKeyBase64, tokenA)
            fail("Re-derivation would reset counters; must be rejected")
        } catch (e: IllegalStateException) {
            // Expected
        }
    }

    @Test
    fun `records carry sequence numbers and differ per send`() {
        val alice = SessionCrypto()
        val bob = SessionCrypto()
        alice.deriveSessionKey(bob.publicKeyBase64, tokenA)
        bob.deriveSessionKey(alice.publicKeyBase64, tokenA)

        val enc1 = alice.encrypt("Same message".toByteArray())
        val enc2 = alice.encrypt("Same message".toByteArray())
        assertFalse("Records must differ (sequence number)", enc1.contentEquals(enc2))
        // Sequence prefix is an 8-byte big-endian counter
        assertEquals(0L, java.nio.ByteBuffer.wrap(enc1.copyOfRange(0, 8)).long)
        assertEquals(1L, java.nio.ByteBuffer.wrap(enc2.copyOfRange(0, 8)).long)
    }

    @Test
    fun `replayed record is rejected`() {
        val alice = SessionCrypto()
        val bob = SessionCrypto()
        alice.deriveSessionKey(bob.publicKeyBase64, tokenA)
        bob.deriveSessionKey(alice.publicKeyBase64, tokenA)

        val record = alice.encrypt("once".toByteArray())
        bob.decrypt(record)
        try {
            bob.decrypt(record)
            fail("Replay must be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("Replay"))
        }
    }

    @Test
    fun `out-of-order record is rejected`() {
        val alice = SessionCrypto()
        val bob = SessionCrypto()
        alice.deriveSessionKey(bob.publicKeyBase64, tokenA)
        bob.deriveSessionKey(alice.publicKeyBase64, tokenA)

        val first = alice.encrypt("first".toByteArray())
        val second = alice.encrypt("second".toByteArray())
        // Record 1 arriving before record 0 must be rejected...
        try {
            bob.decrypt(second)
            fail("Out-of-order records must be rejected")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
        // ...the counter only advances on accepted records, so the missing
        // record 0 is still accepted, and record 1 then completes the stream.
        bob.decrypt(first)
        bob.decrypt(second)
        // A genuinely replayed record is still rejected.
        try {
            bob.decrypt(first)
            fail("Replay must be rejected")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun `tampered ciphertext is rejected`() {
        val alice = SessionCrypto()
        val bob = SessionCrypto()
        alice.deriveSessionKey(bob.publicKeyBase64, tokenA)
        bob.deriveSessionKey(alice.publicKeyBase64, tokenA)

        val record = alice.encrypt("tamper target".toByteArray())
        record[record.size - 1] = (record[record.size - 1].toInt() xor 0x01).toByte()
        try {
            bob.decrypt(record)
            fail("Tampered record must be rejected")
        } catch (e: Exception) {
            // Expected: AEADBadTagException
        }
    }

    @Test
    fun `tampered sequence number is rejected`() {
        val alice = SessionCrypto()
        val bob = SessionCrypto()
        alice.deriveSessionKey(bob.publicKeyBase64, tokenA)
        bob.deriveSessionKey(alice.publicKeyBase64, tokenA)

        val record = alice.encrypt("tamper target".toByteArray())
        record[7] = (record[7].toInt() xor 0x01).toByte() // flip high sequence byte
        try {
            bob.decrypt(record)
            fail("Tampered sequence must be rejected")
        } catch (e: Exception) {
            // Expected: replay check or AEAD tag failure
        }
    }

    @Test
    fun `directional keys are separated`() {
        val alice = SessionCrypto()
        val bob = SessionCrypto()
        alice.deriveSessionKey(bob.publicKeyBase64, tokenA)
        bob.deriveSessionKey(alice.publicKeyBase64, tokenA)

        // Alice's outgoing record cannot be decrypted as Bob's outgoing stream.
        val fromAlice = alice.encrypt("a->b".toByteArray())
        try {
            alice.decrypt(fromAlice)
            fail("Direction separation violated")
        } catch (e: Exception) {
            // Expected: replay (own sequence) or tag failure
        }
        // And Bob receives it on his rx stream.
        assertArrayEquals("a->b".toByteArray(), bob.decrypt(fromAlice))
    }

    @Test
    fun `transport epoch derives fresh independent keys`() {
        val alice = SessionCrypto()
        val bob = SessionCrypto()
        alice.deriveSessionKey(bob.publicKeyBase64, tokenA)
        bob.deriveSessionKey(alice.publicKeyBase64, tokenA)

        val aNonce = ByteArray(32) { it.toByte() }
        val bNonce = ByteArray(32) { (it + 100).toByte() }
        val aliceTransport = alice.forTransport(aNonce, bNonce)
        val bobTransport = bob.forTransport(bNonce, aNonce)

        val plaintext = "epoch 1 data".toByteArray()
        assertArrayEquals(plaintext, bobTransport.decrypt(aliceTransport.encrypt(plaintext)))
        assertArrayEquals(plaintext, aliceTransport.decrypt(bobTransport.encrypt(plaintext)))

        // Pairing instance counters are untouched by transport use.
        val pairingRecord = alice.encrypt("pairing-level".toByteArray())
        assertArrayEquals("pairing-level".toByteArray(), bob.decrypt(pairingRecord))
    }

    @Test
    fun `transport rejects identical nonces and wrong sizes`() {
        val alice = SessionCrypto()
        val bob = SessionCrypto()
        alice.deriveSessionKey(bob.publicKeyBase64, tokenA)
        val nonce = ByteArray(32) { 7 }
        try {
            alice.forTransport(nonce, nonce.copyOf())
            fail("Identical nonces must be rejected")
        } catch (e: IllegalArgumentException) {
            // Expected
        }
        try {
            alice.forTransport(ByteArray(16), ByteArray(16))
            fail("Wrong nonce size must be rejected")
        } catch (e: IllegalArgumentException) {
            // Expected
        }
    }

    @Test(expected = IllegalStateException::class)
    fun `encrypt before deriveSessionKey throws`() {
        val crypto = SessionCrypto()
        crypto.encrypt("test".toByteArray())
    }

    @Test(expected = IllegalStateException::class)
    fun `decrypt before deriveSessionKey throws`() {
        val crypto = SessionCrypto()
        crypto.decrypt(ByteArray(24)) // 8 sequence + 16 tag minimum
    }

    @Test
    fun `hasSessionKey returns false before derivation`() {
        val crypto = SessionCrypto()
        assertFalse(crypto.hasSessionKey())
    }

    @Test
    fun `encrypt-decrypt with empty plaintext`() {
        val alice = SessionCrypto()
        val bob = SessionCrypto()
        alice.deriveSessionKey(bob.publicKeyBase64, tokenA)
        bob.deriveSessionKey(alice.publicKeyBase64, tokenA)

        val decrypted = bob.decrypt(alice.encrypt(ByteArray(0)))
        assertEquals(0, decrypted.size)
    }

    @Test
    fun `encrypt-decrypt with large payload`() {
        val alice = SessionCrypto()
        val bob = SessionCrypto()
        alice.deriveSessionKey(bob.publicKeyBase64, tokenA)
        bob.deriveSessionKey(alice.publicKeyBase64, tokenA)

        val plaintext = ByteArray(1_000_000) { (it % 256).toByte() }
        val decrypted = bob.decrypt(alice.encrypt(plaintext))
        assertArrayEquals(plaintext, decrypted)
    }

    @Test
    fun `aad is authenticated`() {
        val alice = SessionCrypto()
        val bob = SessionCrypto()
        alice.deriveSessionKey(bob.publicKeyBase64, tokenA)
        bob.deriveSessionKey(alice.publicKeyBase64, tokenA)

        val record = alice.encrypt("payload".toByteArray(), "header-v2".toByteArray())
        assertArrayEquals("payload".toByteArray(), bob.decrypt(record, "header-v2".toByteArray()))
        try {
            bob.decrypt(record, "header-v3".toByteArray())
            fail("AAD mismatch must be rejected")
        } catch (e: Exception) {
            // Expected: AEADBadTagException
        }
    }

    @Test
    fun `proof roundtrip and rejection`() {
        val proof = SessionCrypto.proof(tokenA, "provider-v2", "device-1", "PUBKEY")
        assertEquals(64, proof.length)
        SessionCrypto.verifyProof(tokenA, proof, "provider-v2", "device-1", "PUBKEY")
        try {
            SessionCrypto.verifyProof(tokenB, proof, "provider-v2", "device-1", "PUBKEY")
            fail("Wrong token must fail proof")
        } catch (e: IllegalArgumentException) {
            // Expected
        }
        try {
            SessionCrypto.verifyProof(tokenA, proof, "consumer-v2", "device-1", "PUBKEY")
            fail("Wrong transcript must fail proof")
        } catch (e: IllegalArgumentException) {
            // Expected
        }
    }
}

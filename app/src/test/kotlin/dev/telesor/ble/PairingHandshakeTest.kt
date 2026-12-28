package dev.telesor.ble

import org.junit.Assert.*
import org.junit.Test

class PairingHandshakeTest {

    private val token = "ab".repeat(32)
    private val wrongToken = "cd".repeat(32)
    private val provider = PairingHandshake.Identity("11111111-1111-1111-1111-111111111111", providerKey())
    private val consumer = PairingHandshake.Identity("22222222-2222-2222-2222-222222222222", providerKey())

    private fun providerKey(): String {
        val gen = java.security.KeyPairGenerator.getInstance("EC")
        gen.initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
        return java.util.Base64.getEncoder().encodeToString(gen.generateKeyPair().public.encoded)
    }

    @Test
    fun `offer roundtrip`() {
        val offer = PairingHandshake.offer(token, provider)
        val verified = PairingHandshake.verifyOffer(token, offer)
        assertEquals(provider.id, verified.id)
        assertEquals(provider.publicKey, verified.publicKey)
    }

    @Test
    fun `offer rejected with wrong token`() {
        val offer = PairingHandshake.offer(token, provider)
        try {
            PairingHandshake.verifyOffer(wrongToken, offer)
            fail("Offer must fail under a different token")
        } catch (e: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun `offer rejected when tampered`() {
        val offer = PairingHandshake.offer(token, provider)
        val parts = offer.split('|').toMutableList()
        parts[1] = parts[1].dropLast(2) + "xx" // tamper pubkey
        try {
            PairingHandshake.verifyOffer(token, parts.joinToString("|"))
            fail("Tampered offer must fail")
        } catch (e: Exception) {
            // Expected
        }
    }

    @Test
    fun `answer roundtrip binds both identities`() {
        val answer = PairingHandshake.answer(token, provider, consumer)
        val verified = PairingHandshake.verifyAnswer(token, provider, answer)
        assertEquals(consumer.id, verified.id)
        assertEquals(consumer.publicKey, verified.publicKey)
    }

    @Test
    fun `answer rejected when provider identity is substituted`() {
        val answer = PairingHandshake.answer(token, provider, consumer)
        val impostor = PairingHandshake.Identity(provider.id, providerKey())
        try {
            PairingHandshake.verifyAnswer(token, impostor, answer)
            fail("Answer must be bound to the provider identity")
        } catch (e: Exception) {
            // Expected
        }
    }

    @Test
    fun `answer rejected with wrong token`() {
        val answer = PairingHandshake.answer(token, provider, consumer)
        try {
            PairingHandshake.verifyAnswer(wrongToken, provider, answer)
            fail("Answer must fail under a different token")
        } catch (e: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun `answer with provider id as consumer rejected`() {
        val answer = PairingHandshake.answer(token, provider, provider)
        try {
            PairingHandshake.verifyAnswer(token, provider, answer)
            fail("Consumer must not claim the provider identity")
        } catch (e: Exception) {
            // Expected
        }
    }

    @Test
    fun `oversized payload rejected`() {
        val junk = "x".repeat(600)
        try {
            PairingHandshake.verifyOffer(token, junk)
            fail("Oversized payload must be rejected")
        } catch (e: Exception) {
            // Expected
        }
    }
}

class PairingChunksTest {

    private fun payload(size: Int): ByteArray = ByteArray(size) { (it % 251).toByte() }

    @Test
    fun `split and append roundtrip at minimum MTU`() {
        val data = payload(200)
        val fragments = PairingChunks.split(data, 23)
        assertTrue("Minimum MTU must produce multiple fragments", fragments.size > 1)
        val assembler = PairingChunks()
        var assembled: ByteArray? = null
        for (fragment in fragments) {
            val result = assembler.append(fragment)
            if (result != null) assembled = result
        }
        assertArrayEquals(data, assembled)
    }

    @Test
    fun `split and append roundtrip at maximum MTU`() {
        val data = payload(300)
        val fragments = PairingChunks.split(data, 517)
        assertEquals(1, fragments.size)
        val assembled = PairingChunks().append(fragments[0])
        assertArrayEquals(data, assembled)
    }

    @Test
    fun `out-of-order fragment rejected`() {
        val fragments = PairingChunks.split(payload(100), 23)
        val assembler = PairingChunks()
        assembler.append(fragments[0])
        try {
            assembler.append(fragments[2])
            fail("Out-of-order fragment must be rejected")
        } catch (e: Exception) {
            // Expected
        }
    }

    @Test
    fun `duplicate fragment rejected`() {
        val fragments = PairingChunks.split(payload(100), 23)
        val assembler = PairingChunks()
        assembler.append(fragments[0])
        try {
            assembler.append(fragments[0])
            fail("Duplicate fragment must be rejected")
        } catch (e: Exception) {
            // Expected
        }
    }

    @Test
    fun `oversized total rejected`() {
        try {
            PairingChunks.split(ByteArray(600), 517)
            fail("Payload above bound must be rejected")
        } catch (e: Exception) {
            // Expected
        }
    }

    @Test
    fun `clear resets assembler`() {
        val fragments = PairingChunks.split(payload(100), 23)
        val assembler = PairingChunks()
        assembler.append(fragments[0])
        assembler.clear()
        // After clear, the first fragment is accepted again (fresh message).
        val first = assembler.append(fragments[0])
        assertNull("Partial assembly must not complete", first)
    }
}

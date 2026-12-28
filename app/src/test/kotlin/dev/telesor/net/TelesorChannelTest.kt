package dev.telesor.net

import dev.telesor.crypto.SessionCrypto
import dev.telesor.data.DeviceCapabilities
import dev.telesor.data.TelesorPacket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * Regression tests for the v2 transport over real loopback sockets:
 * authenticated handshake, frame gating, cancellation safety, and hostile input.
 *
 * Background jobs (listeners, readers) run in a detached SupervisorJob scope so
 * a blocked accept()/read() never prevents runBlocking from completing; tests
 * cancel them explicitly and carry a 30s JUnit timeout as a hang guard.
 */
class TelesorChannelTest {

    private val token = "ab".repeat(32)

    /** Two SessionCrypto instances paired out-of-band with the same token. */
    private fun pairedPair(): Pair<SessionCrypto, SessionCrypto> {
        val a = SessionCrypto()
        val b = SessionCrypto()
        a.deriveSessionKey(b.publicKeyBase64, token)
        b.deriveSessionKey(a.publicKeyBase64, token)
        return a to b
    }

    /** Detached scope: failures stay contained, blocked jobs never block the test. */
    private fun bg() = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Starts [channel] listening on a free ephemeral port; returns (port, job). */
    private fun startListener(channel: TelesorChannel): Pair<Int, Job> = runBlocking {
        val bound = CompletableDeferred<Int>()
        val job = bg().launch { channel.listen(port = 0, onListening = { bound.complete(it) }) }
        val port = withTimeout(5_000) { bound.await() }
        port to job
    }

    /** Connects [consumer] and waits until the provider side has attach()ed its socket. */
    private suspend fun connectAndAwaitAttach(consumer: TelesorChannel, port: Int, listenJob: Job) {
        withTimeout(5_000) { consumer.connect("127.0.0.1", port) }
        withTimeout(5_000) { listenJob.join() } // accept() + attach() completed
    }

    /** Runs the nonce exchange concurrently on both ends (it is a blocking handshake). */
    private suspend fun establishBoth(a: TelesorChannel, b: TelesorChannel) = coroutineScope {
        val ja = async(Dispatchers.IO) { a.establishCrypto() }
        val jb = async(Dispatchers.IO) { b.establishCrypto() }
        ja.await()
        jb.await()
    }

    @Test(timeout = 30_000)
    fun `handshake and control packets flow over loopback`() = runBlocking<Unit> {
        val (providerCrypto, consumerCrypto) = pairedPair()
        val provider = TelesorChannel(providerCrypto)
        val (port, listenJob) = startListener(provider)
        val consumer = TelesorChannel(consumerCrypto)
        connectAndAwaitAttach(consumer, port, listenJob)
        establishBoth(provider, consumer)

        withTimeout(5_000) {
            provider.send(
                TelesorPacket.Hello(
                    deviceId = "provider-id",
                    deviceName = "Provider",
                    capabilities = DeviceCapabilities(),
                    role = "PROVIDER",
                ),
            )
            val received = consumer.readPacket()
            assertTrue(received is TelesorPacket.Hello)
            assertEquals("provider-id", (received as TelesorPacket.Hello).deviceId)

            consumer.send(TelesorPacket.Ping(42L))
            val pong = provider.readPacket()
            assertTrue(pong is TelesorPacket.Ping)
            assertEquals(42L, (pong as TelesorPacket.Ping).timestamp)
        }
        provider.close()
        consumer.close()
    }

    @Test(timeout = 30_000)
    fun `frames are gated until reception is enabled`() = runBlocking<Unit> {
        val (providerCrypto, consumerCrypto) = pairedPair()
        val provider = TelesorChannel(providerCrypto)
        val (port, listenJob) = startListener(provider)
        val consumer = TelesorChannel(consumerCrypto)
        connectAndAwaitAttach(consumer, port, listenJob)
        establishBoth(provider, consumer)

        // Consumer readLoop must be running to dispatch frames.
        val reader = bg().launch { consumer.readLoop() }
        // Reception disabled: frames are dropped, channel stays healthy.
        consumer.frameReceptionEnabled = false
        repeat(3) { provider.sendFrame(ByteArray(16) { it.toByte() }) }
        delay(300)
        assertTrue("Frame must be dropped while reception is disabled", consumer.incomingFrames.isEmpty)

        // Enabled: the next frame is delivered.
        consumer.frameReceptionEnabled = true
        provider.sendFrame(ByteArray(16) { (it + 1).toByte() })
        val frame = withTimeout(5_000) { consumer.incomingFrames.receive() }
        assertEquals(16, frame.size)
        assertEquals(1, frame[0].toInt())

        reader.cancelAndJoin()
        provider.close()
        consumer.close()
    }

    @Test(timeout = 30_000)
    fun `mismatched pairing keys fail the first read`() = runBlocking<Unit> {
        val (providerCrypto, _) = pairedPair()
        val rogue = SessionCrypto().apply {
            deriveSessionKey(providerCrypto.publicKeyBase64, "cd".repeat(32))
        }
        val provider = TelesorChannel(providerCrypto)
        val (port, listenJob) = startListener(provider)
        val consumer = TelesorChannel(rogue)
        connectAndAwaitAttach(consumer, port, listenJob)
        establishBoth(provider, consumer)

        provider.send(TelesorPacket.Ping(1L))
        try {
            withTimeout(5_000) { consumer.readPacket() }
            fail("Rogue peer must not be able to read provider traffic")
        } catch (_: Exception) {
            // Decrypt failure or closed channel — both are acceptable rejections.
        }
        provider.close()
        consumer.close()
    }

    @Test(timeout = 30_000)
    fun `close unblocks a reader blocked on an idle peer`() = runBlocking<Unit> {
        val (providerCrypto, consumerCrypto) = pairedPair()
        val provider = TelesorChannel(providerCrypto)
        val (port, listenJob) = startListener(provider)
        val consumer = TelesorChannel(consumerCrypto)
        connectAndAwaitAttach(consumer, port, listenJob)
        establishBoth(provider, consumer)

        val reader = bg().launch { consumer.readLoop() }
        delay(200) // reader is now blocked in readRecord (soTimeout is 5s)
        consumer.close() // local teardown must not hang on the blocked read
        withTimeout(5_000) { reader.join() }
        provider.close()
    }

    @Test(timeout = 30_000)
    fun `close cancels a pending accept and frees the port`() = runBlocking<Unit> {
        val (crypto, _) = pairedPair()
        val ch = TelesorChannel(crypto)
        val bound = CompletableDeferred<Int>()
        val listenJob = bg().launch { ch.listen(port = 0, onListening = { bound.complete(it) }) }
        val port = withTimeout(5_000) { bound.await() }

        ch.close() // must cancel the blocked accept()
        withTimeout(5_000) { listenJob.join() }
        assertTrue(listenJob.isCompleted)

        // The port must be reusable: a fresh bind succeeds (no accept needed to verify).
        val probe = ServerSocket()
        probe.reuseAddress = true
        probe.bind(InetSocketAddress(port))
        assertEquals(port, probe.localPort)
        probe.close()
    }

    @Test(timeout = 30_000)
    fun `cancelling the listen job closes the listener socket`() = runBlocking<Unit> {
        val (crypto, _) = pairedPair()
        val ch = TelesorChannel(crypto)
        val bound = CompletableDeferred<Int>()
        val listenJob = bg().launch { ch.listen(port = 0, onListening = { bound.complete(it) }) }
        val port = withTimeout(5_000) { bound.await() }

        listenJob.cancelAndJoin() // job cancellation must not leak the ServerSocket

        // The port must be reusable: a fresh bind succeeds.
        val probe = ServerSocket()
        probe.reuseAddress = true
        probe.bind(InetSocketAddress(port))
        assertEquals(port, probe.localPort)
        probe.close()
    }

    @Test(timeout = 30_000)
    fun `oversized record length is rejected without allocation`() = runBlocking<Unit> {
        val (providerCrypto, _) = pairedPair()
        val provider = TelesorChannel(providerCrypto)
        val (port, listenJob) = startListener(provider)

        // Hostile raw client: completes the nonce exchange, then sends a bogus length.
        val raw = Socket("127.0.0.1", port)
        val out = DataOutputStream(raw.getOutputStream().buffered())
        out.writeInt(0x544c5332) // MAGIC
        out.write(ByteArray(32) { 7 }) // nonce
        out.flush()
        withTimeout(5_000) { listenJob.join() } // accept() + attach() completed
        withTimeout(5_000) { provider.establishCrypto() } // raw client's nonce already buffered

        out.writeByte(2) // CONTROL_TAG
        out.writeInt(Int.MAX_VALUE) // invalid record size
        out.flush()

        try {
            withTimeout(5_000) { provider.readPacket() }
            fail("Oversized record length must be rejected")
        } catch (_: Exception) {
            // IllegalArgumentException from the bounds check, or closed channel.
        }
        raw.close()
        provider.close()
    }

    @Test(timeout = 30_000)
    fun `silent unauthenticated client times out and a fresh provider accepts the next client`() = runBlocking<Unit> {
        val (providerCrypto, consumerCrypto) = pairedPair()

        // Listener first, then the silent client connects and sends nothing at all.
        val provider = TelesorChannel(providerCrypto)
        val bound = CompletableDeferred<Int>()
        val listenJob = bg().launch { provider.listen(port = 0, onListening = { bound.complete(it) }) }
        val port = withTimeout(5_000) { bound.await() }
        val silent = Socket("127.0.0.1", port)
        withTimeout(5_000) { listenJob.join() } // accept() + attach() completed
        assertTrue(provider.isConnected)

        try {
            withTimeout(10_000) { provider.establishCrypto() }
            fail("Silent client must hit the 5s handshake soTimeout")
        } catch (expected: SocketTimeoutException) {
            // Desired outcome: the unauthenticated peer is dropped by deadline.
        }
        provider.close()
        silent.close()

        // A fresh provider must be able to accept a legitimate client afterwards.
        val provider2 = TelesorChannel(providerCrypto)
        val (port2, listenJob2) = startListener(provider2)
        val consumer = TelesorChannel(consumerCrypto)
        connectAndAwaitAttach(consumer, port2, listenJob2)
        establishBoth(provider2, consumer)
        provider2.send(TelesorPacket.Ping(9L))
        val received = withTimeout(5_000) { consumer.readPacket() }
        assertTrue(received is TelesorPacket.Ping)
        provider2.close()
        consumer.close()
    }

    @Test(timeout = 30_000)
    fun `concurrent bidirectional sends all arrive in order per direction`() = runBlocking<Unit> {
        val (providerCrypto, consumerCrypto) = pairedPair()
        val provider = TelesorChannel(providerCrypto)
        val (port, listenJob) = startListener(provider)
        val consumer = TelesorChannel(consumerCrypto)
        connectAndAwaitAttach(consumer, port, listenJob)
        establishBoth(provider, consumer)

        val providerReader = bg().launch { provider.readLoop() }
        val consumerReader = bg().launch { consumer.readLoop() }

        val n = 20
        val sendUp = launch(Dispatchers.IO) {
            repeat(n) { i -> consumer.send(TelesorPacket.Ping(i.toLong())) }
        }
        val sendDown = launch(Dispatchers.IO) {
            repeat(n) { i -> provider.send(TelesorPacket.Ping((i + 1000).toLong())) }
        }
        sendUp.join()
        sendDown.join()

        var upReceived = 0
        var downReceived = 0
        val deadline = System.currentTimeMillis() + 10_000
        while ((upReceived < n || downReceived < n) && System.currentTimeMillis() < deadline) {
            if (downReceived < n) {
                // Consumer receives what the provider sent (timestamps 1000+i).
                val p = withTimeout(1_000) { consumer.incomingPackets.receive() }
                assertTrue(p is TelesorPacket.Ping)
                assertEquals(1000 + downReceived.toLong(), (p as TelesorPacket.Ping).timestamp)
                downReceived++
            }
            if (upReceived < n) {
                // Provider receives what the consumer sent (timestamps 0..n-1).
                val p = withTimeout(1_000) { provider.incomingPackets.receive() }
                assertTrue(p is TelesorPacket.Ping)
                assertEquals(upReceived.toLong(), (p as TelesorPacket.Ping).timestamp)
                upReceived++
            }
        }
        assertEquals(n, upReceived)
        assertEquals(n, downReceived)

        providerReader.cancelAndJoin()
        consumerReader.cancelAndJoin()
        provider.close()
        consumer.close()
    }

    @Test(timeout = 30_000)
    fun `connect to a closed port fails within the deadline`() = runBlocking<Unit> {
        val (crypto, _) = pairedPair()
        val ch = TelesorChannel(crypto)
        // Find a port with no listener by binding then closing.
        val probe = ServerSocket(0)
        val deadPort = probe.localPort
        probe.close()
        try {
            withTimeout(8_000) { ch.connect("127.0.0.1", deadPort) }
            fail("Connect to a dead port must fail")
        } catch (_: Exception) {
            // ConnectException or channel-closed — both fine.
        }
        ch.close()
    }
}

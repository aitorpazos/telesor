package dev.telesor.net

import dev.telesor.crypto.SessionCrypto
import dev.telesor.data.TelesorPacket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Single-use, cancellation-safe socket. Protocol v2 has fresh keys per TCP connection.
 * Control/video records are bounded and reliable: congestion fails the connection explicitly.
 */
class TelesorChannel(
    private val pairingCrypto: SessionCrypto,
    private val json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true },
) {
    private val resourceLock = Any()
    private val writeLock = Any()
    private var socket: Socket? = null
    private var listener: ServerSocket? = null
    @Volatile private var closed = false
    private var input: DataInputStream? = null
    private var output: DataOutputStream? = null
    private var crypto: SessionCrypto? = null
    val incomingPackets = Channel<TelesorPacket>(32)
    val incomingFrames = Channel<ByteArray>(16)
    @Volatile var frameReceptionEnabled = false

    suspend fun listen(port: Int = 0, onListening: (Int) -> Unit = {}): Int = blocking {
        val server = synchronized(resourceLock) {
            check(!closed)
            ServerSocket().also { listener = it }
        }
        try {
            server.reuseAddress = true
            server.bind(InetSocketAddress(port))
            onListening(server.localPort)
            val bound = server.localPort
            attach(server.accept())
            bound
        } finally {
            server.close()
            synchronized(resourceLock) { if (listener === server) listener = null }
        }
    }

    suspend fun connect(host: String, port: Int) = blocking {
        require(port in 1..65535)
        val client = synchronized(resourceLock) {
            check(!closed)
            Socket().also { socket = it }
        }
        try {
            client.connect(InetSocketAddress(host, port), 5_000)
            attach(client)
        } catch (e: Exception) { client.close(); throw e }
    }

    private fun attach(client: Socket) = synchronized(resourceLock) {
        if (closed) { client.close(); error("Channel closed") }
        socket = client
        client.tcpNoDelay = true
        client.soTimeout = 5_000
        input = DataInputStream(client.getInputStream().buffered(65536))
        output = DataOutputStream(client.getOutputStream().buffered(65536))
    }

    /** Nonces need not be secret; subsequent encrypted Hello mutually confirms the fresh keys. */
    suspend fun establishCrypto() = blocking {
        val local = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val out = checkNotNull(output)
        synchronized(writeLock) { out.writeInt(MAGIC); out.write(local); out.flush() }
        val inp = checkNotNull(input)
        require(inp.readInt() == MAGIC) { "Incompatible transport; upgrade both devices" }
        val remote = ByteArray(32).also { inp.readFully(it) }
        crypto = pairingCrypto.forTransport(local, remote)
    }

    suspend fun readPacket(): TelesorPacket = blocking {
        val (tag, data) = readRecord()
        require(tag == CONTROL_TAG) { "Expected authenticated Hello" }
        json.decodeFromString<TelesorPacket>(data.toString(Charsets.UTF_8))
    }

    fun handshakeComplete() { socket?.soTimeout = 20_000 }

    suspend fun readLoop() {
        try {
            while (!closed) {
                val (tag, data) = blocking { readRecord() }
                withTimeout(3_000) {
                    if (tag == CONTROL_TAG) incomingPackets.send(json.decodeFromString<TelesorPacket>(data.toString(Charsets.UTF_8)))
                    else if (frameReceptionEnabled) incomingFrames.send(data)
                }
            }
        } finally { close() }
    }

    private fun header(tag: Int, size: Int): ByteArray = ByteBuffer.allocate(9).putInt(MAGIC).put(tag.toByte()).putInt(size).array()
    private fun readRecord(): Pair<Int, ByteArray> {
        val inp = checkNotNull(input)
        val tag = inp.readUnsignedByte()
        val length = inp.readInt()
        require(tag == FRAME_TAG || tag == CONTROL_TAG) { "Invalid record type" }
        require(length in SessionCrypto.RECORD_OVERHEAD..MAX_MESSAGE_SIZE) { "Invalid record size" }
        val encrypted = ByteArray(length).also { inp.readFully(it) }
        return tag to checkNotNull(crypto).decrypt(encrypted, header(tag, length))
    }

    suspend fun send(packet: TelesorPacket) = sendRecord(CONTROL_TAG, json.encodeToString(packet).toByteArray())
    suspend fun sendFrame(data: ByteArray) = sendRecord(FRAME_TAG, data)
    private suspend fun sendRecord(tag: Int, data: ByteArray) = blocking {
        require(data.size <= MAX_MESSAGE_SIZE - SessionCrypto.RECORD_OVERHEAD)
        // Sequence assignment and write order must be atomic across frame/control senders.
        synchronized(writeLock) {
            val out = checkNotNull(output)
            val aad = header(tag, data.size + SessionCrypto.RECORD_OVERHEAD)
            val encrypted = checkNotNull(crypto).encrypt(data, aad)
            val deadline = watchdog.schedule({ close() }, 10, TimeUnit.SECONDS)
            try {
                out.writeByte(tag); out.writeInt(encrypted.size); out.write(encrypted); out.flush()
            } finally { deadline.cancel(false) }
        }
    }

    private suspend fun <T> blocking(block: () -> T): T = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { close() }
            try {
                val result = block()
                if (continuation.isActive) continuation.resume(result)
            } catch (e: Exception) {
                close()
                if (continuation.isActive) continuation.resumeWithException(e)
            }
        }
    }

    fun close() = synchronized(resourceLock) {
        closed = true
        runCatching { listener?.close() }; listener = null
        runCatching { socket?.close() }; socket = null
        incomingPackets.close(); incomingFrames.close()
    }
    val isConnected: Boolean get() = !closed && socket?.isConnected == true

    companion object {
        private const val MAGIC = 0x544c5332 // TLS2
        private const val MAX_MESSAGE_SIZE = 4 * 1024 * 1024
        private const val FRAME_TAG = 1
        private const val CONTROL_TAG = 2
        private val watchdog = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "telesor-write-deadline").apply { isDaemon = true }
        }
    }
}

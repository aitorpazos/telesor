package dev.telesor.ble

import dev.telesor.crypto.SessionCrypto
import java.nio.ByteBuffer
import java.util.UUID

/** Domain-separated, length-delimited proofs with a high-entropy OOB token. */
object PairingHandshake {
    data class Identity(val id: String, val publicKey: String)
    fun offer(token: String, provider: Identity): String = "${provider.id}|${provider.publicKey}|" +
        SessionCrypto.proof(token, "provider-v2", provider.id, provider.publicKey)
    fun verifyOffer(token: String, value: String): Identity {
        val p = parse(value)
        SessionCrypto.verifyProof(token, p[2], "provider-v2", p[0], p[1])
        return Identity(p[0], p[1])
    }
    fun answer(token: String, provider: Identity, consumer: Identity): String = "${consumer.id}|${consumer.publicKey}|" +
        SessionCrypto.proof(token, "consumer-v2", provider.id, provider.publicKey, consumer.id, consumer.publicKey)
    fun verifyAnswer(token: String, provider: Identity, value: String): Identity {
        val p = parse(value)
        require(p[0] != provider.id)
        SessionCrypto.verifyProof(token, p[2], "consumer-v2", provider.id, provider.publicKey, p[0], p[1])
        return Identity(p[0], p[1])
    }
    private fun parse(value: String): List<String> {
        require(value.length <= 512)
        val p = value.split('|')
        require(p.size == 3 && p[1].length in 100..180)
        UUID.fromString(p[0])
        return p
    }
}

/** Explicit application fragmentation; never assumes Android read callbacks are ATT chunks. */
class PairingChunks {
    private var total = 0
    private var buffer = byteArrayOf()
    fun append(fragment: ByteArray): ByteArray? {
        require(fragment.size > 4)
        val header = ByteBuffer.wrap(fragment)
        val offset = header.short.toInt() and 0xffff
        val size = header.short.toInt() and 0xffff
        require(size in 1..512 && offset == buffer.size && (total == 0 || total == size))
        total = size
        require(buffer.size + fragment.size - 4 <= size)
        buffer += fragment.copyOfRange(4, fragment.size)
        return if (buffer.size == size) buffer.also { clear() } else null
    }
    fun clear() { buffer = byteArrayOf(); total = 0 }
    companion object {
        fun split(data: ByteArray, mtu: Int): List<ByteArray> {
            require(data.size in 1..512 && mtu in 23..517)
            val chunkSize = mtu - 7
            return data.toList().chunked(chunkSize).mapIndexed { index, chunk ->
                ByteBuffer.allocate(4).putShort((index * chunkSize).toShort()).putShort(data.size.toShort()).array() + chunk.toByteArray()
            }
        }
    }
}

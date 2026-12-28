package dev.telesor.nfc

import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "RelayHostApdu"

/**
 * NFC Host Card Emulation service that relays APDU commands
 * from an external NFC reader (touching the consumer device)
 * to the remote provider device over the encrypted channel.
 *
 * Flow:
 *   External NFC reader → touches consumer device
 *   → Android routes APDU to this service (via AID matching)
 *   → We send NfcApduCommand over TelesorChannel to provider
 *   → Provider calls IsoDep.transceive() on the physical tag
 *   → Provider sends NfcApduResponse back
 *   → We return the response to the external NFC reader
 *
 * Concurrency contract:
 * - [processCommandApdu] returns null immediately and answers asynchronously
 *   via [sendResponseApdu], so the binder thread stays responsive.
 * - Every request has a unique ID; responses are matched by ID only. A late
 *   response from a previous tag session finds no pending entry and is dropped,
 *   so it can never cross into a new session.
 * - [onDeactivated] and [onDestroy] cancel all pending waits unconditionally
 *   (no Activity reference needed).
 * - Raw APDU bytes are never logged.
 */
class RelayHostApduService : HostApduService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun processCommandApdu(commandApdu: ByteArray, extras: Bundle?): ByteArray? {
        val relay = activeRelay
        if (relay == null) {
            Log.w(TAG, "No active relay — returning error SW")
            return SW_CONDITIONS_NOT_SATISFIED
        }

        val requestId = nextRequestId.getAndIncrement()
        val command = commandApdu.copyOf()

        scope.launch {
            val response: ByteArray? = try {
                withTimeoutOrNull(RELAY_TIMEOUT_MS) { relay.relayApdu(command, requestId) }
            } catch (e: Exception) {
                Log.w(TAG, "APDU relay failed for request $requestId", e)
                null
            }
            // A response that arrives after deactivation belongs to a dead session;
            // sending it is harmless but we skip it to keep sessions clean.
            when {
                response != null && activeRelay === relay ->
                    runCatching { sendResponseApdu(response) }
                        .onFailure { Log.w(TAG, "sendResponseApdu failed", it) }
                response == null -> runCatching { sendResponseApdu(SW_TIMEOUT) }
            }
        }

        return null // asynchronous: response delivered via sendResponseApdu
    }

    override fun onDeactivated(reason: Int) {
        val reasonStr = when (reason) {
            DEACTIVATION_LINK_LOSS -> "LINK_LOSS"
            DEACTIVATION_DESELECTED -> "DESELECTED"
            else -> "UNKNOWN($reason)"
        }
        Log.d(TAG, "Deactivated: $reasonStr")
        // Session-scoped cancellation: nothing pending survives into the next session.
        activeRelay?.onDeactivated()
    }

    override fun onDestroy() {
        scope.cancel()
        RelayHostApduService.activeRelay = null
        super.onDestroy()
    }

    companion object {
        private const val RELAY_TIMEOUT_MS = 5000L
        private val nextRequestId = AtomicLong(1)

        /** Reference to the active channel relay. Set by NfcSessionManager. */
        @Volatile
        var activeRelay: ApduRelay? = null

        // Standard SW (Status Word) error codes
        private val SW_CONDITIONS_NOT_SATISFIED = byteArrayOf(0x69.toByte(), 0x85.toByte())
        private val SW_TIMEOUT = byteArrayOf(0x6F.toByte(), 0x01.toByte())
    }
}

/**
 * Interface for relaying APDU commands over the network channel.
 *
 * Implemented by [NfcSessionManager] which sends commands to the
 * provider and waits for responses.
 */
interface ApduRelay {
    /**
     * Send an APDU command to the remote provider and wait for the response.
     *
     * @param command Raw APDU command bytes
     * @param requestId Correlation ID for matching request/response
     * @return Raw APDU response bytes from the remote tag
     */
    suspend fun relayApdu(command: ByteArray, requestId: Long): ByteArray

    /** Called when the HCE session is deactivated (link loss or deselect). */
    fun onDeactivated()
}

/**
 * Thread-safe store for pending APDU responses.
 *
 * Entries are keyed by unique request IDs and removed on delivery,
 * cancellation, timeout or explicit removal — never left behind.
 */
class PendingApduResponses {
    private val pending = ConcurrentHashMap<Long, kotlinx.coroutines.CompletableDeferred<ByteArray>>()

    /** Create a deferred for the given request ID. */
    fun expect(requestId: Long): kotlinx.coroutines.CompletableDeferred<ByteArray> {
        val deferred = kotlinx.coroutines.CompletableDeferred<ByteArray>()
        pending[requestId] = deferred
        return deferred
    }

    /** Deliver a response for the given request ID. */
    fun deliver(requestId: Long, response: ByteArray): Boolean {
        val deferred = pending.remove(requestId)
        return if (deferred != null) {
            deferred.complete(response)
            true
        } else {
            Log.w(TAG, "No pending request for ID $requestId (late or stale response dropped)")
            false
        }
    }

    /** Remove a pending entry without completing it (finally-style cleanup). */
    fun remove(requestId: Long) {
        pending.remove(requestId)
    }

    /** Cancel all pending requests (e.g., on disconnect or tag deactivation). */
    fun cancelAll() {
        pending.values.forEach { it.cancel() }
        pending.clear()
    }
}

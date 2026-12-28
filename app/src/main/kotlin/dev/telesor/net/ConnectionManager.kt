package dev.telesor.net

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.nfc.NfcAdapter
import dev.telesor.crypto.SessionCrypto
import dev.telesor.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Service-owned connection. All public methods/callbacks run on Main.
 * A single sequential job owns each session; old generations cannot close new sockets.
 */
class ConnectionManager(private val context: Context, private val preferences: TelesorPreferences) {
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var sessionJob: Job? = null
    private var generation = 0L
    private var _channel: TelesorChannel? = null
    val channel: TelesorChannel? get() = _channel
    var role: DeviceRole? = null
        private set
    var remoteDeviceId: String? = null
        private set
    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState
    private val _latencyMs = MutableStateFlow(-1L)
    val latencyMs: StateFlow<Long> = _latencyMs
    val remoteCapabilities = MutableStateFlow(DeviceCapabilities())
    val error = MutableStateFlow<String?>(null)
    var onPacketReceived: ((TelesorPacket) -> Unit)? = null
    var onConnected: ((TelesorChannel, DeviceRole) -> Unit)? = null
    var onDisconnected: (() -> Unit)? = null

    fun startAsProvider(crypto: SessionCrypto, port: Int, peerId: String) =
        start(crypto, DeviceRole.PROVIDER, null, port, peerId)
    fun startAsConsumer(crypto: SessionCrypto, host: String, port: Int, peerId: String) =
        start(crypto, DeviceRole.CONSUMER, host, port, peerId)

    private fun start(crypto: SessionCrypto, newRole: DeviceRole, host: String?, port: Int, peerId: String) {
        require(peerId.isNotBlank() && crypto.hasSessionKey())
        disconnect()
        role = newRole
        remoteDeviceId = peerId
        error.value = null
        val epoch = generation
        sessionJob = scope.launch {
            var failures = 0
            while (isActive && generation == epoch) {
                _connectionState.value = ConnectionState.UPGRADING_TO_WIFI
                val ch = TelesorChannel(crypto)
                _channel = ch // reachable by teardown BEFORE accept/connect blocks
                try {
                    if (newRole == DeviceRole.PROVIDER) ch.listen(port) else ch.connect(checkNotNull(host), port)
                    val hello = withTimeout(5_000) {
                        ch.establishCrypto()
                        ch.send(TelesorPacket.Hello(preferences.getDeviceId(), android.os.Build.MODEL,
                            detectCapabilities(context), role = newRole.name))
                        val packet = ch.readPacket()
                        require(packet is TelesorPacket.Hello) { "Missing Hello" }
                        require(packet.protocolVersion == PROTOCOL_VERSION && packet.deviceId == peerId &&
                            packet.role != newRole.name && packet.role in DeviceRole.entries.map { it.name }) {
                            "Peer identity, role or protocol mismatch"
                        }
                        packet
                    }
                    ensureActive()
                    ch.handshakeComplete()
                    remoteCapabilities.value = hello.capabilities
                    // History only: these ephemeral keys are NOT a durable trust credential.
                    preferences.savePairedDevice(PairedDevice(peerId, hello.deviceName.take(128), "", System.currentTimeMillis()))
                    preferences.setRole(newRole)
                    onConnected?.invoke(ch, newRole)
                    _connectionState.value = ConnectionState.CONNECTED
                    failures = 0
                    error.value = null
                    runConnected(ch)
                    error("Connection ended")
                } catch (e: CancellationException) { throw e
                } catch (e: Exception) {
                    error.value = e.message ?: "Connection failed"
                    failures++
                } finally {
                    ch.close()
                    if (_channel === ch && generation == epoch) {
                        _channel = null
                        onDisconnected?.invoke()
                        _latencyMs.value = -1
                    }
                }
                if (newRole == DeviceRole.CONSUMER && failures >= 10) {
                    _connectionState.value = ConnectionState.ERROR
                    break
                }
                delay((500L shl failures.coerceAtMost(5)).coerceAtMost(15_000))
            }
        }
    }

    private suspend fun runConnected(ch: TelesorChannel) = coroutineScope {
        var pending: CompletableDeferred<Unit>? = null
        var timestamp = 0L
        launch { ch.readLoop() }
        launch {
            while (isActive) {
                delay(5_000)
                val pong = CompletableDeferred<Unit>()
                pending = pong
                timestamp = System.nanoTime() / 1_000_000
                withTimeout(15_000) {
                    ch.send(TelesorPacket.Ping(timestamp))
                    pong.await()
                }
            }
        }
        for (packet in ch.incomingPackets) {
            when (packet) {
                is TelesorPacket.Ping -> ch.send(TelesorPacket.Pong(packet.timestamp))
                is TelesorPacket.Pong -> if (packet.echoTimestamp == timestamp && pending?.isCompleted == false) {
                    _latencyMs.value = (System.nanoTime() / 1_000_000 - timestamp).coerceAtLeast(0)
                    pending?.complete(Unit)
                }
                TelesorPacket.Bye -> { disconnect(); return@coroutineScope }
                is TelesorPacket.Hello -> error("Duplicate Hello")
                else -> onPacketReceived?.invoke(packet)
            }
        }
        throw java.io.EOFException("Peer disconnected")
    }

    /** Immediate closure also interrupts any pending accept/read/write. New starts reset recovery. */
    fun disconnect() {
        generation++
        _channel?.close(); _channel = null
        sessionJob?.cancel(); sessionJob = null
        onDisconnected?.invoke()
        _connectionState.value = ConnectionState.DISCONNECTED
        _latencyMs.value = -1
        remoteCapabilities.value = DeviceCapabilities()
        remoteDeviceId = null
    }
    fun destroy() { disconnect(); scope.cancel() }

    companion object {
        fun detectCapabilities(context: Context): DeviceCapabilities {
            val facings = runCatching {
                val cm = context.getSystemService(CameraManager::class.java)
                cm.cameraIdList.map { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) }
            }.getOrDefault(emptyList())
            val nfc = NfcAdapter.getDefaultAdapter(context)?.isEnabled == true
            return DeviceCapabilities(facings.isNotEmpty(),
                facings.contains(CameraCharacteristics.LENS_FACING_FRONT),
                facings.contains(CameraCharacteristics.LENS_FACING_BACK), nfc,
                hasHce = nfc && context.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC_HOST_CARD_EMULATION))
        }
    }
}

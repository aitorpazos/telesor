package dev.telesor.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothGatt
import android.content.Context
import android.util.Log
import dev.telesor.crypto.SessionCrypto

private const val TAG = "BlePairing"

/**
 * Result of a successful BLE pairing handshake.
 */
data class PairingResult(
    val remoteDeviceId: String,
    val remotePublicKey: String,
    val wifiHost: String,
    val wifiPort: Int,
)

/**
 * GATT server that handles the authenticated pairing handshake (protocol v2).
 *
 * The 256-bit pairing token is transferred out of band (shown on the provider
 * screen, entered on the consumer) and NEVER travels over BLE.
 *
 * The provider side:
 * 1. Starts GATT server with pairing characteristics
 * 2. Consumer reads CHAR_IDENTITY (plain device id) and CHAR_PUBKEY, which
 *    returns the provider's authenticated offer `id|pubkey|proof(token)`
 * 3. Consumer writes its authenticated answer `id|pubkey|proof(token, provider…)`
 *    to CHAR_PAIRING (fragmented with [PairingChunks] when needed)
 * 4. Provider verifies the proof against its own identity — an active attacker
 *    without the token cannot produce it — and derives the session key from
 *    ECDH(consumer pubkey) + token
 * 5. Provider writes WiFi connection info to CHAR_WIFI_INFO
 * 6. Mutual key confirmation happens later via the encrypted TCP Hello
 *
 * GATT robustness: prepared (long) writes are validated for offset/overlap and
 * bounded size, per-device state is used, failed attempts are limited, and the
 * pairing window expires. GATT_SUCCESS is only acknowledged after validation.
 */
class BlePairingServer(
    private val context: Context,
    private val sessionCrypto: SessionCrypto,
    private val oobToken: String,
    private val deviceId: String,
    private val wifiHost: String,
    private val wifiPort: Int,
    private val onPairingComplete: (PairingResult) -> Unit,
    private val onPairingFailed: (String) -> Unit,
) {
    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager

    private var gattServer: BluetoothGattServer? = null
    private var completed = false
    private var failed = false
    private var failedAttempts = 0
    private val startedAtMs = System.currentTimeMillis()

    private fun expired(): Boolean = System.currentTimeMillis() - startedAtMs > PAIRING_WINDOW_MS
    private fun lockedOut(): Boolean = failedAttempts >= MAX_ATTEMPTS

    @SuppressLint("MissingPermission")
    fun start() {
        val server = bluetoothManager.openGattServer(context, gattCallback) ?: run {
            onPairingFailed("Cannot open GATT server")
            return
        }
        gattServer = server

        val service = BluetoothGattService(
            BleConstants.SERVICE_UUID,
            BluetoothGattService.SERVICE_TYPE_PRIMARY
        ).apply {
            // Identity: readable, contains deviceId
            addCharacteristic(
                BluetoothGattCharacteristic(
                    BleConstants.CHAR_IDENTITY_UUID,
                    BluetoothGattCharacteristic.PROPERTY_READ,
                    BluetoothGattCharacteristic.PERMISSION_READ,
                )
            )
            // Pairing: writable, consumer sends its authenticated answer
            // Support both regular write and long/prepared writes
            addCharacteristic(
                BluetoothGattCharacteristic(
                    BleConstants.CHAR_PAIRING_UUID,
                    BluetoothGattCharacteristic.PROPERTY_WRITE,
                    BluetoothGattCharacteristic.PERMISSION_WRITE,
                )
            )
            // PubKey: readable, provider's AUTHENTICATED offer (id|pubkey|proof)
            addCharacteristic(
                BluetoothGattCharacteristic(
                    BleConstants.CHAR_PUBKEY_UUID,
                    BluetoothGattCharacteristic.PROPERTY_READ,
                    BluetoothGattCharacteristic.PERMISSION_READ,
                )
            )
            // WiFi info: readable after pairing
            addCharacteristic(
                BluetoothGattCharacteristic(
                    BleConstants.CHAR_WIFI_INFO_UUID,
                    BluetoothGattCharacteristic.PROPERTY_READ,
                    BluetoothGattCharacteristic.PERMISSION_READ,
                )
            )
        }

        server.addService(service)
        Log.i(TAG, "GATT pairing server started")
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        gattServer?.close()
        gattServer = null
    }

    private fun failOnce(message: String) {
        if (failed) return
        failed = true
        onPairingFailed(message)
    }

    @SuppressLint("MissingPermission")
    private val gattCallback = object : BluetoothGattServerCallback() {

        /**
         * Prepared (long) write buffers per device. BLE long writes arrive as
         * multiple onCharacteristicWriteRequest calls with preparedWrite=true,
         * each carrying a chunk at a given offset. Assembled on onExecuteWrite.
         */
        private val preparedWriteBuffer = mutableMapOf<String, ByteArray>()
        private val preparedWriteNextOffset = mutableMapOf<String, Int>()
        private val chunkAssemblers = mutableMapOf<String, PairingChunks>()

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            Log.i(TAG, "Server MTU changed to $mtu")
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic,
        ) {
            val response = when (characteristic.uuid) {
                BleConstants.CHAR_IDENTITY_UUID -> deviceId.toByteArray(Charsets.UTF_8)
                BleConstants.CHAR_PUBKEY_UUID -> runCatching {
                    PairingHandshake.offer(
                        oobToken,
                        PairingHandshake.Identity(deviceId, sessionCrypto.publicKeyBase64),
                    ).toByteArray(Charsets.UTF_8)
                }.getOrElse {
                    Log.e(TAG, "Failed to build offer")
                    null
                }
                BleConstants.CHAR_WIFI_INFO_UUID -> {
                    if (completed) "$wifiHost:$wifiPort".toByteArray(Charsets.UTF_8) else null
                }
                else -> null
            }

            if (response != null) {
                val chunk = if (offset < response.size) {
                    response.copyOfRange(offset, response.size)
                } else {
                    byteArrayOf()
                }
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, chunk)
            } else {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            if (characteristic.uuid != BleConstants.CHAR_PAIRING_UUID || value == null) {
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                }
                return
            }

            if (completed || failed || expired() || lockedOut()) {
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                }
                if (!failed && (expired() || lockedOut())) {
                    failOnce("Pairing window expired or too many attempts")
                }
                return
            }

            if (preparedWrite) {
                // Long write — validate offset contiguity and bounds, buffer the chunk.
                val key = device.address
                val expected = preparedWriteNextOffset[key] ?: 0
                val existing = preparedWriteBuffer[key] ?: byteArrayOf()
                if (offset != expected || offset != existing.size || existing.size + value.size > MAX_PAIRING_PAYLOAD) {
                    Log.w(TAG, "Invalid prepared write chunk (offset=$offset, expected=$expected)")
                    preparedWriteBuffer.remove(key); preparedWriteNextOffset.remove(key)
                    if (responseNeeded) {
                        gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
                    }
                    return
                }
                preparedWriteBuffer[key] = existing + value
                preparedWriteNextOffset[key] = offset + value.size
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                }
            } else {
                // Regular write — application-level fragmentation with a 4-byte
                // header (offset, total). Never assume one write is one message.
                val assembler = chunkAssemblers.getOrPut(device.address) { PairingChunks() }
                val complete = try {
                    assembler.append(value)
                } catch (e: Exception) {
                    Log.w(TAG, "Malformed pairing fragment")
                    chunkAssemblers.remove(device.address)
                    if (responseNeeded) {
                        gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                    }
                    registerFailure(device)
                    return
                }
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                }
                if (complete != null) {
                    chunkAssemblers.remove(device.address)
                    handlePairingPayload(device, complete)
                }
            }
        }

        override fun onExecuteWrite(
            device: BluetoothDevice,
            requestId: Int,
            execute: Boolean,
        ) {
            val key = device.address
            val buffer = preparedWriteBuffer.remove(key)
            preparedWriteNextOffset.remove(key)

            if (execute && buffer != null && buffer.isNotEmpty()) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                handlePairingPayload(device, buffer)
            } else {
                // Cancelled or no data — never acknowledge as success.
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
            }
        }

        private fun registerFailure(device: BluetoothDevice) {
            failedAttempts++
            if (lockedOut()) {
                failOnce("Too many failed pairing attempts")
            }
        }

        private fun handlePairingPayload(
            device: BluetoothDevice,
            value: ByteArray,
        ) {
            if (completed || failed || expired() || lockedOut()) {
                failOnce("Pairing no longer active")
                return
            }
            try {
                require(value.size <= MAX_PAIRING_PAYLOAD) { "Pairing payload too large" }
                val payload = String(value, Charsets.UTF_8)
                // Authenticates the consumer: proof binds token + provider identity + consumer identity.
                val consumer = PairingHandshake.verifyAnswer(
                    oobToken,
                    PairingHandshake.Identity(deviceId, sessionCrypto.publicKeyBase64),
                    payload,
                )
                require(consumer.id != deviceId) { "Consumer claims our own identity" }

                sessionCrypto.deriveSessionKey(consumer.publicKey, oobToken)
                completed = true
                Log.i(TAG, "Pairing authenticated for consumer ${consumer.id.take(8)}…")
                onPairingComplete(
                    PairingResult(
                        remoteDeviceId = consumer.id,
                        remotePublicKey = consumer.publicKey,
                        wifiHost = wifiHost,
                        wifiPort = wifiPort,
                    )
                )
            } catch (e: Exception) {
                Log.w(TAG, "Pairing rejected: ${e.message}")
                registerFailure(device)
                failOnce("Pairing authentication failed")
            }
        }
    }

    companion object {
        /** Answer payload bound: id(≤36) + '|' + pubkey(≤180) + '|' + proof(64). */
        const val MAX_PAIRING_PAYLOAD = 512
        const val PAIRING_WINDOW_MS = 5 * 60_000L
        const val MAX_ATTEMPTS = 5
    }
}

package dev.telesor.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.os.Build
import android.util.Log
import dev.telesor.crypto.SessionCrypto

private const val TAG = "BlePairingClient"

/**
 * Maximum ATT MTU we request. Android caps at 517.
 * The usable payload per GATT write = MTU − 3.
 */
private const val REQUESTED_MTU = 512

/**
 * GATT client used by the **consumer** to complete the authenticated pairing
 * handshake with a provider's [BlePairingServer] (protocol v2).
 *
 * The 256-bit pairing token is transferred out of band and never over BLE.
 *
 * Flow:
 * 1. Connect to the provider's GATT server
 * 2. Request a large MTU
 * 3. Discover services
 * 4. Read provider's identity (device ID)
 * 5. Read provider's AUTHENTICATED offer `id|pubkey|proof(token)` and verify it —
 *    an active attacker without the token cannot impersonate the provider
 * 6. Write our authenticated answer `id|pubkey|proof(token, provider…)` to the
 *    pairing characteristic, fragmented to the negotiated MTU
 * 7. Read WiFi connection info (IP:port) from provider
 * 8. Derive the session key from ECDH(provider pubkey) + token
 * 9. Report success with [PairingResult]; mutual key confirmation happens via
 *    the encrypted TCP Hello
 */
class BlePairingClient(
    private val context: android.content.Context,
    private val sessionCrypto: SessionCrypto,
    private val oobToken: String,
    private val deviceId: String,
    private val onPairingComplete: (PairingResult) -> Unit,
    private val onPairingFailed: (String) -> Unit,
) {
    private var gatt: BluetoothGatt? = null
    private var completed = false
    private var failed = false

    private fun failOnce(message: String) {
        if (failed) return
        failed = true
        onPairingFailed(message)
    }

    @SuppressLint("MissingPermission")
    fun connect(device: BluetoothDevice) {
        Log.i(TAG, "Connecting to ${device.address}")
        gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        gatt?.disconnect()
        gatt?.close()
        gatt = null
    }

    @SuppressLint("MissingPermission")
    private val gattCallback = object : BluetoothGattCallback() {

        private var remoteDeviceId: String? = null
        private var providerIdentity: PairingHandshake.Identity? = null
        private var wifiInfo: String? = null
        private var service: BluetoothGattService? = null
        private var negotiatedMtu: Int = 23 // BLE default

        // Outbound fragment queue for the pairing answer.
        private var writeQueue: List<ByteArray> = emptyList()

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Log.i(TAG, "Connected, requesting MTU $REQUESTED_MTU")
                // Clear GATT cache to avoid stale service data from previous connections
                try {
                    val refresh = g.javaClass.getMethod("refresh")
                    refresh.invoke(g)
                    Log.i(TAG, "GATT cache cleared")
                } catch (e: Exception) {
                    Log.w(TAG, "Could not clear GATT cache: ${e.message}")
                }
                g.requestMtu(REQUESTED_MTU)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.w(TAG, "Disconnected (status=$status)")
                if (!completed) {
                    failOnce("Connection lost during pairing")
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            negotiatedMtu = if (status == BluetoothGatt.GATT_SUCCESS) mtu else 23
            Log.i(TAG, "MTU negotiated: $negotiatedMtu (status=$status)")
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                failOnce("Service discovery failed: $status")
                return
            }

            service = g.getService(BleConstants.SERVICE_UUID)
            if (service == null) {
                failOnce("Telesor service not found on remote device")
                return
            }

            Log.i(TAG, "Services discovered, reading identity")
            readCharacteristic(g, BleConstants.CHAR_IDENTITY_UUID)
        }

        // API < 33 callback
        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                handleCharRead(g, characteristic.uuid, status, characteristic.value)
            }
        }

        // API 33+ callback
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            handleCharRead(g, characteristic.uuid, status, value)
        }

        /**
         * A read callback delivers the COMPLETE characteristic value — Android
         * performs any internal Read Blob chaining for us. Never treat it as a
         * single ATT fragment that needs manual reassembly.
         */
        private fun handleCharRead(
            g: BluetoothGatt,
            uuid: java.util.UUID,
            status: Int,
            value: ByteArray?,
        ) {
            if (status != BluetoothGatt.GATT_SUCCESS || value == null) {
                failOnce("Read failed (status=$status). Try again.")
                return
            }
            val fullValue = String(value, Charsets.UTF_8)

            when (uuid) {
                BleConstants.CHAR_IDENTITY_UUID -> {
                    remoteDeviceId = fullValue
                    Log.i(TAG, "Got remote device ID: ${fullValue.take(8)}…, reading authenticated offer")
                    readCharacteristic(g, BleConstants.CHAR_PUBKEY_UUID)
                }

                BleConstants.CHAR_PUBKEY_UUID -> {
                    try {
                        val identity = PairingHandshake.verifyOffer(oobToken, fullValue)
                        require(identity.id == remoteDeviceId) { "Offer identity mismatch" }
                        providerIdentity = identity
                        Log.i(TAG, "Provider authenticated (${identity.id.take(8)}…), writing answer")
                        writePairingAnswer(g)
                    } catch (e: Exception) {
                        failOnce("Provider authentication failed: ${e.message}")
                    }
                }

                BleConstants.CHAR_WIFI_INFO_UUID -> {
                    wifiInfo = fullValue
                    Log.i(TAG, "Got WiFi info")
                    completePairing()
                }
            }
        }

        @SuppressLint("MissingPermission")
        private fun readCharacteristic(g: BluetoothGatt, uuid: java.util.UUID) {
            val ch = service?.getCharacteristic(uuid) ?: run {
                failOnce("Characteristic missing")
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.readCharacteristic(ch)
            } else {
                @Suppress("DEPRECATION")
                g.readCharacteristic(ch)
            }
        }

        // ---------- Write ----------

        /**
         * Write the authenticated answer, fragmented to the negotiated MTU with
         * [PairingChunks] headers. Fragments are sent strictly sequentially:
         * the next one only after onCharacteristicWrite confirms the previous.
         */
        @SuppressLint("MissingPermission")
        private fun writePairingAnswer(g: BluetoothGatt) {
            val identity = providerIdentity ?: run {
                failOnce("Provider identity missing")
                return
            }
            val payload = try {
                PairingHandshake.answer(
                    oobToken,
                    identity,
                    PairingHandshake.Identity(deviceId, sessionCrypto.publicKeyBase64),
                ).toByteArray(Charsets.UTF_8)
            } catch (e: Exception) {
                failOnce("Cannot build pairing answer: ${e.message}")
                return
            }
            if (payload.size > BlePairingServer.MAX_PAIRING_PAYLOAD) {
                failOnce("Pairing answer too large")
                return
            }

            val pairingChar = service?.getCharacteristic(BleConstants.CHAR_PAIRING_UUID) ?: run {
                failOnce("Pairing characteristic missing")
                return
            }

            writeQueue = try {
                PairingChunks.split(payload, negotiatedMtu - 3)
            } catch (e: Exception) {
                failOnce("Cannot fragment pairing answer: ${e.message}")
                return
            }
            sendNextFragment(g, pairingChar)
        }

        @SuppressLint("MissingPermission")
        private fun sendNextFragment(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            val fragment = writeQueue.firstOrNull() ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(characteristic, fragment, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            } else {
                @Suppress("DEPRECATION")
                characteristic.value = fragment
                @Suppress("DEPRECATION")
                g.writeCharacteristic(characteristic)
            }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (characteristic.uuid != BleConstants.CHAR_PAIRING_UUID) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                failOnce("Pairing rejected by provider")
                return
            }
            writeQueue = writeQueue.drop(1)
            val next = writeQueue.firstOrNull()
            if (next != null) {
                sendNextFragment(g, characteristic)
            } else {
                Log.i(TAG, "Pairing answer accepted, reading WiFi info")
                readCharacteristic(g, BleConstants.CHAR_WIFI_INFO_UUID)
            }
        }

        // ---------- Complete ----------

        private fun completePairing() {
            val provider = providerIdentity
            val rid = remoteDeviceId
            val wifi = wifiInfo

            if (provider == null || rid == null || wifi == null) {
                failOnce("Incomplete pairing data")
                return
            }

            // Derive session key from the AUTHENTICATED provider public key.
            try {
                sessionCrypto.deriveSessionKey(provider.publicKey, oobToken)
            } catch (e: Exception) {
                failOnce("Key derivation failed: ${e.message}")
                return
            }

            val parts = wifi.split(":", limit = 2)
            if (parts.size != 2) {
                failOnce("Invalid WiFi info")
                return
            }

            val host = parts[0]
            val port = parts[1].toIntOrNull() ?: run {
                failOnce("Invalid port in WiFi info")
                return
            }

            Log.i(TAG, "Pairing complete with ${rid.take(8)}… at $host:$port")
            completed = true

            // Clean up GATT connection — we're moving to WiFi now
            gatt?.disconnect()
            gatt?.close()
            gatt = null

            onPairingComplete(
                PairingResult(
                    remoteDeviceId = rid,
                    remotePublicKey = provider.publicKey,
                    wifiHost = host,
                    wifiPort = port,
                )
            )
        }
    }
}

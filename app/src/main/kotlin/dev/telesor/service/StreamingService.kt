package dev.telesor.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.util.Log
import android.view.Surface
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import dev.telesor.camera.CameraSessionManager
import dev.telesor.camera.CameraSessionState
import dev.telesor.data.DeviceRole
import dev.telesor.data.TelesorPacket
import dev.telesor.data.TelesorPreferences
import dev.telesor.net.ConnectionManager
import dev.telesor.data.ConnectionState
import dev.telesor.net.TelesorChannel
import dev.telesor.nfc.NfcSessionManager
import dev.telesor.nfc.NfcSessionState
import dev.telesor.ui.MainActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

private const val TAG = "StreamingService"

/**
 * Session coordinator and foreground service.
 *
 * Owns the [ConnectionManager], [CameraSessionManager] and [NfcSessionManager]
 * so a session survives rotation and background transitions. The activity only
 * binds to read state and invoke actions; unbinding never disconnects — an
 * explicit disconnect (UI button or notification action) tears the session down.
 *
 * All packets are routed to the feature managers only after the authenticated
 * Hello handshake (ConnectionManager invokes callbacks post-confirmation).
 */
class StreamingService : LifecycleService() {

    inner class LocalBinder : Binder() {
        val service: StreamingService get() = this@StreamingService
    }

    private val binder = LocalBinder()

    /** Bound-client tracking: UI bind/unbind must not control the session lifecycle. */
    private var boundClients = 0

    lateinit var connectionManager: ConnectionManager
        private set

    var cameraSessionManager: CameraSessionManager? = null
        private set

    var nfcSessionManager: NfcSessionManager? = null
        private set

    private val _sessionRole = MutableStateFlow<DeviceRole?>(null)
    val sessionRole: StateFlow<DeviceRole?> = _sessionRole

    /** Consumer preview surface (decode target) / provider viewfinder, from the UI. */
    @Volatile
    private var previewSurface: Surface? = null

    /** CameraStarted received before the consumer surface existed. */
    private var pendingConsumerStart: TelesorPacket.CameraStarted? = null

    /** Provider camera request waiting to start (kept until explicitly stopped). */
    private var providerStartRequested = false

    /** Consumer requested the NFC relay (provider honours it only while foregrounded). */
    @Volatile
    private var nfcRelayRequested = false

    private var resumedActivity = WeakReference<MainActivity?>(null)

    override fun onCreate() {
        super.onCreate()
        // The DataStore delegate is app-scoped, so sharing the app's instance is safe.
        connectionManager = ConnectionManager(this, (application as dev.telesor.TelesorApp).preferences)
        connectionManager.onConnected = { channel, role -> onSessionConnected(channel, role) }
        connectionManager.onDisconnected = { onSessionDisconnected() }
        connectionManager.onPacketReceived = { packet -> routePacket(packet) }
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        boundClients++
        return binder
    }

    override fun onUnbind(intent: Intent): Boolean {
        boundClients = (boundClients - 1).coerceAtLeast(0)
        // UI unbind is NOT a disconnect; the session keeps running in the foreground service.
        return true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP_CAMERA -> stopCamera()
            ACTION_STOP_NFC -> stopNfc()
            ACTION_DISCONNECT -> disconnect()
            else -> if (connectionManager.connectionState.value == ConnectionState.CONNECTED) {
                promoteForeground()
            }
        }
        // A restart without a session has nothing to keep alive.
        if (intent == null && connectionManager.connectionState.value != ConnectionState.CONNECTED) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    // ─── Session lifecycle ─────────────────────────────────────────────

    private fun onSessionConnected(channel: TelesorChannel, role: DeviceRole) {
        // Fresh session: fence any stale managers from a previous connection.
        cameraSessionManager?.stop()
        nfcSessionManager?.stop()
        nfcRelayRequested = false
        pendingConsumerStart = null
        providerStartRequested = false

        val camera = CameraSessionManager(this, role, channel)
        val nfc = NfcSessionManager(role, channel)
        cameraSessionManager = camera
        nfcSessionManager = nfc
        _sessionRole.value = role

        // Keep the notification truthful as feature states change.
        lifecycleScope.launch {
            kotlinx.coroutines.flow.combine(camera.state, nfc.state) { cam, nfc -> cam to nfc }
                .collect { (cam, nfc) ->
                    updateNotification(
                        isCameraStreaming = cam == CameraSessionState.STREAMING,
                        isNfcActive = nfc != NfcSessionState.IDLE,
                        role = role,
                    )
                    if (cam == CameraSessionState.STREAMING) promoteForeground(withCamera = true)
                }
        }
        promoteForeground()
    }

    private fun onSessionDisconnected() {
        cameraSessionManager?.stop()
        nfcSessionManager?.stop()
        cameraSessionManager = null
        nfcSessionManager = null
        nfcRelayRequested = false
        pendingConsumerStart = null
        providerStartRequested = false
        _sessionRole.value = null
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    /** Explicit teardown from UI or notification. */
    fun disconnect() {
        connectionManager.disconnect()
        onSessionDisconnected()
        stopSelf()
    }

    // ─── Packet routing (post-Hello only) ──────────────────────────────

    private fun routePacket(packet: TelesorPacket) {
        val camera = cameraSessionManager ?: return
        val nfc = nfcSessionManager ?: return
        when (packet) {
            is TelesorPacket.StartCamera -> {
                if (_sessionRole.value == DeviceRole.PROVIDER) {
                    providerStartRequested = true
                    camera.handlePacket(packet, lifecycleOwner = this, previewSurface = previewSurface)
                }
            }
            is TelesorPacket.CameraStarted -> {
                if (_sessionRole.value == DeviceRole.CONSUMER) {
                    pendingConsumerStart = packet
                    maybeStartConsumerStream()
                }
            }
            is TelesorPacket.StopCamera, is TelesorPacket.CameraStopped -> camera.handlePacket(packet)
            is TelesorPacket.RequestKeyFrame -> camera.handlePacket(packet)
            is TelesorPacket.NfcStartRelay -> {
                nfcRelayRequested = true
                val activity = resumedActivity.get()
                if (activity != null && _sessionRole.value == DeviceRole.PROVIDER) {
                    nfc.handlePacket(packet, activity)
                } else {
                    // Honest refusal: reader mode needs a foreground activity.
                    Log.w(TAG, "NFC relay requested but no foreground activity; refusing")
                    lifecycleScope.launch {
                        runCatching { connectionManager.channel?.send(TelesorPacket.NfcRelayStopped) }
                    }
                }
            }
            is TelesorPacket.NfcStopRelay -> {
                nfcRelayRequested = false
                resumedActivity.get()?.let { nfc.handlePacket(packet, it) }
            }
            else -> nfc.handlePacket(packet)
        }
    }

    private fun maybeStartConsumerStream() {
        val packet = pendingConsumerStart ?: return
        val surface = previewSurface ?: return
        pendingConsumerStart = null
        // In-app preview is the supported path; the system-wide virtual camera
        // backend is an open platform gap and stays disabled (see VirtualCameraManager).
        cameraSessionManager?.startConsumer(packet, surface, useVirtualCamera = false)
    }

    // ─── UI-facing actions ─────────────────────────────────────────────

    fun startCamera(useFront: Boolean) {
        val role = _sessionRole.value ?: return
        val channel = connectionManager.channel ?: return
        if (role == DeviceRole.CONSUMER) {
            lifecycleScope.launch {
                runCatching {
                    channel.send(
                        TelesorPacket.StartCamera(
                            width = 1280, height = 720, fps = 30, bitrate = 2_000_000,
                            facing = if (useFront) TelesorPacket.CameraFacing.FRONT
                            else TelesorPacket.CameraFacing.BACK,
                        )
                    )
                }.onFailure { Log.w(TAG, "StartCamera send failed", it) }
            }
        } else {
            // Provider-local start: behave exactly as if the consumer requested it.
            providerStartRequested = true
            cameraSessionManager?.handlePacket(
                TelesorPacket.StartCamera(
                    width = 1280, height = 720, fps = 30, bitrate = 2_000_000,
                    facing = if (useFront) TelesorPacket.CameraFacing.FRONT
                    else TelesorPacket.CameraFacing.BACK,
                ),
                lifecycleOwner = this,
                previewSurface = previewSurface,
            )
        }
    }

    fun stopCamera() {
        val role = _sessionRole.value ?: return
        providerStartRequested = false
        pendingConsumerStart = null
        if (role == DeviceRole.CONSUMER) {
            val channel = connectionManager.channel
            lifecycleScope.launch {
                runCatching { channel?.send(TelesorPacket.StopCamera) }
            }
            cameraSessionManager?.stopConsumer()
        } else {
            cameraSessionManager?.stopProvider()
        }
    }

    /** Called by the UI when the preview surface is created/destroyed. */
    fun setPreviewSurface(surface: Surface?) {
        previewSurface = surface
        if (surface != null) maybeStartConsumerStream()
    }

    fun startNfc() {
        if (_sessionRole.value != DeviceRole.CONSUMER) return
        nfcSessionManager?.startConsumer()
    }

    fun stopNfc() {
        nfcRelayRequested = false
        when (_sessionRole.value) {
            DeviceRole.CONSUMER -> nfcSessionManager?.stopConsumer()
            DeviceRole.PROVIDER -> resumedActivity.get()?.let { nfcSessionManager?.stopProvider(it) }
            else -> {}
        }
    }

    // ─── Activity-bound NFC reader (provider) ──────────────────────────

    /** The provider may only run reader mode while an activity is resumed. */
    fun attachActivity(activity: MainActivity) {
        resumedActivity = WeakReference(activity)
    }

    fun detachActivity() {
        // Backgrounded: stop reader mode honestly instead of pretending to listen.
        if (_sessionRole.value == DeviceRole.PROVIDER && nfcRelayRequested) {
            nfcSessionManager?.let { nfc ->
                resumedActivity.get()?.let { nfc.stopProvider(it) }
            }
        }
        resumedActivity = WeakReference(null)
    }

    // ─── Foreground notification ───────────────────────────────────────

    private fun promoteForeground(withCamera: Boolean = false) {
        val role = _sessionRole.value?.name ?: DeviceRole.PROVIDER.name
        val notification = buildNotification(
            isCameraStreaming = cameraSessionManager?.state?.value == CameraSessionState.STREAMING,
            isNfcActive = nfcSessionManager?.state?.value != NfcSessionState.IDLE,
            role = role,
        )
        val cameraGranted = runCatching {
            checkSelfPermission(android.Manifest.permission.CAMERA) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        val type = if (withCamera && cameraGranted) {
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        } else {
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        }
        runCatching { startForeground(NOTIFICATION_ID, notification, type) }
            .onFailure { Log.w(TAG, "startForeground failed", it) }
    }

    private fun updateNotification(isCameraStreaming: Boolean, isNfcActive: Boolean, role: DeviceRole) {
        if (connectionManager.connectionState.value != ConnectionState.CONNECTED) return
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(isCameraStreaming, isNfcActive, role.name))
    }

    private fun buildNotification(
        isCameraStreaming: Boolean,
        isNfcActive: Boolean,
        role: String,
    ): Notification {
        val isProvider = role == DeviceRole.PROVIDER.name
        val features = buildList {
            if (isCameraStreaming) add(if (isProvider) "📷 Camera streaming" else "📷 Receiving camera")
            if (isNfcActive) add(if (isProvider) "📱 NFC reader active" else "📱 NFC relay active")
        }
        val contentText = when {
            features.isNotEmpty() -> features.joinToString(" · ")
            else -> "Connected — sharing sensors"
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return androidx.core.app.NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Telesor")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Disconnect",
                PendingIntent.getService(
                    this, 3,
                    Intent(this, StreamingService::class.java).setAction(ACTION_DISCONNECT),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .apply {
                if (isCameraStreaming) {
                    addAction(
                        android.R.drawable.ic_media_pause,
                        "Stop Camera",
                        PendingIntent.getService(
                            this@StreamingService, 1,
                            Intent(this@StreamingService, StreamingService::class.java)
                                .setAction(ACTION_STOP_CAMERA),
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                        )
                    )
                }
                if (isNfcActive) {
                    addAction(
                        android.R.drawable.ic_menu_close_clear_cancel,
                        "Stop NFC",
                        PendingIntent.getService(
                            this@StreamingService, 2,
                            Intent(this@StreamingService, StreamingService::class.java)
                                .setAction(ACTION_STOP_NFC),
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                        )
                    )
                }
            }
            .build()
    }

    override fun onDestroy() {
        connectionManager.destroy()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "telesor_streaming"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_STOP_CAMERA = "dev.telesor.STOP_CAMERA"
        const val ACTION_STOP_NFC = "dev.telesor.STOP_NFC"
        const val ACTION_DISCONNECT = "dev.telesor.DISCONNECT"

        fun createIntent(context: android.content.Context): Intent =
            Intent(context, StreamingService::class.java)
    }
}

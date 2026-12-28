package dev.telesor.camera

import android.content.Context
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.lifecycle.LifecycleOwner
import dev.telesor.data.DeviceRole
import dev.telesor.data.TelesorPacket
import dev.telesor.net.TelesorChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

private const val TAG = "CameraSession"

/**
 * State of the camera streaming session.
 */
enum class CameraSessionState {
    IDLE,
    STARTING,
    STREAMING,
    STOPPING,
    ERROR,
}

/**
 * Orchestrates the full camera streaming pipeline for both roles.
 *
 * **Provider side:**
 *   CameraCapture → H264Encoder → CameraStreamSender → TelesorChannel
 *
 * **Consumer side:**
 *   TelesorChannel → H264Decoder → Surface (preview + VirtualCamera)
 */
class CameraSessionManager(
    private val context: Context,
    private val role: DeviceRole,
    private val channel: TelesorChannel,
) {
    private var scope: CoroutineScope? = null

    // Provider components
    private var cameraCapture: CameraCapture? = null
    private var encoder: H264Encoder? = null
    private var sender: CameraStreamSender? = null

    // Consumer components
    private var decoder: H264Decoder? = null

    private val _state = MutableStateFlow(CameraSessionState.IDLE)
    val state: StateFlow<CameraSessionState> = _state

    private val _streamInfo = MutableStateFlow<StreamInfo?>(null)
    val streamInfo: StateFlow<StreamInfo?> = _streamInfo

    data class StreamInfo(
        val width: Int,
        val height: Int,
        val fps: Int,
        val bitrate: Int,
        val codecMime: String = "video/avc",
    )

    // ─── Provider Methods ──────────────────────────────────────────────

    /**
     * Start camera capture and encoding on the provider side.
     * Called when a StartCamera packet is received from the consumer (or locally).
     */
    fun startProvider(
        lifecycleOwner: LifecycleOwner,
        request: TelesorPacket.StartCamera,
        previewSurface: Surface? = null,
    ) {
        if (role != DeviceRole.PROVIDER) return
        if (_state.value == CameraSessionState.STREAMING) return

        _state.value = CameraSessionState.STARTING
        val sessionScope = CoroutineScope(Dispatchers.Default + Job())
        scope = sessionScope

        sessionScope.launch {
            try {
                // 1. Start camera capture (CameraX binds on Main inside capture.start)
                val capture = CameraCapture(context)
                cameraCapture = capture

                val useFront = request.facing == TelesorPacket.CameraFacing.FRONT
                val actualSize: Size = capture.start(
                    lifecycleOwner = lifecycleOwner,
                    width = request.width,
                    height = request.height,
                    fps = request.fps,
                    useFrontCamera = useFront,
                    previewSurface = previewSurface?.let { surface ->
                        androidx.camera.core.Preview.SurfaceProvider { surfaceRequest ->
                            if (surface.isValid) {
                                surfaceRequest.provideSurface(
                                    surface,
                                    androidx.core.content.ContextCompat.getMainExecutor(context),
                                ) { /* CameraX retries with a fresh request if the result is an error */ }
                            }
                            // Invalid surface: provide nothing; CameraX cancels the
                            // request when the use case is unbound.
                        }
                    },
                )

                // 2. Start H.264 encoder
                val enc = H264Encoder(
                    width = actualSize.width,
                    height = actualSize.height,
                    fps = request.fps,
                    bitrate = request.bitrate,
                )
                encoder = enc
                enc.start()

                // 3. Create stream sender
                val snd = CameraStreamSender(channel, enc)
                sender = snd

                // 4. Send CameraStarted acknowledgment
                val info = StreamInfo(
                    width = actualSize.width,
                    height = actualSize.height,
                    fps = request.fps,
                    bitrate = request.bitrate,
                )
                _streamInfo.value = info

                channel.send(
                    TelesorPacket.CameraStarted(
                        width = info.width,
                        height = info.height,
                        fps = info.fps,
                        bitrate = info.bitrate,
                    )
                )

                _state.value = CameraSessionState.STREAMING

                // 5. Launch encode + send loops in parallel
                launch { enc.encodeLoop(capture.frameChannel) }
                launch { snd.sendLoop() }

                Log.i(TAG, "Provider streaming: ${info.width}x${info.height}")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start provider", e)
                _state.value = CameraSessionState.ERROR
                stopProvider()
            }
        }
    }

    fun stopProvider() {
        if (role != DeviceRole.PROVIDER) return
        if (_state.value == CameraSessionState.IDLE) return
        _state.value = CameraSessionState.STOPPING

        encoder?.stop()
        cameraCapture?.stop()

        scope?.cancel()
        scope = null
        cameraCapture = null
        encoder = null
        sender = null

        _state.value = CameraSessionState.IDLE
        _streamInfo.value = null

        // Notify the consumer from a scope that outlives this call; failure is non-fatal.
        CoroutineScope(Dispatchers.IO).launch {
            try { channel.send(TelesorPacket.CameraStopped) } catch (_: Exception) {}
        }

        Log.i(TAG, "Provider stopped")
    }

    // ─── Consumer Methods ──────────────────────────────────────────────

    /**
     * Start receiving and decoding camera stream on the consumer side.
     * Called after receiving CameraStarted from the provider, once a preview
     * surface exists (coordination is done by the owning service).
     *
     * @param previewSurface  Surface for in-app preview display
     * @param useVirtualCamera  Experimental; disabled in production (see VirtualCameraManager)
     */
    fun startConsumer(
        cameraStarted: TelesorPacket.CameraStarted,
        previewSurface: Surface,
        useVirtualCamera: Boolean = false,
    ) {
        if (role != DeviceRole.CONSUMER) return
        if (_state.value == CameraSessionState.STREAMING) return

        _state.value = CameraSessionState.STARTING
        val sessionScope = CoroutineScope(Dispatchers.Default + Job())
        scope = sessionScope

        val info = StreamInfo(
            width = cameraStarted.width,
            height = cameraStarted.height,
            fps = cameraStarted.fps,
            bitrate = cameraStarted.bitrate,
            codecMime = cameraStarted.codecMime,
        )
        _streamInfo.value = info

        sessionScope.launch {
            try {
                // The system-wide virtual camera is an open platform gap: creating it
                // requires a signature-level VirtualDeviceService permission that a
                // normal app (or Shizuku reflection) cannot legitimately obtain. The
                // in-app preview is the supported path; VirtualCameraManager documents
                // the experimental backend and refuses to fake success.
                if (useVirtualCamera) {
                    Log.w(TAG, "Virtual camera requested but disabled: $VIRTUAL_CAMERA_UNAVAILABLE_REASON")
                }

                // Start decoder against the in-app preview surface
                val dec = H264Decoder(info.width, info.height)
                decoder = dec
                dec.prepare(previewSurface)

                _state.value = CameraSessionState.STREAMING

                // Run decode loop
                dec.decodeLoop(channel)

                Log.i(TAG, "Consumer streaming: ${info.width}x${info.height}")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start consumer", e)
                _state.value = CameraSessionState.ERROR
                stopConsumer()
            }
        }
    }

    fun stopConsumer() {
        if (role != DeviceRole.CONSUMER) return
        if (_state.value == CameraSessionState.IDLE) return
        _state.value = CameraSessionState.STOPPING

        decoder?.stop()

        scope?.cancel()
        scope = null
        decoder = null

        _state.value = CameraSessionState.IDLE
        _streamInfo.value = null
        Log.i(TAG, "Consumer stopped")
    }

    // ─── Common ────────────────────────────────────────────────────────

    fun stop() {
        when (role) {
            DeviceRole.PROVIDER -> stopProvider()
            DeviceRole.CONSUMER -> stopConsumer()
        }
    }

    /**
     * Handle incoming protocol packets related to camera.
     * Call this from the main packet dispatch loop.
     */
    fun handlePacket(
        packet: TelesorPacket,
        lifecycleOwner: LifecycleOwner? = null,
        previewSurface: Surface? = null,
    ) {
        when (packet) {
            is TelesorPacket.StartCamera -> {
                if (role == DeviceRole.PROVIDER && lifecycleOwner != null) {
                    startProvider(lifecycleOwner, packet)
                }
            }
            is TelesorPacket.CameraStarted -> {
                if (role == DeviceRole.CONSUMER) {
                    val surface = previewSurface
                    if (surface != null && surface.isValid) {
                        startConsumer(packet, surface)
                    } else {
                        Log.w(TAG, "CameraStarted ignored: no valid preview surface")
                    }
                }
            }
            is TelesorPacket.StopCamera -> {
                stopProvider()
            }
            is TelesorPacket.CameraStopped -> {
                stopConsumer()
            }
            is TelesorPacket.RequestKeyFrame -> {
                // Real IDR recovery: ask the codec for a sync frame, then re-send
                // the cached SPS/PPS so the decoder can (re)initialize cleanly.
                encoder?.requestSyncFrame()
                CoroutineScope(Dispatchers.IO).launch {
                    sender?.sendConfig()
                }
            }
            else -> { /* not a camera packet */ }
        }
    }
}

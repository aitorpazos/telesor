package dev.telesor.camera

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.os.Build
import android.util.Log
import android.view.Surface
import androidx.annotation.RequiresApi
import dev.telesor.shizuku.ShizukuHelper
import java.util.concurrent.Executors

private const val TAG = "VirtualCameraManager"

/** Honest, user-facing reason the system-wide virtual camera is unavailable. */
const val VIRTUAL_CAMERA_UNAVAILABLE_REASON =
    "System-wide virtual camera requires platform (signature) integration; " +
        "in-app preview is used instead"

/**
 * Manages creation of a system-level VirtualCamera via VirtualDeviceManager.
 *
 * **STATUS: OPEN PLATFORM GAP — DISABLED IN PRODUCTION.**
 * Creating a virtual camera that is visible system-wide requires the
 * signature-privileged VirtualDeviceService APIs (an authenticated companion
 * device association with DEVICE_POLICY_CUSTOM camera policy). A normal app
 * cannot obtain this: associationId=0 / policy reflection does not work, and
 * Shizuku does not grant signature permissions to third-party callers. The
 * reflection-based attempt below is kept only as an experimental reference;
 * [create] refuses to run unless explicitly enabled, and never fakes success.
 *
 * Architecture (if a platform integration ever lands):
 *   Remote camera frames → H264Decoder → Surface ← VirtualCamera reads from
 */
@RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM) // API 35
class VirtualCameraManager(private val context: Context) {

    private var virtualDevice: Any? = null   // VirtualDevice (accessed via reflection)
    private var virtualCamera: Any? = null   // VirtualCamera
    private val callbackExecutor = Executors.newSingleThreadExecutor()

    /** Surface provided by VirtualCamera for us to write decoded frames to. */
    @Volatile
    var cameraSurface: Surface? = null
        private set

    /** Listener called when the virtual camera surface is ready. */
    var onSurfaceReady: ((Surface) -> Unit)? = null

    /**
     * Create a VirtualDevice and register a VirtualCamera.
     *
     * Disabled in production: the reflection path below cannot legitimately
     * obtain the required signature permission, and a partial creation would
     * mislead users into thinking the system-wide camera works. Pass
     * [experimentalOverride] = true only from developer tooling.
     *
     * @return true only if creation genuinely succeeded
     */
    fun create(
        width: Int = 1280,
        height: Int = 720,
        fps: Int = 30,
        facing: Int = CameraCharacteristics.LENS_FACING_FRONT,
        experimentalOverride: Boolean = false,
    ): Boolean {
        if (!experimentalOverride) {
            Log.i(TAG, "Virtual camera disabled: $VIRTUAL_CAMERA_UNAVAILABLE_REASON")
            return false
        }
        if (!ShizukuHelper.isAvailable()) {
            Log.e(TAG, "Shizuku not available — cannot create virtual camera")
            return false
        }

        try {
            // Get VirtualDeviceManager via Context.getSystemService("virtual_device")
            val vdm = context.getSystemService("virtual_device")
                ?: run {
                    Log.e(TAG, "VirtualDeviceManager not available")
                    return false
                }

            // Build VirtualDeviceParams via reflection
            val paramsBuilderClass = Class.forName("android.companion.virtual.VirtualDeviceParams\$Builder")
            val paramsBuilder = paramsBuilderClass.getDeclaredConstructor().newInstance()

            // setName
            paramsBuilderClass.getMethod("setName", String::class.java)
                .invoke(paramsBuilder, "Telesor Camera Device")

            // setDevicePolicy(POLICY_TYPE_CAMERA = 0, DEVICE_POLICY_CUSTOM = 1)
            paramsBuilderClass.getMethod("setDevicePolicy", Int::class.java, Int::class.java)
                .invoke(paramsBuilder, 0 /* POLICY_TYPE_CAMERA */, 1 /* DEVICE_POLICY_CUSTOM */)

            val deviceParams = paramsBuilderClass.getMethod("build").invoke(paramsBuilder)

            // createVirtualDevice(associationId, params)
            val vdmClass = vdm.javaClass
            val paramsClass = Class.forName("android.companion.virtual.VirtualDeviceParams")
            val vd = vdmClass.getMethod("createVirtualDevice", Int::class.java, paramsClass)
                .invoke(vdm, 0, deviceParams)
            virtualDevice = vd

            // Build VirtualCameraConfig via reflection
            val configBuilderClass = Class.forName("android.companion.virtual.camera.VirtualCameraConfig\$Builder")
            val configBuilder = configBuilderClass.getDeclaredConstructor(String::class.java)
                .newInstance("Telesor Remote Camera")

            // addStreamConfig(width, height, format, fps)
            configBuilderClass.getMethod("addStreamConfig", Int::class.java, Int::class.java, Int::class.java, Int::class.java)
                .invoke(configBuilder, width, height, ImageFormat.YUV_420_888, fps)

            // setLensFacing
            configBuilderClass.getMethod("setLensFacing", Int::class.java)
                .invoke(configBuilder, facing)

            // Create a callback proxy via java.lang.reflect.Proxy
            val callbackClass = Class.forName("android.companion.virtual.camera.VirtualCameraCallback")
            val callbackProxy = java.lang.reflect.Proxy.newProxyInstance(
                callbackClass.classLoader,
                arrayOf(callbackClass)
            ) { _, method, args ->
                when (method.name) {
                    "onStreamConfigured" -> {
                        val streamId = args!![0] as Int
                        val surface = args[1] as Surface
                        val w = args[2] as Int
                        val h = args[3] as Int
                        val format = args[4] as Int
                        Log.i(TAG, "Stream configured: id=$streamId, ${w}x${h}, format=$format")
                        cameraSurface = surface
                        onSurfaceReady?.invoke(surface)
                    }
                    "onStreamClosed" -> {
                        val streamId = args!![0] as Int
                        Log.i(TAG, "Stream closed: id=$streamId")
                        cameraSurface = null
                    }
                    "onProcessCaptureRequest" -> {
                        // The system is requesting a frame. Our decoder continuously writes
                        // to the surface, so this is handled automatically.
                    }
                }
                null
            }

            // setVirtualCameraCallback(executor, callback)
            configBuilderClass.getMethod("setVirtualCameraCallback", java.util.concurrent.Executor::class.java, callbackClass)
                .invoke(configBuilder, callbackExecutor, callbackProxy)

            val cameraConfig = configBuilderClass.getMethod("build").invoke(configBuilder)

            // createVirtualCamera(config)
            val configClass = Class.forName("android.companion.virtual.camera.VirtualCameraConfig")
            val vc = vd!!.javaClass.getMethod("createVirtualCamera", configClass)
                .invoke(vd, cameraConfig)
            virtualCamera = vc

            Log.i(TAG, "Virtual camera created: ${width}x${height} @ ${fps}fps")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create virtual camera", e)
            destroy()
            return false
        }
    }

    /**
     * Destroy the virtual camera and virtual device.
     */
    fun destroy() {
        try {
            virtualCamera?.let {
                it.javaClass.getMethod("close").invoke(it)
            }
        } catch (_: Exception) {}
        virtualCamera = null
        cameraSurface = null

        try {
            virtualDevice?.let {
                it.javaClass.getMethod("close").invoke(it)
            }
        } catch (_: Exception) {}
        virtualDevice = null

        Log.i(TAG, "Virtual camera destroyed")
    }

    val isActive: Boolean
        get() = virtualCamera != null && cameraSurface != null
}

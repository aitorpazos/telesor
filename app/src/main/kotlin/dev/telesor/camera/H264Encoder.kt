package dev.telesor.camera

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Bundle
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import kotlin.coroutines.coroutineContext

private const val TAG = "H264Encoder"

/**
 * Encoded H.264 output: may be SPS/PPS config data or a coded frame.
 */
data class EncodedFrame(
    val data: ByteArray,
    val presentationTimeUs: Long,
    val isKeyFrame: Boolean,
    val isConfig: Boolean,   // SPS/PPS — must be sent first
)

/**
 * Hardware H.264 encoder using MediaCodec.
 *
 * Tuned for low-latency streaming:
 * - Baseline profile for compatibility
 * - CBR rate control
 * - 1-second keyframe interval
 * - Low latency priority
 *
 * Congestion policy (explicit, not silent):
 * - Config (SPS/PPS) and keyframe outputs are delivered reliably (suspending send).
 * - Delta frames may be dropped when the sender is behind; every drop schedules a
 *   real IDR via MediaCodec PARAMETER_KEY_REQUEST_SYNC_FRAME so the stream
 *   recovers with an actual keyframe, not a re-sent SPS header.
 * - Input raw frames are bounded upstream (CameraCapture uses a capacity-2 channel
 *   with trySend), so encoder backpressure drops raw frames, never encoded references.
 */
class H264Encoder(
    private val width: Int,
    private val height: Int,
    private val fps: Int = 30,
    private val bitrate: Int = 2_000_000, // 2 Mbps default
) {
    private var codec: MediaCodec? = null
    private val codecLock = Any()

    @Volatile
    private var syncFrameRequested = false

    /** Encoded output frames. Consumer reads from here. */
    val outputChannel = Channel<EncodedFrame>(capacity = Channel.BUFFERED)

    /**
     * Configure and start the encoder. Call once before [encodeLoop].
     * Validates that the selected encoder actually supports the requested size.
     */
    fun start() {
        require(width > 0 && height > 0) { "Invalid encoder dimensions ${width}x${height}" }
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1) // keyframe every 1 second
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31)
            // Low latency hints
            setInteger(MediaFormat.KEY_LATENCY, 1)
            setInteger(MediaFormat.KEY_PRIORITY, 0) // real-time priority
        }

        val encoder = createSupportedEncoder(format)
        synchronized(codecLock) {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            codec = encoder
        }
        Log.i(TAG, "Encoder started: ${width}x${height} @ ${bitrate / 1000}kbps, ${fps}fps")
    }

    /** Pick an AVC encoder whose capabilities cover the requested resolution. */
    private fun createSupportedEncoder(format: MediaFormat): MediaCodec {
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder && it.supportedTypes.contains(mime) }
        for (info in candidates) {
            val caps = info.getCapabilitiesForType(mime).videoCapabilities
            if (caps != null && caps.isSizeSupported(width, height)) {
                Log.i(TAG, "Using encoder ${info.name} for ${width}x${height}")
                return MediaCodec.createByCodecName(info.name)
            }
        }
        // Fall back to the default encoder; configure() will fail loudly if unsupported.
        Log.w(TAG, "No encoder explicitly supports ${width}x${height}; trying default")
        return MediaCodec.createEncoderByType(mime)
    }

    /**
     * Ask the codec to emit a real IDR as soon as possible (e.g. after drops
     * or on consumer request). This is the MediaCodec-native recovery path.
     */
    fun requestSyncFrame() {
        syncFrameRequested = true
    }

    /**
     * Main encode loop. Reads YUV frames from [inputChannel], feeds them
     * to the hardware encoder, and pushes encoded output to [outputChannel].
     *
     * Runs until the coroutine is cancelled or input channel is closed.
     */
    suspend fun encodeLoop(inputChannel: Channel<YuvFrame>) = withContext(Dispatchers.IO) {
        val encoder = synchronized(codecLock) { codec } ?: throw IllegalStateException("Encoder not started")
        val bufferInfo = MediaCodec.BufferInfo()

        try {
            while (coroutineContext.isActive) {
                val frame = inputChannel.receiveCatching().getOrNull() ?: break

                if (syncFrameRequested) {
                    syncFrameRequested = false
                    runCatching {
                        encoder.setParameters(Bundle().apply {
                            putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                        })
                    }.onFailure { Log.w(TAG, "Sync frame request unsupported", it) }
                }

                // Feed input
                val inputIndex = encoder.dequeueInputBuffer(10_000) // 10ms timeout
                if (inputIndex >= 0) {
                    val inputBuffer = encoder.getInputBuffer(inputIndex)!!
                    val yuvData = convertToI420(frame)
                    // Codec input buffers can be smaller than the raw frame for some
                    // vendors; fail the stream explicitly instead of corrupting it.
                    check(inputBuffer.capacity() >= yuvData.size) {
                        "Encoder input buffer (${inputBuffer.capacity()}) < frame (${yuvData.size})"
                    }
                    inputBuffer.clear()
                    inputBuffer.put(yuvData)
                    encoder.queueInputBuffer(
                        inputIndex, 0, yuvData.size,
                        frame.timestampNs / 1000, // ns -> us
                        0
                    )
                }

                // Drain output
                drainOutput(encoder, bufferInfo)
            }
        } catch (e: Exception) {
            if (coroutineContext.isActive) Log.e(TAG, "Encode loop error", e)
        } finally {
            synchronized(codecLock) {
                try {
                    encoder.stop()
                    encoder.release()
                } catch (_: Exception) {}
                if (codec === encoder) codec = null
            }
            outputChannel.close()
            Log.i(TAG, "Encoder stopped")
        }
    }

    private suspend fun drainOutput(encoder: MediaCodec, bufferInfo: MediaCodec.BufferInfo) {
        while (true) {
            val outputIndex = encoder.dequeueOutputBuffer(bufferInfo, 0) // non-blocking
            if (outputIndex < 0) break

            val outputBuffer = encoder.getOutputBuffer(outputIndex) ?: continue

            if (bufferInfo.size > 0) {
                val data = ByteArray(bufferInfo.size)
                outputBuffer.position(bufferInfo.offset)
                outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                outputBuffer.get(data)

                val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                val isKeyFrame = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                val encoded = EncodedFrame(
                    data = data,
                    presentationTimeUs = bufferInfo.presentationTimeUs,
                    isKeyFrame = isKeyFrame,
                    isConfig = isConfig,
                )
                if (isConfig || isKeyFrame) {
                    // Required references are never dropped: suspend until delivered.
                    outputChannel.send(encoded)
                } else if (!outputChannel.trySend(encoded).isSuccess) {
                    // Delta frame dropped under congestion — schedule a real IDR.
                    syncFrameRequested = true
                }
            }

            encoder.releaseOutputBuffer(outputIndex, false)
        }
    }

    fun stop() {
        synchronized(codecLock) {
            try {
                codec?.signalEndOfInputStream()
            } catch (_: Exception) {}
        }
    }

    /**
     * Convert YUV_420_888 frame to I420 (planar YUV) for the encoder.
     *
     * MediaCodec with COLOR_FormatYUV420Flexible typically wants I420 or NV12.
     * We produce I420: Y plane, then U plane, then V plane, all contiguous.
     * Plane strides/pixel strides are honoured; the source geometry must be sane.
     */
    companion object {
        fun convertToI420(frame: YuvFrame): ByteArray {
            val w = frame.width
            val h = frame.height
            require(w > 0 && h > 0 && w % 2 == 0 && h % 2 == 0) { "Unsupported frame size ${w}x${h}" }
            val ySize = w * h
            val uvSize = (w / 2) * (h / 2)
            val totalSize = ySize + uvSize * 2
            val output = ByteArray(totalSize)

            // Copy Y plane (handle row stride padding)
            if (frame.yRowStride == w) {
                System.arraycopy(frame.yPlane, 0, output, 0, ySize)
            } else {
                for (row in 0 until h) {
                    System.arraycopy(
                        frame.yPlane, row * frame.yRowStride,
                        output, row * w,
                        w
                    )
                }
            }

            // Copy U and V planes (handle pixel stride and row stride)
            val uvW = w / 2
            val uvH = h / 2
            var uOffset = ySize
            var vOffset = ySize + uvSize

            if (frame.uvPixelStride == 1 && frame.uvRowStride == uvW) {
                // Already planar, direct copy
                System.arraycopy(frame.uPlane, 0, output, uOffset, uvSize)
                System.arraycopy(frame.vPlane, 0, output, vOffset, uvSize)
            } else {
                // Interleaved or padded — extract pixel by pixel
                for (row in 0 until uvH) {
                    for (col in 0 until uvW) {
                        val srcIndex = row * frame.uvRowStride + col * frame.uvPixelStride
                        output[uOffset++] = frame.uPlane[srcIndex]
                        output[vOffset++] = frame.vPlane[srcIndex]
                    }
                }
            }

            return output
        }
    }
}

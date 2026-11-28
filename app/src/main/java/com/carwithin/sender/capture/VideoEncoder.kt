package com.carwithin.sender.capture

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.view.Surface
import com.carwithin.sender.mux.Avc

/**
 * H.264 硬编码。
 *
 * 输入是 MediaProjection 的 VirtualDisplay 直接画进来的 Surface，不经过 CPU 拷贝；
 * 输出统一转成 AVCC（4 字节长度前缀），再交给上层按两种接收端分别封装。
 */
class VideoEncoder(
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val bitrate: Int
) {

    var onFormat: ((avcC: ByteArray, codecString: String) -> Unit)? = null
    var onFrame: ((sample: ByteArray, keyframe: Boolean) -> Unit)? = null
    var onError: ((String) -> Unit)? = null

    @Volatile
    private var encoder: MediaCodec? = null

    @Volatile
    private var running = false

    private var worker: Thread? = null

    var inputSurface: Surface? = null
        private set

    fun start() {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        format.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
        )
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        // 每秒一个 IDR：新接收端秒开，卡住也能自己恢复。
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        format.setInteger(
            MediaFormat.KEY_BITRATE_MODE,
            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
        )

        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = codec.createInputSurface()
        codec.start()

        encoder = codec
        running = true
        worker = Thread({ loop(codec) }, "cw-encoder").also { it.start() }
    }

    fun requestKeyframe() {
        val codec = encoder ?: return
        try {
            codec.setParameters(
                Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
            )
        } catch (_: Throwable) {
        }
    }

    fun stop() {
        running = false
        try {
            worker?.join(600)
        } catch (_: Throwable) {
        }
        worker = null
        val codec = encoder
        encoder = null
        if (codec != null) {
            try {
                codec.stop()
            } catch (_: Throwable) {
            }
            try {
                codec.release()
            } catch (_: Throwable) {
            }
        }
        try {
            inputSurface?.release()
        } catch (_: Throwable) {
        }
        inputSurface = null
    }

    private fun loop(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (running) {
                when (val index = codec.dequeueOutputBuffer(info, 10_000)) {
                    MediaCodec.INFO_TRY_AGAIN_LATER -> continue

                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        publishConfig(codec)
                    }

                    else -> {
                        if (index < 0) continue
                        handleOutput(codec, index, info)
                    }
                }
            }
        } catch (t: Throwable) {
            if (running) onError?.invoke(t.message ?: "编码线程异常")
        }
    }

    private fun publishConfig(codec: MediaCodec) {
        val format = codec.outputFormat
        val sps = firstParameterSet(format, "csd-0")
        val pps = firstParameterSet(format, "csd-1")
        if (sps == null || pps == null) return
        onFormat?.invoke(Avc.buildAvcC(sps, pps), Avc.codecString(sps))
    }

    private fun firstParameterSet(format: MediaFormat, key: String): ByteArray? {
        val buffer = try {
            format.getByteBuffer(key)
        } catch (_: Throwable) {
            null
        } ?: return null
        val bytes = ByteArray(buffer.remaining())
        buffer.duplicate().get(bytes)
        return Avc.splitAnnexB(bytes).firstOrNull()?.data
    }

    private fun handleOutput(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
        if (info.size <= 0) {
            codec.releaseOutputBuffer(index, false)
            return
        }
        val buffer = codec.getOutputBuffer(index)
        if (buffer == null) {
            codec.releaseOutputBuffer(index, false)
            return
        }
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        val data = ByteArray(info.size)
        buffer.get(data)
        codec.releaseOutputBuffer(index, false)

        // 编码器偶尔会把 SPS/PPS 混在帧里，滤掉——参数集走 csd / avcC，不重复发。
        val units = Avc.splitAnnexB(data).filter { it.type != 7 && it.type != 8 }
        if (units.isEmpty()) return
        val keyframe = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        onFrame?.invoke(Avc.toAvcc(units), keyframe)
    }
}

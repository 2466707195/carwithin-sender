package com.carwithin.sender.capture

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import com.carwithin.sender.mux.FragmentedMp4
import com.carwithin.sender.net.StreamServer
import com.carwithin.sender.web.ReceiverPage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 投送引擎：MediaProjection 采集 → H.264 编码 → WebSocket 推给接收端。
 *
 * 之所以是单例而不是放在 Service 里：Activity 要实时显示人数/帧率，
 * 用 StateFlow 观察比跨进程通讯简单得多。
 */
object StreamEngine {

    data class Config(
        val width: Int,
        val height: Int,
        val fps: Int,
        val bitrate: Int,
        val port: Int,
        val dpi: Int
    )

    data class State(
        val running: Boolean = false,
        val port: Int = 9888,
        val viewers: Int = 0,
        val width: Int = 0,
        val height: Int = 0,
        val fps: Int = 0,
        val kbps: Int = 0,
        val codec: String = "H.264",
        val error: String? = null
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var server: StreamServer? = null
    private var encoder: VideoEncoder? = null
    private var muxer: FragmentedMp4? = null
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var ticker: Thread? = null
    @Volatile
    private var statsAlive = false

    private var frames = 0L
    private var bytes = 0L
    private var lastFrames = 0L
    private var lastBytes = 0L
    private var lastTick = 0L

    fun start(mediaProjection: MediaProjection, config: Config): Boolean {
        stop()

        val streamServer = StreamServer(config.port, ReceiverPage.html)
        if (!streamServer.start()) {
            _state.update { it.copy(running = false, error = "端口 ${config.port} 被占用，换一个试试") }
            return false
        }

        val videoEncoder = VideoEncoder(config.width, config.height, config.fps, config.bitrate)
        videoEncoder.onFormat = { avcC, codecString ->
            val mp4 = FragmentedMp4(config.width, config.height, avcC, config.fps)
            muxer = mp4
            streamServer.updateFormat(
                StreamServer.Format(
                    codec = codecString,
                    avcC = avcC,
                    width = config.width,
                    height = config.height,
                    fps = config.fps
                ),
                mp4,
                mp4.initSegment
            )
            _state.update { it.copy(codec = "H.264 $codecString") }
        }
        videoEncoder.onFrame = { sample, keyframe ->
            frames++
            bytes += sample.size
            streamServer.broadcast(sample, keyframe)
        }
        videoEncoder.onError = { message ->
            _state.update { it.copy(error = message) }
        }
        streamServer.onKeyframeRequest = { videoEncoder.requestKeyframe() }

        try {
            videoEncoder.start()
        } catch (t: Throwable) {
            streamServer.stop()
            _state.update { it.copy(running = false, error = t.message ?: "编码器启动失败") }
            return false
        }

        val thread = HandlerThread("cw-display").apply { start() }
        val handler = Handler(thread.looper)

        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                stop()
            }
        }
        mediaProjection.registerCallback(callback, handler)

        val display = try {
            mediaProjection.createVirtualDisplay(
                "carwithin-sender",
                config.width,
                config.height,
                config.dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                videoEncoder.inputSurface,
                null,
                handler
            )
        } catch (t: Throwable) {
            videoEncoder.stop()
            streamServer.stop()
            _state.update { it.copy(running = false, error = t.message ?: "无法创建投屏") }
            return false
        }

        server = streamServer
        encoder = videoEncoder
        projection = mediaProjection
        projectionCallback = callback
        virtualDisplay = display

        frames = 0
        bytes = 0
        lastFrames = 0
        lastBytes = 0
        lastTick = System.currentTimeMillis()

        _state.update {
            it.copy(
                running = true,
                port = config.port,
                width = config.width,
                height = config.height,
                viewers = 0,
                fps = 0,
                kbps = 0,
                error = null
            )
        }

        statsAlive = true
        ticker = Thread({
            // 注意：这里绝不能让异常逃出去。统计线程是裸 Thread，
            // 抛到顶就是整个进程崩（之前 interrupt 打断 sleep 就这么崩过一次）。
            while (statsAlive) {
                try {
                    Thread.sleep(1000)
                } catch (_: InterruptedException) {
                    break
                } catch (_: Throwable) {
                    break
                }
                try {
                    val active = server ?: break
                    val now = System.currentTimeMillis()
                    val elapsed = ((now - lastTick).coerceAtLeast(1)) / 1000.0
                    val fps = ((frames - lastFrames) / elapsed).toInt()
                    val kbps = (((bytes - lastBytes) * 8 / 1000) / elapsed).toInt()
                    lastFrames = frames
                    lastBytes = bytes
                    lastTick = now
                    _state.update { it.copy(fps = fps, kbps = kbps, viewers = active.viewerCount) }
                } catch (_: Throwable) {
                    break
                }
            }
        }, "cw-stats").also { it.isDaemon = true; it.start() }

        return true
    }

    fun requestKeyframe() {
        encoder?.requestKeyframe()
    }

    fun stop() {
        statsAlive = false
        ticker?.interrupt()
        ticker = null

        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null

        encoder?.stop()
        encoder = null
        muxer = null

        server?.stop()
        server = null

        val callback = projectionCallback
        val current = projection
        projectionCallback = null
        if (current != null && callback != null) {
            try {
                current.unregisterCallback(callback)
            } catch (_: Throwable) {
            }
        }
        try {
            current?.stop()
        } catch (_: Throwable) {
        }
        projection = null

        _state.update { it.copy(running = false, viewers = 0, fps = 0, kbps = 0) }
    }
}

package com.carwithin.sender.net

import com.carwithin.sender.mux.FragmentedMp4
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 极简 HTTP + WebSocket 服务端。
 *
 * 一个端口同时干两件事：
 * - `GET /`        返回接收网页（浏览器打开就是播放器）
 * - `GET /stream`  升级成 WebSocket，按 CarWithin 那套协议推流
 *
 * 协议和我做的 iOS / 安卓接收端 App 完全一致，所以那两个 App 不用改就能连：
 * webcodecs 客户端收「tag + 8 字节时间戳 + AVCC 样本」，
 * mse 客户端收「tag2 初始化段 + tag0/1 的 fMP4 分片」。
 */
class StreamServer(
    private val port: Int,
    private val pageHtml: String
) {

    data class Format(
        val codec: String,
        val avcC: ByteArray,
        val width: Int,
        val height: Int,
        val fps: Int
    )

    var onKeyframeRequest: (() -> Unit)? = null

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val clients = CopyOnWriteArrayList<Client>()

    @Volatile
    private var format: Format? = null

    @Volatile
    private var muxer: FragmentedMp4? = null

    @Volatile
    private var initSegment: ByteArray? = null

    @Volatile
    private var running = false

    /**
     * 最近一个 GOP（从关键帧到当前）。新观众连上来时直接重放，
     * 否则屏幕静止时他一个帧都收不到 —— MediaProjection 只在内容变化时出帧。
     */
    private class Sample(val data: ByteArray, val keyframe: Boolean)
    private val gop = ArrayDeque<Sample>()
    private val gopLock = Any()
    private var gopBytes = 0
    private val maxGopBytes = 4 * 1024 * 1024

    val viewerCount: Int
        get() = clients.count { it.ready }

    // ---------------------------------------------------------------- 生命周期

    fun start(): Boolean {
        return try {
            val socket = ServerSocket(port)
            socket.reuseAddress = true
            serverSocket = socket
            running = true
            acceptThread = Thread({ acceptLoop(socket) }, "cw-accept").also {
                it.isDaemon = true
                it.start()
            }
            true
        } catch (t: Throwable) {
            running = false
            false
        }
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: Throwable) {
        }
        serverSocket = null
        for (client in clients) client.close()
        clients.clear()
    }

    /** 编码器就绪 / 分辨率变化时调用。 */
    fun updateFormat(newFormat: Format, newMuxer: FragmentedMp4, newInit: ByteArray) {
        format = newFormat
        muxer = newMuxer
        initSegment = newInit
        for (client in clients) {
            client.wantsInit = true
            if (client.ready) sendFormat(client)
        }
    }

    // ---------------------------------------------------------------- 推流

    fun broadcast(sample: ByteArray, keyframe: Boolean) {
        val current = format ?: return
        val mux = muxer ?: return
        if (clients.isEmpty()) return

        synchronized(gopLock) {
            if (keyframe) {
                gop.clear()
                gopBytes = 0
            }
            gop.addLast(Sample(sample, keyframe))
            gopBytes += sample.size
            while (gopBytes > maxGopBytes && gop.size > 1) {
                gopBytes -= gop.removeFirst().data.size
            }
        }

        val timestampUs = System.nanoTime() / 1000
        val webPacket = ByteArray(9 + sample.size)
        webPacket[0] = if (keyframe) 1 else 0
        for (i in 0 until 8) {
            webPacket[1 + i] = ((timestampUs ushr (56 - 8 * i)) and 0xFF).toByte()
        }
        System.arraycopy(sample, 0, webPacket, 9, sample.size)

        val needsFragment = clients.any { it.ready && it.decoder == "mse" }
        var fragmentPacket: ByteArray? = null
        if (needsFragment) {
            val fragment = mux.nextFragment(sample, keyframe)
            fragmentPacket = ByteArray(1 + fragment.size)
            fragmentPacket[0] = if (keyframe) 1 else 0
            System.arraycopy(fragment, 0, fragmentPacket, 1, fragment.size)
        }

        for (client in clients) {
            if (!client.ready) continue
            if (client.decoder == "mse") {
                val packet = fragmentPacket ?: continue
                val init = initSegment
                if (client.wantsInit && init != null) {
                    val initPacket = ByteArray(1 + init.size)
                    initPacket[0] = 2
                    System.arraycopy(init, 0, initPacket, 1, init.size)
                    client.sendBinary(initPacket, droppable = false)
                    client.wantsInit = false
                }
                client.sendBinary(packet, droppable = !keyframe)
            } else {
                client.sendBinary(webPacket, droppable = !keyframe)
            }
        }

        if (current.fps <= 0) return
    }

    // ---------------------------------------------------------------- 接入

    private fun acceptLoop(socket: ServerSocket) {
        while (running) {
            val client = try {
                socket.accept()
            } catch (t: Throwable) {
                if (running) continue else break
            }
            try {
                client.tcpNoDelay = true
                client.soTimeout = 0
            } catch (_: Throwable) {
            }
            Thread({ handleSocket(client) }, "cw-conn").also {
                it.isDaemon = true
                it.start()
            }
        }
    }

    private fun handleSocket(socket: Socket) {
        try {
            val input = BufferedInputStream(socket.getInputStream())
            val header = readHeader(input) ?: run {
                socket.close()
                return
            }
            val lines = header.split("\r\n")
            val requestLine = lines.firstOrNull() ?: ""
            val headers = HashMap<String, String>()
            for (line in lines.drop(1)) {
                val index = line.indexOf(':')
                if (index <= 0) continue
                headers[line.substring(0, index).trim().lowercase()] =
                    line.substring(index + 1).trim()
            }
            val path = requestLine.split(" ").getOrNull(1)?.substringBefore('?') ?: "/"
            val output = socket.getOutputStream()

            if (path == "/stream") {
                val key = headers["sec-websocket-key"]
                if (key == null) {
                    socket.close()
                    return
                }
                val accept = acceptKey(key)
                output.write(
                    ("HTTP/1.1 101 Switching Protocols\r\n" +
                        "Upgrade: websocket\r\n" +
                        "Connection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray(Charsets.US_ASCII)
                )
                output.flush()

                val client = Client(socket, input, output)
                clients.add(client)
                client.start()
                sendHello(client)
                return
            }

            val body = pageHtml.toByteArray(Charsets.UTF_8)
            output.write(
                ("HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/html; charset=utf-8\r\n" +
                    "Content-Length: ${body.size}\r\n" +
                    "Cache-Control: no-store\r\n" +
                    "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)
            )
            output.write(body)
            output.flush()
            socket.close()
        } catch (_: Throwable) {
            try {
                socket.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun readHeader(input: InputStream): String? {
        val buffer = StringBuilder()
        var last4 = 0
        while (true) {
            val value = input.read()
            if (value < 0) return null
            buffer.append(value.toChar())
            last4 = (last4 shl 8) or value
            if (last4 == 0x0D0A0D0A) break
            if (buffer.length > 8192) return null
        }
        return buffer.toString()
    }

    private fun acceptKey(key: String): String {
        val digest = MessageDigest.getInstance("SHA-1")
            .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII))
        return java.util.Base64.getEncoder().encodeToString(digest)
    }

    private fun sendHello(client: Client) {
        client.sendText(
            JSONObject()
                .put("type", "hello")
                .put("page", "sender-1.0")
                .put("securePort", 0)
                .put("perf", "auto")
                .put("showTouches", false)
                .put("audio", false)
                .toString()
        )
    }

    private fun sendFormat(client: Client) {
        val current = format ?: return
        val json = JSONObject()
            .put("type", "format")
            .put("codec", current.codec)
            .put("name", "H.264")
            .put("width", current.width)
            .put("height", current.height)
            .put("fps", current.fps)
            .put("viewers", viewerCount)
            .put("duration", 1000)
            .put("timescale", current.fps * 1000)
            .put("page", "sender-1.0")
            .put("decoder", client.decoder)
        if (client.decoder != "mse") {
            json.put("description", java.util.Base64.getEncoder().encodeToString(current.avcC))
        }
        client.sendText(json.toString())
        client.wantsInit = true
        onKeyframeRequest?.invoke()
    }

    /**
     * 把缓存的 GOP 重放给刚连上的观众。
     *
     * MSE 客户端要用**新的 muxer**（序号和时间轴从 0 起，它自己的 SourceBuffer 是干净的）；
     * webcodecs 客户端只要按顺序补上样本和时间戳。
     */
    private fun replayGop(client: Client) {
        val current = format ?: return
        val snapshot = synchronized(gopLock) { gop.toList() }
        if (snapshot.isEmpty()) return

        if (client.decoder == "mse") {
            val mux = FragmentedMp4(current.width, current.height, current.avcC, current.fps)
            val initPacket = ByteArray(1 + mux.initSegment.size)
            initPacket[0] = 2
            System.arraycopy(mux.initSegment, 0, initPacket, 1, mux.initSegment.size)
            client.sendBinary(initPacket, droppable = false)
            for (item in snapshot) {
                val fragment = mux.nextFragment(item.data, item.keyframe)
                val packet = ByteArray(1 + fragment.size)
                packet[0] = if (item.keyframe) 1 else 0
                System.arraycopy(fragment, 0, packet, 1, fragment.size)
                client.sendBinary(packet, droppable = false)
            }
            client.wantsInit = false
        } else {
            var timestampUs = System.nanoTime() / 1000 - snapshot.size * 33_000L
            for (item in snapshot) {
                val packet = ByteArray(9 + item.data.size)
                packet[0] = if (item.keyframe) 1 else 0
                for (i in 0 until 8) {
                    packet[1 + i] = ((timestampUs ushr (56 - 8 * i)) and 0xFF).toByte()
                }
                System.arraycopy(item.data, 0, packet, 9, item.data.size)
                client.sendBinary(packet, droppable = false)
                timestampUs += 33_000L
            }
        }
    }

    // ---------------------------------------------------------------- 客户端

    private inner class Client(
        private val socket: Socket,
        private val input: BufferedInputStream,
        private val output: OutputStream
    ) {

        private val queue = ArrayBlockingQueue<ByteArray>(400)

        @Volatile
        var ready = false

        @Volatile
        var wantsInit = true

        @Volatile
        var decoder = "webcodecs"

        @Volatile
        private var closed = false

        fun start() {
            Thread({ writeLoop() }, "cw-writer").also {
                it.isDaemon = true
                it.start()
            }
            Thread({ readLoop() }, "cw-reader").also {
                it.isDaemon = true
                it.start()
            }
        }

        fun sendText(text: String) {
            enqueue(frame(0x1, text.toByteArray(Charsets.UTF_8)), droppable = false)
        }

        fun sendBinary(payload: ByteArray, droppable: Boolean) {
            enqueue(frame(0x2, payload), droppable)
        }

        private fun enqueue(bytes: ByteArray, droppable: Boolean) {
            if (closed) return
            if (queue.offer(bytes)) return
            if (droppable) return
            // 关键帧/控制帧：清掉积压，保这一次
            queue.clear()
            queue.offer(bytes)
        }

        fun close() {
            closed = true
            try {
                socket.close()
            } catch (_: Throwable) {
            }
            clients.remove(this)
        }

        private fun writeLoop() {
            try {
                while (!closed) {
                    val bytes = queue.poll(1, java.util.concurrent.TimeUnit.SECONDS) ?: continue
                    output.write(bytes)
                    output.flush()
                }
            } catch (_: Throwable) {
            }
            close()
        }

        private fun readLoop() {
            try {
                while (!closed) {
                    val frameData = readFrame() ?: break
                    when (frameData.first) {
                        0x1 -> handleText(String(frameData.second, Charsets.UTF_8))
                        0x8 -> break
                        0x9 -> enqueue(frame(0xA, frameData.second), droppable = true)
                        else -> {}
                    }
                }
            } catch (_: Throwable) {
            }
            close()
        }

        private fun handleText(text: String) {
            val json = try {
                JSONObject(text)
            } catch (_: Throwable) {
                return
            }
            when (json.optString("type")) {
                "ready" -> {
                    decoder = if (json.optString("decoder") == "mse") "mse" else "webcodecs"
                    ready = true
                    wantsInit = true
                    sendText(JSONObject().put("type", "status").put("text", "已连接，正在发送画面").toString())
                    if (format != null) {
                        sendFormat(this)
                        replayGop(this)
                    }
                    onKeyframeRequest?.invoke()
                }

                "ping" -> {
                    val reply = JSONObject()
                        .put("type", "pong")
                        .put("s", System.nanoTime() / 1000.0)
                    if (json.has("t0")) reply.put("t0", json.optDouble("t0"))
                    sendText(reply.toString())
                }

                "keyframe" -> onKeyframeRequest?.invoke()
                else -> {}
            }
        }

        private fun readFrame(): Pair<Int, ByteArray>? {
            val first = input.read()
            if (first < 0) return null
            val second = input.read()
            if (second < 0) return null
            val opcode = first and 0x0F
            val masked = second and 0x80 != 0
            var length = (second and 0x7F).toLong()
            if (length == 126L) {
                length = ((input.read() shl 8) or input.read()).toLong()
            } else if (length == 127L) {
                length = 0
                for (i in 0 until 8) length = (length shl 8) or input.read().toLong()
            }
            if (length < 0 || length > 1 shl 20) return null

            val mask = if (masked) {
                val key = ByteArray(4)
                if (readFully(key, 4) != 4) return null
                key
            } else {
                null
            }
            val payload = ByteArray(length.toInt())
            if (readFully(payload, payload.size) != payload.size) return null
            if (mask != null) {
                for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            }
            return opcode to payload
        }

        private fun readFully(target: ByteArray, length: Int): Int {
            var read = 0
            while (read < length) {
                val count = input.read(target, read, length - read)
                if (count <= 0) return read
                read += count
            }
            return read
        }
    }

    private fun frame(opcode: Int, payload: ByteArray): ByteArray {
        val header: ByteArray = when {
            payload.size < 126 -> byteArrayOf((0x80 or opcode).toByte(), payload.size.toByte())
            payload.size <= 0xFFFF -> byteArrayOf(
                (0x80 or opcode).toByte(),
                126.toByte(),
                (payload.size ushr 8).toByte(),
                payload.size.toByte()
            )
            else -> {
                val bytes = ByteArray(10)
                bytes[0] = (0x80 or opcode).toByte()
                bytes[1] = 127.toByte()
                val length = payload.size.toLong()
                for (i in 0 until 8) {
                    bytes[2 + i] = ((length ushr (56 - 8 * i)) and 0xFF).toByte()
                }
                bytes
            }
        }
        val out = ByteArray(header.size + payload.size)
        System.arraycopy(header, 0, out, 0, header.size)
        System.arraycopy(payload, 0, out, header.size, payload.size)
        return out
    }
}

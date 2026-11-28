package com.carwithin.sender

import com.carwithin.sender.mux.FragmentedMp4
import com.carwithin.sender.net.StreamServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket

/**
 * 真跑一遍 HTTP 升级 + WebSocket 收发。
 *
 * 这个测试不碰 Android SDK（服务端只用 java.net / java.util.Base64 / org.json），
 * 所以能在电脑上直接验证：握手 accept 值、掩码帧解码、ready 处理、format 下发、二进制推流。
 */
class StreamServerTest {

    private val port = 19888

    @Test
    fun handshakeAndStreaming() {
        val server = StreamServer(port, "<html>ok</html>")
        assertTrue("端口应能监听", server.start())

        val avcC = byteArrayOf(
            1, 0x64, 0x00, 0x28, 0xFF.toByte(), 0xE1.toByte(), 0x00, 0x04,
            0x67, 0x64, 0x00, 0x28, 0x01, 0x00, 0x02, 0x68, 0xEE.toByte()
        )
        val mux = FragmentedMp4(640, 360, avcC, 30)
        server.updateFormat(
            StreamServer.Format("avc1.640028", avcC, 640, 360, 30),
            mux,
            mux.initSegment
        )

        try {
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 4000
                val output = socket.getOutputStream()
                val input = socket.getInputStream()

                // 标准 RFC 6455 示例 key，accept 值可以硬编码校验
                output.write(
                    ("GET /stream HTTP/1.1\r\n" +
                        "Host: 127.0.0.1\r\n" +
                        "Upgrade: websocket\r\n" +
                        "Connection: Upgrade\r\n" +
                        "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" +
                        "Sec-WebSocket-Version: 13\r\n\r\n").toByteArray()
                )
                output.flush()

                val header = readHeader(input)
                assertTrue("应返回 101：$header", header.contains("101 Switching Protocols"))
                assertTrue(
                    "accept 值应为标准值：$header",
                    header.contains("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=")
                )

                // hello
                val hello = readFrame(input)
                assertEquals(0x1, hello.first)
                assertTrue(String(hello.second).contains("\"type\":\"hello\""))

                // ready → status + format
                sendText(output, """{"type":"ready","decoder":"webcodecs","viewer":"t","audioClock":false}""")
                val status = readFrame(input)
                assertTrue(String(status.second).contains("\"type\":\"status\""))
                val format = readFrame(input)
                val formatText = String(format.second)
                assertTrue("format 应带编码串：$formatText", formatText.contains("avc1.640028"))
                assertTrue("webcodecs 客户端应收到 avcC：$formatText", formatText.contains("description"))

                // 推一帧，客户端应收到 [1][8字节时间戳][样本]
                val sample = ByteArray(48) { it.toByte() }
                server.broadcast(sample, true)
                val binary = readFrame(input)
                assertEquals("二进制帧 opcode", 0x2, binary.first)
                assertEquals("tag 应为关键帧", 1, binary.second[0].toInt())
                assertEquals("载荷长度 = 9 + 样本", 9 + sample.size, binary.second.size)
                assertArrayEquals(sample, binary.second.copyOfRange(9, binary.second.size))

                // 分片帧再发一次，tag 应为 0
                server.broadcast(sample, false)
                val delta = readFrame(input)
                assertEquals(0, delta.second[0].toInt())
            }
        } finally {
            server.stop()
        }
    }

    // ---------------------------------------------------------------- 工具

    private fun readHeader(input: InputStream): String {
        val builder = StringBuilder()
        var last = 0
        while (true) {
            val value = input.read()
            if (value < 0) break
            builder.append(value.toChar())
            last = (last shl 8) or value
            if (last == 0x0D0A0D0A) break
        }
        return builder.toString()
    }

    private fun sendText(output: OutputStream, text: String) {
        val payload = text.toByteArray()
        val mask = byteArrayOf(0x12, 0x34, 0x56, 0x78)
        val header = if (payload.size < 126) {
            byteArrayOf(0x81.toByte(), (0x80 or payload.size).toByte())
        } else {
            byteArrayOf(0x81.toByte(), (0x80 or 126).toByte(), (payload.size ushr 8).toByte(), payload.size.toByte())
        }
        val masked = ByteArray(payload.size) { i -> (payload[i].toInt() xor mask[i and 3].toInt()).toByte() }
        output.write(header)
        output.write(mask)
        output.write(masked)
        output.flush()
    }

    private fun readFrame(input: InputStream): Pair<Int, ByteArray> {
        val first = input.read()
        val second = input.read()
        assertTrue("连接被关闭", first >= 0 && second >= 0)
        val opcode = first and 0x0F
        var length = (second and 0x7F).toLong()
        if (length == 126L) {
            length = ((input.read() shl 8) or input.read()).toLong()
        } else if (length == 127L) {
            var value = 0L
            for (i in 0 until 8) value = (value shl 8) or input.read().toLong()
            length = value
        }
        val payload = ByteArray(length.toInt())
        var read = 0
        while (read < payload.size) {
            val count = input.read(payload, read, payload.size - read)
            if (count <= 0) break
            read += count
        }
        return opcode to payload
    }

    private fun assertArrayEquals(expected: ByteArray, actual: ByteArray) {
        assertEquals("长度不一致", expected.size, actual.size)
        for (i in expected.indices) {
            assertEquals("第 $i 字节不一致", expected[i], actual[i])
        }
    }
}

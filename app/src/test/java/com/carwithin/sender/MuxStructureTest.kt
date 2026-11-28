package com.carwithin.sender

import com.carwithin.sender.mux.Avc
import com.carwithin.sender.mux.FragmentedMp4
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 不依赖设备，直接把 fMP4 字节流 dump 出来，方便用外部工具核对盒子结构。
 * 真正的断言在 build/mux-check 之后由脚本完成，这里只保证能生成文件。
 */
class MuxStructureTest {

    @Test
    fun dumpFragmentedMp4() {
        val sps = byteArrayOf(0x67, 0x64, 0x00, 0x28, 0xAC.toByte(), 0xD9.toByte(), 0x40, 0x78)
        val pps = byteArrayOf(0x68, 0xEB.toByte(), 0xE3.toByte(), 0xCB.toByte(), 0x22, 0xC0.toByte())
        val avcC = Avc.buildAvcC(sps, pps)
        assertTrue(avcC.size > 8)

        val mux = FragmentedMp4(1280, 720, avcC, 30)
        val key = ByteArray(600) { (it % 251).toByte() }
        val delta = ByteArray(260) { (it % 241).toByte() }

        val out = File("build/mux-check.mp4")
        out.parentFile?.mkdirs()
        out.writeBytes(
            mux.initSegment +
                mux.nextFragment(key, true) +
                mux.nextFragment(delta, false)
        )
        assertTrue(out.length() > 700)
    }
}

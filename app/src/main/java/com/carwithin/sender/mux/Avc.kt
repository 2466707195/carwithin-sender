package com.carwithin.sender.mux

import java.io.ByteArrayOutputStream

/**
 * H.264 码流工具：Annex-B 拆 NAL、转 AVCC（4 字节长度前缀）、生成 avcC。
 *
 * 两套接收端要的东西不一样：
 * - 原生接收端（我做的 iOS/Android App）要 AVCC 样本 + avcC 描述；
 * - 浏览器走 MSE，要完整的 fMP4 分段（见 [FragmentedMp4]），样本同样是 AVCC。
 * 所以编码器吐出来的 Annex-B 统一先拆成 NAL，后面两种封装都从这里出发。
 */
object Avc {

    class Nal(val type: Int, val data: ByteArray)

    /** 从 Annex-B 码流里切出所有 NAL（去掉起始码）。 */
    fun splitAnnexB(data: ByteArray): List<Nal> {
        val units = ArrayList<Nal>()
        var index = 0
        var start = -1

        while (index + 3 <= data.size) {
            val isThreeByte = data[index] == 0.toByte() &&
                data[index + 1] == 0.toByte() &&
                data[index + 2] == 1.toByte()
            val isFourByte = index + 4 <= data.size &&
                data[index] == 0.toByte() &&
                data[index + 1] == 0.toByte() &&
                data[index + 2] == 0.toByte() &&
                data[index + 3] == 1.toByte()

            if (isThreeByte || isFourByte) {
                val headerLength = if (isFourByte) 4 else 3
                if (start >= 0) {
                    val end = trimTrailingZeros(data, start, index)
                    if (end > start) {
                        units.add(Nal(data[start].toInt() and 0x1F, data.copyOfRange(start, end)))
                    }
                }
                start = index + headerLength
                index += headerLength
            } else {
                index++
            }
        }

        if (start >= 0 && start < data.size) {
            val end = trimTrailingZeros(data, start, data.size)
            if (end > start) {
                units.add(Nal(data[start].toInt() and 0x1F, data.copyOfRange(start, end)))
            }
        }
        return units
    }

    private fun trimTrailingZeros(data: ByteArray, start: Int, end: Int): Int {
        var last = end
        while (last > start && data[last - 1] == 0.toByte()) last--
        return last
    }

    /** 4 字节大端长度前缀，和 CarWithin 推给接收端的格式一致。 */
    fun toAvcc(units: List<Nal>): ByteArray {
        val total = units.sumOf { it.data.size + 4 }
        val out = ByteArray(total)
        var cursor = 0
        for (unit in units) {
            val length = unit.data.size
            out[cursor] = (length ushr 24).toByte()
            out[cursor + 1] = (length ushr 16).toByte()
            out[cursor + 2] = (length ushr 8).toByte()
            out[cursor + 3] = length.toByte()
            cursor += 4
            System.arraycopy(unit.data, 0, out, cursor, length)
            cursor += length
        }
        return out
    }

    /** RFC 6381 编码串，例如 avc1.640028。 */
    fun codecString(sps: ByteArray): String {
        if (sps.size < 4) return "avc1.42E01E"
        return String.format(
            "avc1.%02X%02X%02X",
            sps[1].toInt() and 0xFF,
            sps[2].toInt() and 0xFF,
            sps[3].toInt() and 0xFF
        )
    }

    /** avcC 解码配置记录（接收端和 fMP4 的 avc1 都用它）。 */
    fun buildAvcC(sps: ByteArray, pps: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(sps.size + pps.size + 16)
        out.write(1)
        out.write(sps[1].toInt() and 0xFF)
        out.write(sps[2].toInt() and 0xFF)
        out.write(sps[3].toInt() and 0xFF)
        out.write(0xFF) // reserved(6) + lengthSizeMinusOne = 3
        out.write(0xE1) // reserved(3) + numOfSequenceParameterSets = 1
        out.write((sps.size ushr 8) and 0xFF)
        out.write(sps.size and 0xFF)
        out.write(sps)
        out.write(1) // numOfPictureParameterSets
        out.write((pps.size ushr 8) and 0xFF)
        out.write(pps.size and 0xFF)
        out.write(pps)
        return out.toByteArray()
    }
}

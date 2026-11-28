package com.carwithin.sender.mux

import java.io.ByteArrayOutputStream

/**
 * 极简 fMP4（分片 MP4）封装。
 *
 * 浏览器走 `MediaSource` 只能用 MP4，而编码器给我的是裸 H.264 Annex-B，
 * 所以这里做两件事：
 *   1. 生成一次 init 段（ftyp + moov，带 avcC）；
 *   2. 每帧生成一个 moof + mdat 分段，浏览器 append 上去就能播。
 *
 * 刻意只支持「一帧一分片、单轨道、无 B 帧」这种直播场景，不追求通用。
 */
class FragmentedMp4(
    private val width: Int,
    private val height: Int,
    private val avcC: ByteArray,
    private val fps: Int,
    private val timescale: Int = 90_000
) {

    private val sampleDuration: Int = (timescale / fps.coerceAtLeast(1)).coerceAtLeast(1)
    private var sequence = 0L
    private var decodeTime = 0L

    val initSegment: ByteArray = buildInitSegment()

    /** @param sample 长度前缀的 AVCC 样本 */
    fun nextFragment(sample: ByteArray, keyframe: Boolean): ByteArray {
        val moof = buildMoof(sample.size, keyframe, dataOffset = 0)
        val withOffset = buildMoof(sample.size, keyframe, dataOffset = moof.size + 8)
        sequence++
        decodeTime += sampleDuration.toLong()

        val mdatBody = sample
        val mdat = box("mdat", mdatBody)
        val out = ByteArray(withOffset.size + mdat.size)
        System.arraycopy(withOffset, 0, out, 0, withOffset.size)
        System.arraycopy(mdat, 0, out, withOffset.size, mdat.size)
        return out
    }

    // ---------------------------------------------------------------- init

    private fun buildInitSegment(): ByteArray {
        val ftyp = box(
            "ftyp",
            byteArrayOf(
                'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
                0, 0, 2, 0,
                'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
                'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), '2'.code.toByte(),
                'a'.code.toByte(), 'v'.code.toByte(), 'c'.code.toByte(), '1'.code.toByte(),
                'm'.code.toByte(), 'p'.code.toByte(), '4'.code.toByte(), '1'.code.toByte()
            )
        )
        val moov = box(
            "moov",
            concat(mvhd(), trak(), mvex())
        )
        return concat(ftyp, moov)
    }

    private fun mvhd(): ByteArray {
        val b = ByteArrayOutputStream()
        u32(b, 0); u32(b, 0)          // creation, modification
        u32(b, 1000); u32(b, 0)       // timescale, duration
        u32(b, 0x00010000)            // rate 1.0
        u16(b, 0x0100); u16(b, 0)     // volume 1.0, reserved
        u32(b, 0); u32(b, 0)          // reserved
        matrix(b)
        for (i in 0 until 6) u32(b, 0) // pre_defined
        u32(b, 2)                      // next_track_ID
        return fullBox("mvhd", 0, 0, b.toByteArray())
    }

    private fun trak(): ByteArray {
        return box("trak", concat(tkhd(), mdia()))
    }

    private fun tkhd(): ByteArray {
        val b = ByteArrayOutputStream()
        u32(b, 0); u32(b, 0)          // creation, modification
        u32(b, 1); u32(b, 0)          // track_ID, reserved
        u32(b, 0)                      // duration
        u32(b, 0); u32(b, 0)          // reserved
        u16(b, 0); u16(b, 0)          // layer, alternate_group
        u16(b, 0); u16(b, 0)          // volume, reserved
        matrix(b)
        u32(b, width shl 16)
        u32(b, height shl 16)
        return fullBox("tkhd", 0, 0x000007, b.toByteArray())
    }

    private fun mdia(): ByteArray = box("mdia", concat(mdhd(), hdlr(), minf()))

    private fun mdhd(): ByteArray {
        val b = ByteArrayOutputStream()
        u32(b, 0); u32(b, 0)
        u32(b, timescale); u32(b, 0)
        u16(b, 0x55C4)   // language 'und'
        u16(b, 0)
        return fullBox("mdhd", 0, 0, b.toByteArray())
    }

    private fun hdlr(): ByteArray {
        val b = ByteArrayOutputStream()
        u32(b, 0)
        b.write("vide".toByteArray(Charsets.US_ASCII))
        u32(b, 0); u32(b, 0); u32(b, 0)
        b.write("VideoHandler".toByteArray(Charsets.US_ASCII))
        b.write(0)
        return fullBox("hdlr", 0, 0, b.toByteArray())
    }

    private fun minf(): ByteArray = box("minf", concat(vmhd(), dinf(), stbl()))

    private fun vmhd(): ByteArray {
        val b = ByteArrayOutputStream()
        u16(b, 0); u16(b, 0); u16(b, 0)
        return fullBox("vmhd", 0, 1, b.toByteArray())
    }

    private fun dinf(): ByteArray {
        val url = fullBox("url ", 0, 1, ByteArray(0))
        val dref = fullBox("dref", 0, 0, concat(u32Bytes(1), url))
        return box("dinf", dref)
    }

    private fun stbl(): ByteArray = box("stbl", concat(stsd(), stts(), stsc(), stsz(), stco()))

    private fun stsd(): ByteArray {
        val avc1 = avc1()
        return fullBox("stsd", 0, 0, concat(u32Bytes(1), avc1))
    }

    private fun avc1(): ByteArray {
        val b = ByteArrayOutputStream()
        for (i in 0 until 6) b.write(0)   // reserved
        u16(b, 1)                          // data_reference_index
        u16(b, 0); u16(b, 0)               // pre_defined, reserved
        for (i in 0 until 3) u32(b, 0)     // pre_defined
        u16(b, width); u16(b, height)
        u32(b, 0x00480000); u32(b, 0x00480000)
        u32(b, 0)
        u16(b, 1)                          // frame_count
        for (i in 0 until 32) b.write(0)   // compressorname
        u16(b, 0x0018)
        u16(b, 0xFFFF)
        b.write(box("avcC", avcC))
        return box("avc1", b.toByteArray())
    }

    private fun stts(): ByteArray = fullBox("stts", 0, 0, u32Bytes(0))
    private fun stsc(): ByteArray = fullBox("stsc", 0, 0, u32Bytes(0))

    private fun stsz(): ByteArray {
        val b = ByteArrayOutputStream()
        u32(b, 0); u32(b, 0)
        return fullBox("stsz", 0, 0, b.toByteArray())
    }

    private fun stco(): ByteArray = fullBox("stco", 0, 0, u32Bytes(0))

    private fun mvex(): ByteArray {
        val b = ByteArrayOutputStream()
        u32(b, 1)  // track_ID
        u32(b, 1)  // default_sample_description_index
        u32(b, 0)  // default_sample_duration
        u32(b, 0)  // default_sample_size
        u32(b, 0)  // default_sample_flags
        return box("mvex", fullBox("trex", 0, 0, b.toByteArray()))
    }

    // ---------------------------------------------------------------- 分片

    private fun buildMoof(sampleSize: Int, keyframe: Boolean, dataOffset: Int): ByteArray {
        val mfhd = fullBox("mfhd", 0, 0, u32Bytes(sequence.toInt()))

        val tfhdBody = ByteArrayOutputStream()
        u32(tfhdBody, 1)   // track_ID
        val tfhd = fullBox("tfhd", 0, 0x020000, tfhdBody.toByteArray()) // default-base-is-moof

        val tfdtBody = ByteArrayOutputStream()
        u64(tfdtBody, decodeTime)
        val tfdt = fullBox("tfdt", 1, 0, tfdtBody.toByteArray())

        val trunBody = ByteArrayOutputStream()
        u32(trunBody, 1)                    // sample_count
        u32(trunBody, dataOffset.toLong())  // data_offset
        u32(trunBody, sampleDuration.toLong())
        u32(trunBody, sampleSize.toLong())
        u32(trunBody, if (keyframe) 0x02000000 else 0x01010000)
        val trun = fullBox("trun", 0, 0x000701, trunBody.toByteArray())

        val traf = box("traf", concat(tfhd, tfdt, trun))
        return box("moof", concat(mfhd, traf))
    }

    // ---------------------------------------------------------------- 工具

    private fun box(type: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(payload.size + 8)
        u32(out, (payload.size + 8).toLong())
        out.write(type.toByteArray(Charsets.US_ASCII))
        out.write(payload)
        return out.toByteArray()
    }

    private fun fullBox(type: String, version: Int, flags: Int, payload: ByteArray): ByteArray {
        val body = ByteArrayOutputStream(payload.size + 4)
        body.write(version)
        body.write((flags ushr 16) and 0xFF)
        body.write((flags ushr 8) and 0xFF)
        body.write(flags and 0xFF)
        body.write(payload)
        return box(type, body.toByteArray())
    }

    private fun matrix(out: ByteArrayOutputStream) {
        u32(out, 0x00010000); u32(out, 0); u32(out, 0)
        u32(out, 0); u32(out, 0x00010000); u32(out, 0)
        u32(out, 0); u32(out, 0); u32(out, 0x40000000)
    }

    private fun u32Bytes(value: Int): ByteArray {
        val b = ByteArrayOutputStream(4)
        u32(b, value.toLong() and 0xFFFFFFFFL)
        return b.toByteArray()
    }

    private fun u16(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun u32(out: ByteArrayOutputStream, value: Int) {
        u32(out, value.toLong() and 0xFFFFFFFFL)
    }

    private fun u32(out: ByteArrayOutputStream, value: Long) {
        out.write(((value ushr 24) and 0xFF).toInt())
        out.write(((value ushr 16) and 0xFF).toInt())
        out.write(((value ushr 8) and 0xFF).toInt())
        out.write((value and 0xFF).toInt())
    }

    private fun u64(out: ByteArrayOutputStream, value: Long) {
        u32(out, (value ushr 32) and 0xFFFFFFFFL)
        u32(out, value and 0xFFFFFFFFL)
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val total = parts.sumOf { it.size }
        val out = ByteArray(total)
        var cursor = 0
        for (part in parts) {
            System.arraycopy(part, 0, out, cursor, part.size)
            cursor += part.size
        }
        return out
    }
}

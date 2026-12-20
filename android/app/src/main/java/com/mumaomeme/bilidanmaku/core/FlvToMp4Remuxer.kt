package com.mumaomeme.bilidanmaku.core

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Copies FLV access units verbatim into an ISO BMFF file. Only sample tables are retained. */
object FlvToMp4Remuxer {
    private const val BUFFER_SIZE = 64 * 1024
    private const val MOVIE_SCALE = 1_000L
    private const val MAX_CONFIG_SIZE = 64 * 1024
    private const val UINT32_MAX = 0xffff_ffffL
    private val fileLock = Any()

    fun remux(
        source: File,
        outDir: File = source.absoluteFile.parentFile!!,
        onProgress: ((Float) -> Unit)? = null,
    ): File = write(source, outDir, onProgress, null)

    data class Cut(val file: File, val startMs: Long, val endMs: Long)
    private data class Window(val first: Int, val last: Int, val origin: Long, val end: Long,
                              var frame: Int = 0)

    // First pass skips payloads. Index in decode order so reference frames needed by
    // trailing B pictures survive even when their own PTS lies after the out point.
    fun clip(source: File, outDir: File, startMs: Long, endMs: Long): Cut {
        require(startMs >= 0 && startMs < endMs)
        val video = Track(true)
        val audio = Track(false)
        readFlv(source, null, video, audio, null, scanEndMs = endMs)
        require(video.count > 0) { "视频为空" }
        val base = minOf(video.presentationStartMs(0),
            if (audio.count > 0) audio.firstDts else Long.MAX_VALUE)
        video.finish(base)
        val end = minOf(endMs, video.delayMs + video.durationMs)
        require(startMs < end) { "切片起点超出视频时长" }
        var first = -1
        var last = -1
        var origin = 0L
        var dts = video.firstDts
        for (i in 0 until video.count) {
            val pts = dts + video.rawOffset(i)
            if (video.sync(i) && (first < 0 || pts - base <= startMs)) {
                first = i
                origin = pts
            }
            if (pts - base < end) last = i
            dts += video.duration(i).toLong() and UINT32_MAX
        }
        require(first >= 0 && last >= first && origin - base < end) { "窗口内无可用关键帧" }
        val window = Window(first, last, origin, base + end)
        return Cut(write(source, outDir, null, window), origin - base, end)
    }

    // Ring fragments retain absolute DTS. Reuse both sample tables across fragment headers.
    internal fun merge(lease: ReplayRing.Lease, outDir: File, stem: String): File =
        write(File(outDir,"$stem.flv"),outDir,null,null,lease.files)

    private fun write(source: File, outDir: File, onProgress: ((Float) -> Unit)?, window: Window?,
                      fragments: List<Pair<File,Long>>? = null): File {
        require(source.extension.equals("flv", ignoreCase = true)) { "需要 FLV 视频文件" }
        if (fragments == null && !source.isFile) throw IOException("FLV 文件不存在：${source.name}")
        if (!outDir.isDirectory && !outDir.mkdirs() && !outDir.isDirectory) {
            throw IOException("无法创建 MP4 保存目录")
        }
        val (target, staging) = reserveOutput(source, outDir)
        try {
            val video = Track(isVideo = true)
            val audio = Track(isVideo = false)
            val patches = mutableListOf<Pair<Long, Long>>()
            val ftypSize: Long
            val moovStart: Long
            staging.outputStream().buffered(BUFFER_SIZE).use { buffer ->
                val out = Mp4Writer(buffer, patches)
                // The selected video brand is patched once the FLV sequence header is known.
                out.box("ftyp") {
                    fourCc("isom")
                    int(512)
                    fourCc("isom")
                    fourCc("iso2")
                    fourCc("avc1")
                    fourCc("mp41")
                }
                ftypSize = out.position
                out.int(1)
                out.fourCc("mdat")
                out.long(0)
                if (fragments == null) readFlv(source, out, video, audio, onProgress, window)
                else for ((file,size) in fragments) readFlv(file,out,video,audio,null,length=size)
                if (video.config == null || video.count == 0) throw IOException("FLV 缺少有效视频配置或视频帧")
                if (video.syncCount == 0) throw IOException("FLV 缺少可用于播放的视频关键帧")
                val tracks = listOf(video, audio).filter { it.count > 0 }
                val baseDts = tracks.minOf { it.firstDts }
                // Edits align the first visible sample of each track to the shared movie clock.
                val presentationStart = tracks.minOf { it.presentationStartMs(baseDts) }
                tracks.forEach {
                    it.finish(window?.origin ?: (baseDts + presentationStart))
                    if (window != null) it.editLimit = window.end - window.origin - it.delayMs
                }
                moovStart = out.position
                out.writeMovie(tracks)
                out.flush()
            }
            RandomAccessFile(staging, "rw").use { raf ->
                for ((offset, size) in patches) {
                    raf.seek(offset)
                    raf.writeInt(size.toInt())
                }
                raf.seek(24) // Video compatible brand in ftyp.
                raf.writeBytes(video.codec)
                raf.seek(ftypSize + 8)
                raf.writeLong(moovStart - ftypSize)
                raf.fd.sync()
                raf.seek(moovStart)
                val moovSize = raf.readInt().toLong() and UINT32_MAX
                if (raf.readInt() != 0x6d6f6f76 || moovSize < 8 ||
                    moovStart + moovSize != raf.length() || raf.length() <= 64
                ) throw IOException("MP4 文件结构校验失败")
            }
            synchronized(fileLock) {
                if (target.exists()) throw IOException("目标 MP4 文件已存在")
                Files.move(staging.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            }
            runCatching { onProgress?.invoke(1f) }
            return target
        } finally {
            Files.deleteIfExists(staging.toPath())
        }
    }

    private fun reserveOutput(source: File, outDir: File): Pair<File, File> = synchronized(fileLock) {
        for (index in 1..Int.MAX_VALUE) {
            val suffix = if (index == 1) "" else "_$index"
            val stem = DanmakuParser.truncateUtf8Bytes(source.nameWithoutExtension, 240 - suffix.length)
            val candidate = File(outDir, "$stem$suffix.mp4")
            val temp = File(outDir, "${candidate.name}.remuxing")
            if (!candidate.exists() && temp.createNewFile()) return@synchronized candidate to temp
        }
        throw IOException("无法分配唯一的 MP4 文件名")
    }

    private fun readFlv(
        source: File,
        out: Mp4Writer?,
        video: Track,
        audio: Track,
        onProgress: ((Float) -> Unit)?,
        window: Window? = null,
        scanEndMs: Long? = null,
        length: Long = source.length(),
    ) {
        val copyBuffer = ByteArray(BUFFER_SIZE)
        DataInputStream(BufferedInputStream(source.inputStream(), BUFFER_SIZE)).use { input ->
            if (length < 13 || input.readInt() != 0x464c5601) throw IOException("FLV 文件头无效")
            input.readUnsignedByte() // Audio/video flags.
            val headerSize = input.readInt()
            if (headerSize !in 9..65_536 || headerSize + 4L > length) throw IOException("FLV 头长度无效")
            input.skipBytes(headerSize - 9)
            if (input.readInt() != 0) throw IOException("FLV 首个 PreviousTagSize 无效")
            var position = headerSize + 4L
            var lastProgress = 0
            onProgress?.invoke(0f)
            while (position < length) {
                if (length - position < 15) throw IOException("FLV 标签不完整（位置 $position）")
                val type = input.readUnsignedByte()
                val size = input.u24()
                val lowTime = input.u24()
                val dts = (input.readUnsignedByte().toLong() shl 24) or lowTime.toLong()
                if (input.u24() != 0 || position + 15 + size > length) {
                    throw IOException("FLV 标签长度或流 ID 无效（位置 $position）")
                }
                val tag = Tag(input, size)
                when (type) {
                    9 -> readVideo(tag, video, out, copyBuffer, dts, window)
                    8 -> readAudio(tag, audio, out, copyBuffer, dts, window)
                    18 -> if (size <= 256 * 1024) readMetadata(tag.bytes(), video)
                    40, 41 -> throw IOException("暂不支持加密 FLV 音视频标签")
                }
                tag.skip()
                if (input.readInt() != 11 + size) throw IOException("FLV 标签校验失败（位置 $position）")
                position += 15 + size
                // Avoid scanning hours of unrelated media beyond a short selection.
                // Index up to a subsequent random access point, keeping reordered frames.
                if (scanEndMs != null && type == 9 && video.count > 1 && video.sync(video.count-1) &&
                    dts - video.presentationStartMs(0) > scanEndMs + 2000) break
                if (window != null && window.frame > window.last && dts > window.end + 2000) break
                val percent = (position * 99 / length).toInt()
                if (onProgress != null && percent > lastProgress) {
                    lastProgress = percent
                    onProgress(percent / 100f)
                }
            }
        }
    }

    private fun readVideo(tag: Tag, track: Track, out: Mp4Writer?, buffer: ByteArray, dts: Long, window: Window?) {
        val flags = tag.byte()
        val enhanced = flags and 0x80 != 0
        val frameType = (flags ushr 4) and 7
        if (frameType == 5) return // Video info/command frame.
        val codec: String
        val packet: Int
        val cto: Int
        if (enhanced) {
            packet = flags and 15
            // SequenceEnd, metadata and MPEG-2 TS sequence packets carry no access unit.
            if (packet == 2 || packet == 4 || packet == 5) return
            if (packet !in 0..3) throw IOException("不支持的 Enhanced FLV 视频包：$packet")
            codec = tag.fourCc()
            cto = if (packet == 1) tag.signed24() else 0
        } else {
            codec = when (flags and 15) {
                7 -> "avc1"
                12 -> "hvc1"
                else -> throw IOException("不支持的 FLV 视频编码：${flags and 15}")
            }
            packet = tag.byte()
            cto = tag.signed24()
            if (packet == 2) return
            if (packet !in 0..1) throw IOException("不支持的 FLV 视频包：$packet")
        }
        if (codec != "avc1" && codec != "hvc1") throw IOException("不支持的 FLV 视频编码：$codec")
        if (packet == 0) {
            val config = tag.configBytes()
            val previous = track.config
            if (previous != null && track.codec == codec && previous.contentEquals(config)) return
            if (previous != null) throw IOException("录制中途变更了视频编码配置")
            track.nalLengthBytes = try {
                videoConfig(codec, config, track)
            } catch (err: EOFException) {
                throw IOException("$codec 解码配置不完整", err)
            }
            track.codec = codec
            track.config = config
            return
        }
        if (track.config == null || track.codec != codec) throw IOException("视频帧缺少匹配的解码配置")
        val size = tag.remaining
        if (size == 0) throw IOException("FLV 视频帧为空")
        if (window != null && window.frame++ !in window.first..window.last) return
        val offset = out?.position ?: 0L
        if (out == null && frameType != 1) {
            track.add(offset, size, dts, cto)
            return
        }
        var randomAccess = false
        // Validate NAL unit boundaries while writing the original length prefixes and bytes.
        while (tag.remaining > 0) {
            var nalSize = 0L
            repeat(track.nalLengthBytes) {
                val byte = tag.byte()
                nalSize = (nalSize shl 8) or byte.toLong()
                out?.byte(byte)
            }
            if (nalSize !in 1..tag.remaining.toLong()) throw IOException("FLV 视频 NAL 单元长度无效")
            val header = tag.byte()
            if (if (codec == "avc1") (header and 31) == 5 else ((header shr 1) and 63) in 16..21) randomAccess = true
            if (out == null) tag.skipBytes(nalSize.toInt() - 1)
            else {
                out.byte(header)
                tag.copyTo(out, buffer, nalSize.toInt() - 1)
            }
        }
        track.add(offset, size, dts, cto, if (out == null) randomAccess else frameType == 1)
    }

    private fun readAudio(tag: Tag, track: Track, out: Mp4Writer?, buffer: ByteArray, dts: Long, window: Window?) {
        val format = tag.byte() ushr 4
        if (format != 10) throw IOException("不支持的 FLV 音频编码：$format")
        when (val packet = tag.byte()) {
            0 -> {
                val config = tag.configBytes()
                val previous = track.config
                if (previous != null) {
                    if (!previous.contentEquals(config)) throw IOException("录制中途变更了 AAC 配置")
                    return
                }
                if (config.size < 2) throw IOException("AAC 解码配置不完整")
                val bits = Bits(config)
                var aot = bits.read(5)
                if (aot == 31) aot = 32 + bits.read(6)
                var rate = aacRate(bits)
                val channels = bits.read(4)
                if (aot == 5 || aot == 29) rate = aacRate(bits)
                track.scale = rate?.toLong() ?: 48_000L
                track.channels = when (channels) {
                    in 1..6 -> channels
                    7 -> 8
                    else -> 2
                }
                track.config = config
            }
            1 -> {
                if (track.config == null) throw IOException("AAC 音频帧缺少解码配置")
                if (tag.remaining <= 0) throw IOException("FLV AAC 音频帧为空")
                if (window != null && (dts < window.origin || dts >= window.end)) return
                track.add(out?.position ?: 0L, tag.remaining, dts)
                if (out != null) tag.copyTo(out, buffer, tag.remaining)
            }
            else -> throw IOException("不支持的 FLV AAC 包：$packet")
        }
    }

    private val aacRates = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

    private fun aacRate(bits: Bits): Int? {
        val index = bits.read(4)
        return if (index == 15) bits.read(24).takeIf { it in 1..384_000 } else aacRates.getOrNull(index)
    }

    private fun videoConfig(codec: String, data: ByteArray, track: Track): Int {
        if (data.isEmpty() || data[0] != 1.toByte()) throw IOException("$codec 解码配置无效")
        val input = DataInputStream(data.inputStream())
        if (codec == "avc1" && data.size >= 7) {
            input.skipBytes(4)
            val lengthBytes = (input.readUnsignedByte() and 3) + 1
            val spsCount = input.readUnsignedByte() and 31
            if (spsCount == 0 || lengthBytes == 3) throw IOException("avcC 缺少有效 SPS 或 NAL 长度")
            repeat(spsCount) { index ->
                val nal = readConfigNal(input, 7, false)
                if (index == 0) track.setSpsDimensions { avcDimensions(nal) }
            }
            val ppsCount = input.readUnsignedByte()
            if (ppsCount == 0) throw IOException("avcC 缺少 PPS")
            repeat(ppsCount) { readConfigNal(input, 8, false) }
            return lengthBytes
        }
        if (codec == "hvc1" && data.size >= 23) {
            input.skipBytes(21)
            val lengthBytes = (input.readUnsignedByte() and 3) + 1
            var hasSps = false
            var hasPps = false
            repeat(input.readUnsignedByte()) {
                val type = input.readUnsignedByte() and 63
                val count = input.readUnsignedShort()
                repeat(count) { index ->
                    val nal = readConfigNal(input, type, true)
                    if (type == 33 && !hasSps && index == 0) track.setSpsDimensions { hevcDimensions(nal) }
                }
                hasSps = hasSps || type == 33 && count > 0
                hasPps = hasPps || type == 34 && count > 0
            }
            if (!hasSps || !hasPps) throw IOException("hvcC 缺少 SPS 或 PPS")
            return lengthBytes
        }
        throw IOException("$codec 解码配置不完整")
    }

    private fun readConfigNal(input: DataInputStream, type: Int, hevc: Boolean): ByteArray {
        val size = input.readUnsignedShort()
        if (size < (if (hevc) 3 else 2) || size > input.available()) throw IOException("解码配置的 NAL 单元不完整")
        val data = ByteArray(size)
        input.readFully(data)
        val found = if (hevc) (data[0].toInt() ushr 1) and 63 else data[0].toInt() and 31
        if (found != type) throw IOException("解码配置的 NAL 类型无效")
        return data
    }

    private fun spsBits(sps: ByteArray, headerSize: Int): Bits {
        val rbsp = ByteArray(sps.size - headerSize)
        var size = 0
        var zeros = 0
        for (i in headerSize until sps.size) {
            val value = sps[i].toInt() and 255
            if (zeros >= 2 && value == 3) {
                zeros = 0
                continue
            }
            rbsp[size++] = sps[i]
            zeros = if (value == 0) zeros + 1 else 0
        }
        return Bits(rbsp, size)
    }

    private fun avcDimensions(sps: ByteArray): Pair<Int, Int> {
        val bits = spsBits(sps, 1)
        val profile = bits.read(8)
        bits.read(16)
        bits.ue()
        var chroma = 1
        if (profile in intArrayOf(44, 83, 86, 100, 110, 118, 122, 128, 134, 135, 138, 139, 144, 244)) {
            chroma = bits.ue()
            require(chroma in 0..3)
            val separateColourPlane = chroma == 3 && bits.read(1) == 1
            bits.ue()
            bits.ue()
            bits.read(1)
            if (bits.read(1) == 1) {
                repeat(if (chroma == 3) 12 else 8) { i ->
                    if (bits.read(1) == 1) {
                        var last = 8
                        var next = 8
                        repeat(if (i < 6) 16 else 64) {
                            if (next != 0) next = (last + bits.se()) and 255
                            if (next != 0) last = next
                        }
                    }
                }
            }
            if (separateColourPlane) chroma = 0
        }
        bits.ue()
        when (bits.ue()) {
            0 -> bits.ue()
            1 -> {
                bits.read(1)
                bits.se()
                bits.se()
                val count = bits.ue()
                require(count <= 255)
                repeat(count) { bits.se() }
            }
        }
        bits.ue()
        bits.read(1)
        var width = (bits.ue().toLong() + 1) * 16
        var height = (bits.ue().toLong() + 1) * 16
        val frameHeight = 2 - bits.read(1)
        height *= frameHeight
        if (frameHeight == 2) bits.read(1)
        bits.read(1)
        if (bits.read(1) == 1) {
            val cropWidth = if (chroma == 1 || chroma == 2) 2 else 1
            val cropHeight = (if (chroma == 1) 2 else 1) * frameHeight
            width -= (bits.ue().toLong() + bits.ue()) * cropWidth
            height -= (bits.ue().toLong() + bits.ue()) * cropHeight
        }
        require(width in 1..65_535 && height in 1..65_535)
        return width.toInt() to height.toInt()
    }

    private fun hevcDimensions(sps: ByteArray): Pair<Int, Int> {
        val bits = spsBits(sps, 2)
        bits.skip(4) // VPS ID.
        val subLayers = bits.read(3)
        bits.skip(1 + 96) // Temporal nesting and general profile/tier/level.
        val flags = IntArray(subLayers) { bits.read(2) }
        if (subLayers > 0) bits.skip((8 - subLayers) * 2)
        for (flag in flags) {
            if (flag and 2 != 0) bits.skip(88)
            if (flag and 1 != 0) bits.skip(8)
        }
        bits.ue()
        val chroma = bits.ue()
        require(chroma in 0..3)
        if (chroma == 3) bits.skip(1)
        var width = bits.ue().toLong()
        var height = bits.ue().toLong()
        if (bits.read(1) == 1) {
            width -= (bits.ue().toLong() + bits.ue()) * if (chroma == 1 || chroma == 2) 2 else 1
            height -= (bits.ue().toLong() + bits.ue()) * if (chroma == 1) 2 else 1
        }
        require(width in 1..65_535 && height in 1..65_535)
        return width.toInt() to height.toInt()
    }

    private fun readMetadata(data: ByteArray, track: Track) {
        runCatching {
            val input = DataInputStream(data.inputStream())
            fun string(): String {
                val bytes = ByteArray(input.readUnsignedShort())
                input.readFully(bytes)
                return bytes.toString(Charsets.UTF_8)
            }
            fun skipValue(type: Int, depth: Int) {
                require(depth < 16)
                when (type) {
                    0 -> input.readDouble()
                    1 -> input.readUnsignedByte()
                    2 -> string()
                    5, 6 -> Unit
                    7 -> input.readUnsignedShort()
                    10 -> {
                        val count = input.readInt()
                        require(count in 0..input.available())
                        repeat(count) { skipValue(input.readUnsignedByte(), depth + 1) }
                    }
                    11 -> {
                        input.readDouble()
                        input.readShort()
                    }
                    12, 15 -> {
                        val length = input.readInt()
                        require(length in 0..input.available())
                        input.skipBytes(length)
                    }
                    3, 8, 16 -> {
                        if (type == 8) input.readInt()
                        if (type == 16) string()
                        while (true) {
                            val key = string()
                            val item = input.readUnsignedByte()
                            if (key.isEmpty() && item == 9) break
                            skipValue(item, depth + 1)
                        }
                    }
                    else -> throw IOException("未知 AMF0 数据类型")
                }
            }
            if (input.readUnsignedByte() != 2) return
            val event = string()
            if (event == "@setDataFrame" && (input.readUnsignedByte() != 2 || string() != "onMetaData")) return
            if (event != "onMetaData" && event != "@setDataFrame") return
            when (input.readUnsignedByte()) {
                8 -> input.readInt()
                3 -> Unit
                else -> return
            }
            while (input.available() > 0) {
                val key = string()
                val type = input.readUnsignedByte()
                if (key.isEmpty() && type == 9) break
                if ((key == "width" || key == "height") && type == 0) {
                    val value = input.readDouble()
                    if (value in 1.0..65_535.0) {
                        if (key == "width") track.metaWidth = value.toInt() else track.metaHeight = value.toInt()
                    }
                } else {
                    skipValue(type, 0)
                }
            }
        }
    }

    private class Bits(private val data: ByteArray, private val limit: Int = data.size) {
        private var position = 0

        fun read(count: Int): Int {
            if (position + count > limit * 8) throw IOException("解码配置位流不完整")
            var value = 0
            repeat(count) {
                value = (value shl 1) or ((data[position / 8].toInt() ushr (7 - position % 8)) and 1)
                position++
            }
            return value
        }

        fun skip(count: Int) {
            if (position + count > limit * 8) throw IOException("解码配置位流不完整")
            position += count
        }

        fun ue(): Int {
            var zeros = 0
            while (read(1) == 0) require(++zeros < 30)
            return (1 shl zeros) - 1 + read(zeros)
        }

        fun se(): Int = ue().let { if (it and 1 == 1) (it + 1) / 2 else -it / 2 }
    }

    private fun DataInputStream.u24(): Int = (readUnsignedByte() shl 16) or readUnsignedShort()

    private class Tag(private val input: DataInputStream, size: Int) {
        var remaining = size
            private set

        private fun consume(count: Int) {
            if (count !in 0..remaining) throw IOException("FLV 标签内容不完整")
            remaining -= count
        }

        fun byte(): Int {
            consume(1)
            return input.readUnsignedByte()
        }

        fun signed24(): Int {
            consume(3)
            return (input.u24() shl 8) shr 8
        }

        fun fourCc(): String {
            consume(4)
            val bytes = ByteArray(4)
            input.readFully(bytes)
            return bytes.toString(Charsets.US_ASCII)
        }

        fun configBytes(): ByteArray {
            if (remaining !in 1..MAX_CONFIG_SIZE) throw IOException("FLV 解码配置长度无效")
            return bytes()
        }

        fun bytes(): ByteArray {
            val bytes = ByteArray(remaining)
            consume(bytes.size)
            input.readFully(bytes)
            return bytes
        }

        fun copyTo(out: Mp4Writer, buffer: ByteArray, count: Int) {
            consume(count)
            var left = count
            while (left > 0) {
                val chunk = minOf(left, buffer.size)
                input.readFully(buffer, 0, chunk)
                out.bytes(buffer, chunk)
                left -= chunk
            }
        }

        fun skipBytes(n: Int) {
            consume(n)
            if (input.skipBytes(n) != n) throw IOException("FLV 标签截断")
        }

        fun skip() {
            if (input.skipBytes(remaining) != remaining) throw IOException("FLV 标签截断")
            remaining = 0
        }
    }

    // Fixed-size primitive blocks avoid copying an entire multi-hour table when it grows.
    private const val BLOCK_SIZE = 4096

    private class SampleBlock(video: Boolean) {
        val offsets = LongArray(BLOCK_SIZE)
        val sizes = IntArray(BLOCK_SIZE)
        val durations = IntArray(BLOCK_SIZE)
        val compositionOffsets = if (video) IntArray(BLOCK_SIZE) else null
        val sync = if (video) BooleanArray(BLOCK_SIZE) else null
    }

    private class Track(val isVideo: Boolean) {
        var codec = ""
        var config: ByteArray? = null
        var nalLengthBytes = 0
        var scale = MOVIE_SCALE
        var channels = 2
        var metaWidth = 0
        var metaHeight = 0
        private var spsWidth = 0
        private var spsHeight = 0
        val width get() = metaWidth.takeIf { it > 0 } ?: spsWidth.takeIf { it > 0 } ?: 1920
        val height get() = metaHeight.takeIf { it > 0 } ?: spsHeight.takeIf { it > 0 } ?: 1080
        private val blocks = ArrayList<SampleBlock>()
        var count = 0
            private set
        var syncCount = 0
            private set
        var hasCompositionOffsets = false
            private set
        var firstDts = 0L
            private set
        private var lastDts = 0L
        private var lastTick = 0L
        private var minPts = Long.MAX_VALUE
        private var maxPts = Long.MIN_VALUE
        private var compositionShift = 0
        var delayMs = 0L
            private set
        var mediaStart = 0L
            private set
        var mediaDuration = 0L
            private set
        var editLimit = Long.MAX_VALUE
        val durationMs: Long get() = minOf(editLimit, ((mediaDuration - mediaStart) * MOVIE_SCALE + scale - 1) / scale)
        fun rawOffset(i: Int) = compositionOffset(i) - compositionShift

        fun setSpsDimensions(parse: () -> Pair<Int, Int>) {
            runCatching(parse).getOrNull()?.let { (width, height) ->
                spsWidth = width
                spsHeight = height
            }
        }

        fun add(offset: Long, size: Int, dts: Long, cto: Int = 0, isSync: Boolean = false) {
            if (count == 0) firstDts = dts
            // Use the absolute elapsed timestamp to avoid accumulating fractional AAC ticks.
            val cleanDts = if (count == 0) dts else maxOf(dts, lastDts + 1)
            val elapsedTicks = ((cleanDts - firstDts) * scale + MOVIE_SCALE / 2) / MOVIE_SCALE
            val tick = if (count == 0) 0 else maxOf(elapsedTicks, lastTick + 1)
            if (count != 0) setDuration(count - 1, tick - lastTick)
            if (count % BLOCK_SIZE == 0) blocks.add(SampleBlock(isVideo))
            val block = blocks.last()
            val slot = count % BLOCK_SIZE
            block.offsets[slot] = offset
            block.sizes[slot] = size
            block.compositionOffsets?.set(slot, cto)
            block.sync?.set(slot, isSync)
            if (isSync) syncCount++
            hasCompositionOffsets = hasCompositionOffsets || cto != 0
            minPts = minOf(minPts, tick + cto)
            maxPts = maxOf(maxPts, tick + cto)
            lastDts = cleanDts
            lastTick = tick
            count++
        }

        fun presentationStartMs(baseDts: Long): Long =
            firstDts - baseDts + minPts * MOVIE_SCALE / scale

        fun finish(movieOrigin: Long) {
            // Media edit offsets cannot be negative. Rebase a negative leading PTS within
            // the media track and carry its original position on the shared movie clock.
            compositionShift = (-minPts).coerceAtLeast(0).toInt()
            mediaStart = minPts.coerceAtLeast(0)
            delayMs = presentationStartMs(movieOrigin)
            val lastDuration = if (count > 1) duration(count - 2).toLong() and UINT32_MAX
                else if (isVideo) 33L else 1024L
            setDuration(count - 1, lastDuration)
            mediaDuration = maxOf(lastTick, maxPts + compositionShift) + lastDuration
        }

        private fun setDuration(index: Int, duration: Long) {
            if (duration !in 1..UINT32_MAX) throw IOException("FLV 样本时间间隔超出 MP4 范围")
            blocks[index / BLOCK_SIZE].durations[index % BLOCK_SIZE] = duration.toInt()
        }

        fun offset(i: Int) = blocks[i / BLOCK_SIZE].offsets[i % BLOCK_SIZE]
        fun size(i: Int) = blocks[i / BLOCK_SIZE].sizes[i % BLOCK_SIZE]
        fun duration(i: Int) = blocks[i / BLOCK_SIZE].durations[i % BLOCK_SIZE]
        fun compositionOffset(i: Int) = blocks[i / BLOCK_SIZE].compositionOffsets!![i % BLOCK_SIZE] + compositionShift
        fun sync(i: Int) = blocks[i / BLOCK_SIZE].sync!![i % BLOCK_SIZE]
    }

    private class CountingStream(output: OutputStream) : FilterOutputStream(output) {
        var position = 0L
            private set

        override fun write(b: Int) {
            out.write(b)
            position++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            position += len
        }
    }

    private class Mp4Writer(output: OutputStream, private val patches: MutableList<Pair<Long, Long>>) {
        private val stream = CountingStream(output)
        private val data = DataOutputStream(stream)
        val position get() = stream.position

        fun byte(value: Int) = data.writeByte(value)
        private fun short(value: Int) = data.writeShort(value)
        fun int(value: Int) = data.writeInt(value)
        fun long(value: Long) = data.writeLong(value)
        fun fourCc(value: String) = data.writeBytes(value)
        fun bytes(value: ByteArray, count: Int = value.size) = data.write(value, 0, count)
        fun flush() = data.flush()
        private fun zeros(count: Int) = repeat(count) { byte(0) }

        fun box(name: String, write: Mp4Writer.() -> Unit) {
            val start = position
            int(0)
            fourCc(name)
            write()
            patchInt(start, position - start)
        }

        private fun patchInt(offset: Long, value: Long) {
            if (value !in 0..UINT32_MAX) throw IOException("MP4 表超出允许的大小")
            patches.add(offset to value)
        }

        private fun fullBox(name: String, version: Int = 0, flags: Int = 0, write: Mp4Writer.() -> Unit) =
            box(name) {
                int((version shl 24) or flags)
                write()
            }

        private fun matrix() {
            int(0x10000)
            int(0)
            int(0)
            int(0)
            int(0x10000)
            int(0)
            int(0)
            int(0)
            int(0x40000000)
        }

        fun writeMovie(tracks: List<Track>) = box("moov") {
            fullBox("mvhd", version = 1) {
                long(0)
                long(0)
                int(MOVIE_SCALE.toInt())
                long(tracks.maxOf { it.delayMs + it.durationMs })
                int(0x10000) // Rate 1.0.
                short(0x100) // Volume 1.0.
                zeros(10)
                matrix()
                zeros(24)
                int(tracks.size + 1)
            }
            tracks.forEachIndexed { index, track -> writeTrack(track, index + 1) }
        }

        private fun writeTrack(track: Track, id: Int) = box("trak") {
            fullBox("tkhd", version = 1, flags = 3) {
                long(0)
                long(0)
                int(id)
                int(0)
                long(track.delayMs + track.durationMs)
                zeros(12)
                short(if (track.isVideo) 0 else 0x100)
                short(0)
                matrix()
                int(if (track.isVideo) track.width shl 16 else 0)
                int(if (track.isVideo) track.height shl 16 else 0)
            }
            if (track.editLimit != Long.MAX_VALUE || track.delayMs != 0L || track.mediaStart != 0L) box("edts") {
                fullBox("elst", version = 1) {
                    int(if (track.delayMs > 0) 2 else 1)
                    if (track.delayMs > 0) {
                        long(track.delayMs)
                        long(-1) // Empty edit puts this track on the shared movie timeline.
                        int(0x10000)
                    }
                    long(track.durationMs)
                    long(track.mediaStart)
                    int(0x10000)
                }
            }
            box("mdia") {
                fullBox("mdhd", version = 1) {
                    long(0)
                    long(0)
                    int(track.scale.toInt())
                    long(track.mediaDuration)
                    short(0x55c4) // ISO 639-2 "und".
                    short(0)
                }
                fullBox("hdlr") {
                    int(0)
                    fourCc(if (track.isVideo) "vide" else "soun")
                    zeros(12)
                    fourCc(if (track.isVideo) "VideoHandler" else "SoundHandler")
                    byte(0)
                }
                box("minf") {
                    if (track.isVideo) fullBox("vmhd", flags = 1) { zeros(8) }
                    else fullBox("smhd") { int(0) }
                    box("dinf") {
                        fullBox("dref") {
                            int(1)
                            fullBox("url ", flags = 1) { }
                        }
                    }
                    writeSampleTable(track, id)
                }
            }
        }

        private fun writeSampleTable(track: Track, id: Int) = box("stbl") {
            fullBox("stsd") {
                int(1)
                if (track.isVideo) {
                    box(track.codec) {
                        zeros(6)
                        short(1)
                        zeros(16)
                        short(track.width)
                        short(track.height)
                        int(0x480000)
                        int(0x480000)
                        int(0)
                        short(1)
                        zeros(32)
                        short(24)
                        short(-1)
                        box(if (track.codec == "hvc1") "hvcC" else "avcC") { bytes(track.config!!) }
                    }
                } else {
                    box("mp4a") {
                        zeros(6)
                        short(1)
                        zeros(8)
                        short(track.channels)
                        short(16)
                        int(0)
                        int(if (track.scale <= 65_535) track.scale.toInt() shl 16 else 0)
                        fullBox("esds") { writeAacDescriptor(track.config!!, id) }
                    }
                }
            }
            fullBox("stts") { runs(track.count, track::duration) }
            if (track.hasCompositionOffsets) fullBox("ctts", version = 1) {
                runs(track.count, track::compositionOffset)
            }
            if (track.isVideo) fullBox("stss") {
                int(track.syncCount)
                repeat(track.count) { if (track.sync(it)) int(it + 1) }
            }
            fullBox("stsc") {
                int(1)
                int(1) // First chunk.
                int(1) // One sample per chunk, preserving the original A/V interleaving.
                int(1) // Sample description index.
            }
            fullBox("stsz") {
                int(0)
                int(track.count)
                repeat(track.count) { int(track.size(it)) }
            }
            fullBox("co64") {
                int(track.count)
                repeat(track.count) { long(track.offset(it)) }
            }
        }

        private inline fun runs(count: Int, valueAt: (Int) -> Int) {
            val countPosition = position
            int(0)
            var runCount = 0L
            var i = 0
            while (i < count) {
                val start = i
                val value = valueAt(i++)
                while (i < count && valueAt(i) == value) i++
                int(i - start)
                int(value)
                runCount++
            }
            patchInt(countPosition, runCount)
        }

        private fun writeAacDescriptor(config: ByteArray, id: Int) {
            fun lengthBytes(size: Int) = when {
                size < 128 -> 1
                size < 16_384 -> 2
                else -> 3
            }
            fun header(tag: Int, size: Int) {
                byte(tag)
                for (shift in (lengthBytes(size) - 1) * 7 downTo 0 step 7) {
                    byte(((size ushr shift) and 127) or (if (shift > 0) 128 else 0))
                }
            }
            val decoderSize = 13 + 1 + lengthBytes(config.size) + config.size
            header(3, 3 + 1 + lengthBytes(decoderSize) + decoderSize + 3)
            short(id)
            byte(0)
            header(4, decoderSize)
            byte(0x40) // MPEG-4 Audio.
            byte(0x15) // Audio stream type.
            zeros(11)
            header(5, config.size)
            bytes(config)
            header(6, 1)
            byte(2)
        }
    }
}

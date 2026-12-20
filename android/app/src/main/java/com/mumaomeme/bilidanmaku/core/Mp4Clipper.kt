package com.mumaomeme.bilidanmaku.core

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

object Mp4Clipper {
    fun clip(source: File, target: File, startMs: Long, endMs: Long): FlvToMp4Remuxer.Cut {
        require(startMs >= 0 && endMs > startMs && !target.exists())
        val input = MediaExtractor()
        try {
            input.setDataSource(source.path)
            val formats = (0 until input.trackCount).associateWith(input::getTrackFormat)
            val video = formats.keys.firstOrNull { formats.getValue(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
                ?: error("没有可用的视频轨道")
            val vf = formats.getValue(video)
            val end = if (vf.containsKey(MediaFormat.KEY_DURATION)) minOf(endMs * 1000, vf.getLong(MediaFormat.KEY_DURATION)) else endMs * 1000
            require(startMs * 1000 < end) { "切片起点超出视频时长" }
            input.selectTrack(video)
            input.seekTo(startMs * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val origin = input.sampleTime
            require(origin >= 0 && origin < end && input.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
            val mux = MediaMuxer(target.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                val tracks = formats.filter { (id, f) -> id == video || f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                val indices = tracks.mapValues { mux.addTrack(it.value) }
                if (vf.containsKey(MediaFormat.KEY_ROTATION)) mux.setOrientationHint(vf.getInteger(MediaFormat.KEY_ROTATION))
                mux.start()
                val info = MediaCodec.BufferInfo()
                val size = tracks.values.maxOf { if (it.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) it.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0 }
                require(size <= 32 * 1024 * 1024) { "视频采样尺寸异常" }
                val bytes = ByteBuffer.allocateDirect(maxOf(size, 4 * 1024 * 1024))
                for ((id, dest) in indices) {
                    if (id != video) {
                        input.selectTrack(id)
                        input.seekTo(origin, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    }
                    while (input.sampleTrackIndex == id && input.sampleTime < end) {
                        if (input.sampleTime >= origin) {
                            bytes.clear()
                            val n = input.readSampleData(bytes, 0)
                            if (n < 0) break
                            val sync = input.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                            info.set(0, n, input.sampleTime - origin, if (sync) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                            mux.writeSampleData(dest, bytes, info)
                        }
                        if (!input.advance()) break
                    }
                    input.unselectTrack(id)
                }
                mux.stop()
            } finally { mux.release() }
            return FlvToMp4Remuxer.Cut(target, (origin + 500) / 1000, end / 1000)
        } catch (e: Exception) {
            target.delete()
            throw e
        } finally { input.release() }
    }
}

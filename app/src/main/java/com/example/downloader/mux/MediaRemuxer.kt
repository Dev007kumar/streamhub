package com.example.downloader.mux

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer

/**
 * Clean interface for media remuxing & track merging. Uses Android's native
 * [MediaExtractor] + [MediaMuxer] (zero external binary dependency) and gracefully
 * falls back to lossless segment concatenation when a codec/container cannot be remuxed.
 */
interface MediaMuxerProvider {
    val engineName: String
    fun concatSegments(initSegment: File?, segments: List<File>, outputFile: File): MuxResult
    fun muxVideoAndAudio(videoFile: File, audioFile: File, outputFile: File): MuxResult
    fun remuxToMp4(inputFile: File, outputFile: File): MuxResult
}

sealed interface MuxResult {
    data class Success(val outputFile: File, val usedContainerCopy: Boolean = false) : MuxResult
    data class Unsupported(val reason: String) : MuxResult
    data class Failed(val reason: String) : MuxResult
}

class AndroidMediaRemuxer : MediaMuxerProvider {

    override val engineName: String = "SiteHub Native MediaMuxer"

    override fun concatSegments(initSegment: File?, segments: List<File>, outputFile: File): MuxResult {
        if (segments.isEmpty() && initSegment == null) {
            return MuxResult.Failed("No media segments available to assemble")
        }
        return try {
            outputFile.parentFile?.mkdirs()
            val tmp = File(outputFile.parentFile, ".${outputFile.name}.concat")
            val buffer = ByteArray(IO_BUFFER)
            BufferedOutputStream(FileOutputStream(tmp, false), IO_BUFFER).use { out ->
                if (initSegment != null && initSegment.exists()) {
                    copyFileTo(initSegment, out, buffer)
                }
                for (seg in segments) {
                    if (seg.exists() && seg.length() > 0L) {
                        copyFileTo(seg, out, buffer)
                    }
                }
                out.flush()
            }
            if (outputFile.exists()) outputFile.delete()
            if (!tmp.renameTo(outputFile)) {
                tmp.copyTo(outputFile, overwrite = true)
                tmp.delete()
            }
            MuxResult.Success(outputFile, usedContainerCopy = true)
        } catch (e: Exception) {
            MuxResult.Failed("Segment assembly failed: ${e.message}")
        }
    }

    override fun muxVideoAndAudio(videoFile: File, audioFile: File, outputFile: File): MuxResult {
        if (!videoFile.exists() || !audioFile.exists()) {
            return MuxResult.Failed("Missing video or audio track file for muxing")
        }
        val tmp = File(outputFile.parentFile, ".${outputFile.name}.mux")
        var muxer: MediaMuxer? = null
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        return try {
            outputFile.parentFile?.mkdirs()
            videoExtractor.setDataSource(videoFile.absolutePath)
            audioExtractor.setDataSource(audioFile.absolutePath)

            val videoTrackIdx = findTrackIndex(videoExtractor, "video/")
            val audioTrackIdx = findTrackIndex(audioExtractor, "audio/")
            if (videoTrackIdx < 0 && audioTrackIdx < 0) {
                return MuxResult.Unsupported("No compatible video/audio tracks found for MP4 muxing")
            }

            muxer = MediaMuxer(tmp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var outVideoTrack = -1
            var outAudioTrack = -1

            if (videoTrackIdx >= 0) {
                videoExtractor.selectTrack(videoTrackIdx)
                outVideoTrack = muxer.addTrack(videoExtractor.getTrackFormat(videoTrackIdx))
            }
            if (audioTrackIdx >= 0) {
                audioExtractor.selectTrack(audioTrackIdx)
                outAudioTrack = muxer.addTrack(audioExtractor.getTrackFormat(audioTrackIdx))
            }

            muxer.start()
            val buffer = ByteBuffer.allocateDirect(MAX_SAMPLE_BUFFER)
            val info = MediaCodec.BufferInfo()

            if (outVideoTrack >= 0) {
                copySamples(videoExtractor, muxer, outVideoTrack, buffer, info)
            }
            if (outAudioTrack >= 0) {
                copySamples(audioExtractor, muxer, outAudioTrack, buffer, info)
            }

            muxer.stop()
            muxer.release()
            muxer = null

            if (outputFile.exists()) outputFile.delete()
            if (!tmp.renameTo(outputFile)) {
                tmp.copyTo(outputFile, overwrite = true)
                tmp.delete()
            }
            MuxResult.Success(outputFile)
        } catch (e: IllegalStateException) {
            tmp.delete()
            MuxResult.Unsupported("Container/codec not supported by MP4 muxer: ${e.message}")
        } catch (e: Exception) {
            tmp.delete()
            MuxResult.Failed("Muxing error: ${e.message}")
        } finally {
            runCatching { muxer?.release() }
            runCatching { videoExtractor.release() }
            runCatching { audioExtractor.release() }
        }
    }

    override fun remuxToMp4(inputFile: File, outputFile: File): MuxResult {
        if (!inputFile.exists()) return MuxResult.Failed("Input file missing for remux")
        val tmp = File(outputFile.parentFile, ".${outputFile.name}.remux")
        var muxer: MediaMuxer? = null
        val extractor = MediaExtractor()
        return try {
            outputFile.parentFile?.mkdirs()
            extractor.setDataSource(inputFile.absolutePath)
            val selected = mutableListOf<Pair<Int, Int>>()

            muxer = MediaMuxer(tmp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    extractor.selectTrack(i)
                    selected.add(i to muxer.addTrack(format))
                }
            }
            if (selected.isEmpty()) {
                tmp.delete()
                return MuxResult.Unsupported("No remuxable video/audio tracks found")
            }

            muxer.start()
            val trackMap = selected.toMap()
            val buffer = ByteBuffer.allocateDirect(MAX_SAMPLE_BUFFER)
            val info = MediaCodec.BufferInfo()
            while (true) {
                val srcTrack = extractor.sampleTrackIndex
                if (srcTrack < 0) break
                val dstTrack = trackMap[srcTrack]
                if (dstTrack != null) {
                    val sampleSize = extractor.readSampleData(buffer, 0)
                    if (sampleSize < 0) break
                    info.offset = 0
                    info.size = sampleSize
                    info.presentationTimeUs = extractor.sampleTime.coerceAtLeast(0L)
                    info.flags = mapSampleFlags(extractor.sampleFlags)
                    muxer.writeSampleData(dstTrack, buffer, info)
                }
                if (!extractor.advance()) break
            }

            muxer.stop()
            muxer.release()
            muxer = null
            if (outputFile.exists()) outputFile.delete()
            if (!tmp.renameTo(outputFile)) {
                tmp.copyTo(outputFile, overwrite = true)
                tmp.delete()
            }
            MuxResult.Success(outputFile)
        } catch (e: Exception) {
            tmp.delete()
            MuxResult.Unsupported("MP4 remux unavailable for this stream: ${e.message}")
        } finally {
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun copySamples(
        extractor: MediaExtractor,
        muxer: MediaMuxer,
        dstTrack: Int,
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo
    ) {
        while (true) {
            val sampleSize = extractor.readSampleData(buffer, 0)
            if (sampleSize < 0) break
            info.offset = 0
            info.size = sampleSize
            info.presentationTimeUs = extractor.sampleTime.coerceAtLeast(0L)
            info.flags = mapSampleFlags(extractor.sampleFlags)
            muxer.writeSampleData(dstTrack, buffer, info)
            if (!extractor.advance()) break
        }
    }

    private fun mapSampleFlags(extractorFlags: Int): Int {
        var flags = 0
        if ((extractorFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
            flags = flags or MediaCodec.BUFFER_FLAG_KEY_FRAME
        }
        return flags
    }

    private fun findTrackIndex(extractor: MediaExtractor, mimePrefix: String): Int {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith(mimePrefix)) return i
        }
        return -1
    }

    private fun copyFileTo(source: File, out: BufferedOutputStream, buffer: ByteArray) {
        BufferedInputStream(FileInputStream(source), IO_BUFFER).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                out.write(buffer, 0, read)
            }
        }
    }

    companion object {
        private const val IO_BUFFER = 64 * 1024
        private const val MAX_SAMPLE_BUFFER = 1 * 1024 * 1024
    }
}

package com.joy.music

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

object AudioTrimmer {

    enum class TargetType(val label: String, val dir: String, val ringtoneType: Int) {
        RINGTONE("রিংটোন", Environment.DIRECTORY_RINGTONES, RingtoneManager.TYPE_RINGTONE),
        ALARM("অ্যালার্ম", Environment.DIRECTORY_ALARMS, RingtoneManager.TYPE_ALARM),
        NOTIFICATION("নোটিফিকেশন", Environment.DIRECTORY_NOTIFICATIONS, RingtoneManager.TYPE_NOTIFICATION),
        MUSIC("মিউজিক (সেভ)", Environment.DIRECTORY_MUSIC, -1)
    }

    fun trimAndSave(
        ctx: Context,
        sourceUri: Uri,
        outTitle: String,
        startMs: Long,
        endMs: Long,
        target: TargetType
    ): Uri? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(ctx, sourceUri, null)
            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || audioFormat == null) return null

            val mime = audioFormat.getString(MediaFormat.KEY_MIME) ?: ""
            val startUs = (startMs.coerceAtLeast(0L)) * 1000L
            val endUs = (endMs.coerceAtLeast(startMs + 500L)) * 1000L

            val tmpFile = File(ctx.cacheDir, "trim_${System.currentTimeMillis()}.tmp")
            val extAndMime: Pair<String, String> = when {
                mime == MediaFormat.MIMETYPE_AUDIO_AAC || mime == "audio/mp4a-latm" -> {
                    trimM4a(extractor, audioTrackIndex, audioFormat, startUs, endUs, tmpFile)
                    "m4a" to "audio/mp4"
                }
                mime == MediaFormat.MIMETYPE_AUDIO_MPEG || mime == "audio/mpeg" -> {
                    trimMp3(extractor, audioTrackIndex, startUs, endUs, tmpFile)
                    "mp3" to "audio/mpeg"
                }
                else -> {
                    trimToWav(extractor, audioTrackIndex, audioFormat, startUs, endUs, tmpFile)
                    "wav" to "audio/wav"
                }
            }

            if (!tmpFile.exists() || tmpFile.length() < 128L) {
                tmpFile.delete()
                return null
            }

            val safeName = outTitle.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(60).ifBlank { "Clip" }
            val fileName = "${safeName}_${System.currentTimeMillis() % 10000}.${extAndMime.first}"

            val cv = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Audio.Media.TITLE, safeName)
                put(MediaStore.Audio.Media.MIME_TYPE, extAndMime.second)
                put(MediaStore.Audio.Media.RELATIVE_PATH, target.dir)
                put(MediaStore.Audio.Media.IS_RINGTONE, if (target == TargetType.RINGTONE) 1 else 0)
                put(MediaStore.Audio.Media.IS_ALARM, if (target == TargetType.ALARM) 1 else 0)
                put(MediaStore.Audio.Media.IS_NOTIFICATION, if (target == TargetType.NOTIFICATION) 1 else 0)
                put(MediaStore.Audio.Media.IS_MUSIC, if (target == TargetType.MUSIC) 1 else 0)
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }

            val cr = ctx.contentResolver
            val outUri = cr.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cv) ?: run {
                tmpFile.delete()
                return null
            }

            cr.openOutputStream(outUri)?.use { out ->
                tmpFile.inputStream().use { inp -> inp.copyTo(out) }
            }
            tmpFile.delete()

            val doneCv = ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }
            cr.update(outUri, doneCv, null, null)
            return outUri
        } catch (_: Exception) {
            return null
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    private fun trimM4a(
        extractor: MediaExtractor,
        trackIdx: Int,
        format: MediaFormat,
        startUs: Long,
        endUs: Long,
        outFile: File
    ) {
        extractor.selectTrack(trackIdx)
        extractor.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val dstTrack = muxer.addTrack(format)
        muxer.start()

        val maxBuf = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
            format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceAtLeast(65536)
        } else 262144
        val buf = ByteBuffer.allocate(maxBuf)
        val info = MediaCodec.BufferInfo()
        var firstPts = -1L

        try {
            while (true) {
                val sampleSize = extractor.readSampleData(buf, 0)
                if (sampleSize < 0) break
                val pts = extractor.sampleTime
                if (pts > endUs) break
                if (pts >= startUs) {
                    if (firstPts < 0) firstPts = pts
                    info.offset = 0
                    info.size = sampleSize
                    info.presentationTimeUs = (pts - firstPts).coerceAtLeast(0L)
                    info.flags = extractor.sampleFlags
                    muxer.writeSampleData(dstTrack, buf, info)
                }
                if (!extractor.advance()) break
            }
        } finally {
            try { muxer.stop() } catch (_: Exception) {}
            try { muxer.release() } catch (_: Exception) {}
        }
    }

    private fun trimMp3(
        extractor: MediaExtractor,
        trackIdx: Int,
        startUs: Long,
        endUs: Long,
        outFile: File
    ) {
        extractor.selectTrack(trackIdx)
        extractor.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        val buf = ByteBuffer.allocate(65536)
        val arr = ByteArray(65536)
        FileOutputStream(outFile).use { fos ->
            while (true) {
                val sampleSize = extractor.readSampleData(buf, 0)
                if (sampleSize < 0) break
                val pts = extractor.sampleTime
                if (pts > endUs) break
                if (pts >= startUs) {
                    buf.position(0)
                    buf.get(arr, 0, sampleSize)
                    fos.write(arr, 0, sampleSize)
                }
                if (!extractor.advance()) break
            }
        }
    }

    private fun trimToWav(
        extractor: MediaExtractor,
        trackIdx: Int,
        format: MediaFormat,
        startUs: Long,
        endUs: Long,
        outFile: File
    ) {
        extractor.selectTrack(trackIdx)
        extractor.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: return
        var sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
        var channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2

        val pcmTmp = File(outFile.parentFile, outFile.name + ".pcm")
        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()

        val info = MediaCodec.BufferInfo()
        var sawInputEos = false
        var sawOutputEos = false
        var totalPcmBytes = 0L

        FileOutputStream(pcmTmp).use { pcmOut ->
            while (!sawOutputEos) {
                if (!sawInputEos) {
                    val inIdx = codec.dequeueInputBuffer(10000)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        val pts = extractor.sampleTime
                        if (sampleSize < 0 || pts > endUs) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            sawInputEos = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10000)
                if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0 && info.presentationTimeUs >= startUs) {
                        val chunk = ByteArray(info.size)
                        outBuf.position(info.offset)
                        outBuf.get(chunk)
                        pcmOut.write(chunk)
                        totalPcmBytes += chunk.size
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        sawOutputEos = true
                    }
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val outFmt = codec.outputFormat
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                }
            }
        }
        try { codec.stop() } catch (_: Exception) {}
        try { codec.release() } catch (_: Exception) {}

        FileOutputStream(outFile).use { wavOut ->
            writeWavHeader(wavOut, totalPcmBytes, sampleRate, channels)
            pcmTmp.inputStream().use { it.copyTo(wavOut) }
        }
        pcmTmp.delete()
    }

    private fun writeWavHeader(out: OutputStream, pcmLen: Long, sampleRate: Int, channels: Int) {
        val byteRate = sampleRate * channels * 2
        val totalDataLen = pcmLen + 36
        val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        hdr.put("RIFF".toByteArray())
        hdr.putInt(totalDataLen.toInt())
        hdr.put("WAVE".toByteArray())
        hdr.put("fmt ".toByteArray())
        hdr.putInt(16)
        hdr.putShort(1.toShort())
        hdr.putShort(channels.toShort())
        hdr.putInt(sampleRate)
        hdr.putInt(byteRate)
        hdr.putShort((channels * 2).toShort())
        hdr.putShort(16.toShort())
        hdr.put("data".toByteArray())
        hdr.putInt(pcmLen.toInt())
        out.write(hdr.array())
    }
}

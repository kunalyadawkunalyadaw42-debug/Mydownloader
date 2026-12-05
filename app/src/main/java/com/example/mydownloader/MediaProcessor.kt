package com.example.mydownloader

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import com.naman14.androidlame.AndroidLame
import com.naman14.androidlame.LameBuilder
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

object MediaProcessor {

    private const val DEFAULT_BUFFER_SIZE = 1024 * 1024 // 1 MB direct buffer
    private const val MP3_OUTPUT_STREAM_BUFFER = 256 * 1024 // 256 KB file write buffer
    private val nativeLameLock = Any()

    fun extractAudioToM4a(sourceVideoFile: File, outputAudioFile: File): String {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(sourceVideoFile.absolutePath)
            val (audioTrackIdx, audioFormat, audioMime) = findTrack(extractor, "audio/")
                ?: throw IllegalStateException("Source video does not contain an audio track")

            val useWebm = audioMime.equals("audio/opus", ignoreCase = true) ||
                audioMime.equals("audio/vorbis", ignoreCase = true)
            val muxerFormat = if (useWebm) {
                MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
            } else {
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            }

            outputAudioFile.parentFile?.mkdirs()
            if (outputAudioFile.exists()) outputAudioFile.delete()

            muxer = MediaMuxer(outputAudioFile.absolutePath, muxerFormat)
            extractor.selectTrack(audioTrackIdx)
            val outTrackIdx = muxer.addTrack(audioFormat)
            muxer.start()

            copySamples(extractor, muxer, outTrackIdx, audioFormat)
            muxer.stop()

            return if (useWebm) "audio/webm" else "audio/mp4"
        } finally {
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }

    fun muxVideoAndAudio(videoFile: File, audioFile: File, outputFile: File): String {
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            audioExtractor.setDataSource(audioFile.absolutePath)

            val (vIdx, vFormat, vMime) = findTrack(videoExtractor, "video/")
                ?: throw IllegalStateException("Downloaded stream has no video track")
            val (aIdx, aFormat, aMime) = findTrack(audioExtractor, "audio/")
                ?: throw IllegalStateException("Paired audio stream has no audio track")

            val useWebm = (vMime.contains("vp8", ignoreCase = true) || vMime.contains("vp9", ignoreCase = true)) &&
                (aMime.contains("opus", ignoreCase = true) || aMime.contains("vorbis", ignoreCase = true))
            val muxerFormat = if (useWebm) {
                MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
            } else {
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            }

            outputFile.parentFile?.mkdirs()
            if (outputFile.exists()) outputFile.delete()

            muxer = MediaMuxer(outputFile.absolutePath, muxerFormat)
            videoExtractor.selectTrack(vIdx)
            audioExtractor.selectTrack(aIdx)

            val outVideoTrack = muxer.addTrack(vFormat)
            val outAudioTrack = muxer.addTrack(aFormat)
            muxer.start()

            copySamples(videoExtractor, muxer, outVideoTrack, vFormat)
            copySamples(audioExtractor, muxer, outAudioTrack, aFormat)
            muxer.stop()

            return if (useWebm) "video/webm" else "video/mp4"
        } finally {
            runCatching { muxer?.release() }
            runCatching { videoExtractor.release() }
            runCatching { audioExtractor.release() }
        }
    }

    private fun findTrack(extractor: MediaExtractor, mimePrefix: String): Triple<Int, MediaFormat, String>? {
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith(mimePrefix, ignoreCase = true)) {
                return Triple(i, format, mime)
            }
        }
        return null
    }

    private fun copySamples(
        extractor: MediaExtractor,
        muxer: MediaMuxer,
        muxerTrackIndex: Int,
        format: MediaFormat
    ) {
        val maxInput = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
            format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceAtLeast(DEFAULT_BUFFER_SIZE)
        } else {
            DEFAULT_BUFFER_SIZE
        }
        val buffer = ByteBuffer.allocateDirect(maxInput)
        val bufferInfo = MediaCodec.BufferInfo()
        var lastPtsUs = -1L

        while (true) {
            buffer.clear()
            val sampleSize = extractor.readSampleData(buffer, 0)
            if (sampleSize < 0) break

            val rawPts = extractor.sampleTime
            val safePts = if (rawPts < 0L) {
                (lastPtsUs + 1L).coerceAtLeast(0L)
            } else if (rawPts <= lastPtsUs) {
                lastPtsUs + 1L
            } else {
                rawPts
            }
            lastPtsUs = safePts

            bufferInfo.offset = 0
            bufferInfo.size = sampleSize
            bufferInfo.presentationTimeUs = safePts
            bufferInfo.flags = extractor.sampleFlags

            muxer.writeSampleData(muxerTrackIndex, buffer, bufferInfo)
            extractor.advance()
        }
    }

    /**
     * Decodes any audio track (M4A/AAC, WebM/Opus, MP4) via MediaExtractor + hardware MediaCodec
     * and encodes PCM ShortArray chunks directly into MP3 using native ARM C libandroidlame.so.
     */
    fun convertAudioToMp3(
        sourceFile: File,
        outputMp3File: File,
        bitrateKbps: Int = 128,
        shouldContinue: () -> Boolean = { true },
        onProgress: (percent: Int) -> Unit = {}
    ) {
        synchronized(nativeLameLock) {
            val extractor = MediaExtractor()
            var decoder: MediaCodec? = null
            var androidLame: AndroidLame? = null
            var mp3Out: BufferedOutputStream? = null

            try {
                extractor.setDataSource(sourceFile.absolutePath)
                val (trackIndex, trackFormat, trackMime) = findTrack(extractor, "audio/")
                    ?: throw IllegalStateException("Downloaded stream contains no decodable audio track")

                extractor.selectTrack(trackIndex)
                val durationUs = if (trackFormat.containsKey(MediaFormat.KEY_DURATION)) {
                    trackFormat.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(0L)
                } else {
                    0L
                }

                var currentSampleRate = if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                    trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
                } else {
                    44100
                }
                var currentChannels = if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                    trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
                } else {
                    2
                }
                var currentPcmEncoding = AudioFormat.ENCODING_PCM_16BIT

                outputMp3File.parentFile?.mkdirs()
                if (outputMp3File.exists()) outputMp3File.delete()
                mp3Out = BufferedOutputStream(FileOutputStream(outputMp3File), MP3_OUTPUT_STREAM_BUFFER)

                decoder = MediaCodec.createDecoderByType(trackMime)
                decoder.configure(trackFormat, null, null, 0)
                decoder.start()

                val bufferInfo = MediaCodec.BufferInfo()
                var pcmShorts = ShortArray(32 * 1024)
                var mp3OutBuf = ByteArray(64 * 1024)
                var inputDone = false
                var outputDone = false
                var synced = false
                var lastReportedPct = -1
                var lastProgressTime = 0L

                onProgress(0)

                while (!outputDone && shouldContinue()) {
                    val timeoutUs = if (synced) 0L else 10_000L
                    var didWork = false

                    if (!inputDone) {
                        val inIdx = decoder.dequeueInputBuffer(timeoutUs)
                        if (inIdx >= 0) {
                            didWork = true
                            val inBuf = decoder.getInputBuffer(inIdx)
                            val sampleSize = if (inBuf != null) {
                                inBuf.clear()
                                extractor.readSampleData(inBuf, 0)
                            } else {
                                -1
                            }
                            if (sampleSize < 0) {
                                decoder.queueInputBuffer(
                                    inIdx,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                val pts = extractor.sampleTime.coerceAtLeast(0L)
                                decoder.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                                extractor.advance()
                            }
                        }
                    }

                    var draining = true
                    while (draining && shouldContinue()) {
                        val outIdx = decoder.dequeueOutputBuffer(bufferInfo, if (synced) 0L else 10_000L)
                        when {
                            outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                                draining = false
                            }
                            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                synced = true
                                didWork = true
                                val outFmt = decoder.outputFormat
                                if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                    currentSampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
                                }
                                if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                    currentChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                                }
                                if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                                    currentPcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                                }
                            }
                            outIdx >= 0 -> {
                                synced = true
                                didWork = true
                                try {
                                    val outBuf = decoder.getOutputBuffer(outIdx)
                                    val chunkBytes = bufferInfo.size
                                    if (outBuf != null && chunkBytes > 0) {
                                        val effectiveChannels = currentChannels.coerceIn(1, 2)
                                        if (androidLame == null) {
                                            val builder = LameBuilder()
                                                .setInSampleRate(currentSampleRate)
                                                .setOutSampleRate(currentSampleRate)
                                                .setOutChannels(effectiveChannels)
                                                .setOutBitrate(bitrateKbps)
                                                .setQuality(7)
                                            builder.setMode(
                                                if (effectiveChannels == 1) LameBuilder.Mode.MONO
                                                else LameBuilder.Mode.JSTEREO
                                            )
                                            androidLame = builder.build()
                                        }

                                        val rawCh = currentChannels.coerceAtLeast(1)
                                        val isFloatPcm = currentPcmEncoding == AudioFormat.ENCODING_PCM_FLOAT
                                        val bytesPerSample = if (isFloatPcm) 4 else 2
                                        val samplesPerChannel = chunkBytes / (rawCh * bytesPerSample)

                                        if (samplesPerChannel > 0) {
                                            val neededShorts = samplesPerChannel * effectiveChannels
                                            if (neededShorts > pcmShorts.size) {
                                                pcmShorts = ShortArray(neededShorts)
                                            }

                                            outBuf.position(bufferInfo.offset)
                                            outBuf.limit(bufferInfo.offset + chunkBytes)
                                            outBuf.order(ByteOrder.LITTLE_ENDIAN)

                                            if (isFloatPcm) {
                                                val floatBuf = outBuf.asFloatBuffer()
                                                for (i in 0 until samplesPerChannel) {
                                                    val l = (floatBuf.get(i * rawCh).coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
                                                    if (effectiveChannels == 1) {
                                                        pcmShorts[i] = l
                                                    } else {
                                                        val r = (floatBuf.get(i * rawCh + 1).coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
                                                        pcmShorts[i * 2] = l
                                                        pcmShorts[i * 2 + 1] = r
                                                    }
                                                }
                                            } else if (rawCh == effectiveChannels) {
                                                outBuf.asShortBuffer().get(pcmShorts, 0, neededShorts)
                                            } else {
                                                val shortView = outBuf.asShortBuffer()
                                                for (i in 0 until samplesPerChannel) {
                                                    pcmShorts[i * 2] = shortView.get(i * rawCh)
                                                    pcmShorts[i * 2 + 1] = shortView.get(i * rawCh + 1)
                                                }
                                            }

                                            val neededMp3Bytes = (samplesPerChannel * 5) / 4 + 7200
                                            if (neededMp3Bytes > mp3OutBuf.size) {
                                                mp3OutBuf = ByteArray(neededMp3Bytes)
                                            }

                                            val encoded = if (effectiveChannels == 1) {
                                                androidLame!!.encode(pcmShorts, pcmShorts, samplesPerChannel, mp3OutBuf)
                                            } else {
                                                androidLame!!.encodeBufferInterLeaved(pcmShorts, samplesPerChannel, mp3OutBuf)
                                            }
                                            if (encoded > 0) {
                                                mp3Out.write(mp3OutBuf, 0, encoded)
                                            } else if (encoded < 0) {
                                                throw IllegalStateException("Native LAME encode error ($encoded)")
                                            }
                                        }

                                        if (durationUs > 0L) {
                                            val now = System.currentTimeMillis()
                                            if (now - lastProgressTime >= 250L) {
                                                val pct = ((bufferInfo.presentationTimeUs * 100L) / durationUs)
                                                    .toInt()
                                                    .coerceIn(0, 99)
                                                if (pct > lastReportedPct) {
                                                    lastReportedPct = pct
                                                    lastProgressTime = now
                                                    onProgress(pct)
                                                }
                                            }
                                        }
                                    }
                                } finally {
                                    decoder.releaseOutputBuffer(outIdx, false)
                                }

                                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                    outputDone = true
                                    draining = false
                                }
                            }
                        }
                    }

                    if (!didWork && !outputDone) {
                        Thread.yield()
                    }
                }

                if (!shouldContinue()) {
                    throw IllegalStateException("MP3 conversion interrupted")
                }

                val flushed = androidLame?.flush(mp3OutBuf) ?: 0
                if (flushed > 0) {
                    mp3Out.write(mp3OutBuf, 0, flushed)
                }
                mp3Out.flush()
                onProgress(100)

                if (!outputMp3File.exists() || outputMp3File.length() == 0L) {
                    throw IllegalStateException("MP3 encoding produced an empty file")
                }
            } finally {
                runCatching { mp3Out?.close() }
                runCatching { androidLame?.close() }
                runCatching { decoder?.stop() }
                runCatching { decoder?.release() }
                runCatching { extractor.release() }
            }
        }
    }
}

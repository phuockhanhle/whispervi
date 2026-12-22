package com.phuockhanhle.whispervi

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.phuockhanhle.whispervi.core.Resampler
import com.phuockhanhle.whispervi.core.SAMPLE_RATE
import com.phuockhanhle.whispervi.core.pcm16ToFloat
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

/** Decodes any audio or video file that Android can play. */
class FileSource(private val context: Context, private val uri: Uri) : AudioSource {
    /** Zero until known. Some files do not say. */
    @Volatile var durationMs = 0L
        private set
    @Volatile private var running = false
    private var worker: Thread? = null

    override fun start(onAudio: (FloatArray) -> Unit, onEnd: (String?) -> Unit) {
        running = true
        worker = thread(name = "file-decoder") {
            val problem = try {
                decode(onAudio)
                null
            } catch (_: IOException) {
                "This file could not be opened. It may be damaged or in an unsupported format."
            } catch (_: SecurityException) {
                "Android no longer allows access to this file. Please choose it again."
            } catch (_: RuntimeException) { // MediaCodec reports bad data this way.
                "This file could not be decoded. It may be damaged or in an unsupported format."
            }
            if (running) onEnd(problem)
        }
    }

    override fun stopAndWait() {
        running = false
        worker?.join()
    }

    private fun decode(onAudio: (FloatArray) -> Unit) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IOException("No audio track")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            if (format.containsKey(MediaFormat.KEY_DURATION)) {
                durationMs = format.getLong(MediaFormat.KEY_DURATION) / 1000
            }
            val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                run(extractor, codec, onAudio)
            } finally {
                codec.release()
            }
        } finally {
            extractor.release()
        }
    }

    private fun run(extractor: MediaExtractor, codec: MediaCodec, onAudio: (FloatArray) -> Unit) {
        val info = MediaCodec.BufferInfo()
        val output = Batches(onAudio)
        var converter: Converter? = null
        var inputDone = false
        while (running) {
            if (!inputDone) {
                val index = codec.dequeueInputBuffer(WAIT_US)
                if (index >= 0) {
                    val size = extractor.readSampleData(codec.getInputBuffer(index)!!, 0)
                    inputDone = size < 0
                    if (inputDone) {
                        codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    } else {
                        codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val index = codec.dequeueOutputBuffer(info, WAIT_US)
            // The decoder knows the real format best, and may only report it here.
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                converter?.let { output.add(it.finish()) }
                converter = Converter(codec.outputFormat)
            }
            if (index < 0) continue
            if (info.size > 0) {
                val data = codec.getOutputBuffer(index)!!
                data.position(info.offset).limit(info.offset + info.size)
                val current = converter ?: Converter(codec.outputFormat).also { converter = it }
                output.add(current.convert(data))
            }
            codec.releaseOutputBuffer(index, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                converter?.let { output.add(it.finish()) }
                output.flush()
                return
            }
        }
    }

    private class Converter(format: MediaFormat) {
        private val floats = format.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
            format.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
        private val resampler = Resampler(
            format.getInteger(MediaFormat.KEY_SAMPLE_RATE), format.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
        )

        fun convert(data: ByteBuffer): FloatArray {
            if (floats) {
                val source = data.order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                return resampler.accept(FloatArray(source.remaining()).also { source.get(it) })
            }
            return resampler.accept(pcm16ToFloat(ByteArray(data.remaining()).also { data.get(it) }))
        }

        fun finish() = resampler.finish()
    }

    /** Decoders return tiny pieces. This joins them into 100 ms, like the microphone. */
    private class Batches(private val onAudio: (FloatArray) -> Unit) {
        private val batch = FloatArray(SAMPLE_RATE / 10)
        private var filled = 0

        fun add(samples: FloatArray) {
            for (s in samples) {
                batch[filled++] = s
                if (filled == batch.size) flush()
            }
        }

        fun flush() {
            if (filled > 0) onAudio(batch.copyOf(filled))
            filled = 0
        }
    }

    private companion object {
        const val WAIT_US = 10_000L
    }
}

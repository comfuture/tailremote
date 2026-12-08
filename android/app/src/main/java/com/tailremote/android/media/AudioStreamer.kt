package com.tailremote.android.media

import android.Manifest
import android.annotation.TargetApi
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.util.Log
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList

/**
 * System audio for viewers that turn sound on: AudioPlaybackCapture (Android 10+) feeds the
 * platform Opus encoder, producing one 20 ms packet per RTP tick like the desktop hosts.
 *
 * Android only exposes playback from apps that allow capture (media, games); calls and
 * protected content stay silent.
 */
class AudioStreamer(private val context: Context, private val projection: MediaProjection) {

    fun interface Sink {
        /** Called on the audio thread; [buffer] is only valid during the call. */
        fun onAudioPacket(buffer: ByteBuffer, offset: Int, size: Int, rtpTimestamp: Int)
    }

    private val sinks = CopyOnWriteArrayList<Sink>()
    /** One capture run. Its own stop flag keeps a stopping worker apart from its replacement. */
    private class Worker {
        @Volatile var running = true
        lateinit var thread: Thread
    }

    private var worker: Worker? = null

    val available: Boolean
        get() = Build.VERSION.SDK_INT >= 29 &&
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun addSink(sink: Sink) {
        if (!available || Build.VERSION.SDK_INT < 29) return
        synchronized(this) {
            sinks.addIfAbsent(sink)
            if (worker == null) {
                val next = Worker()
                next.thread = Thread({ capture(next) }, "audio-capture")
                worker = next
                next.thread.start()
            }
        }
    }

    fun removeSink(sink: Sink) {
        val stopping = synchronized(this) {
            sinks.remove(sink)
            if (sinks.isEmpty()) detachWorker() else null
        }
        join(stopping)
    }

    fun stop() {
        val stopping = synchronized(this) {
            sinks.clear()
            detachWorker()
        }
        join(stopping)
    }

    /** Signals the current worker to finish. Call with the monitor held; join outside it. */
    private fun detachWorker(): Worker? {
        val current = worker ?: return null
        current.running = false
        worker = null
        return current
    }

    private fun join(stopping: Worker?) {
        val t = stopping?.thread ?: return
        if (t !== Thread.currentThread()) {
            try { t.join(1000) } catch (_: InterruptedException) {}
        }
    }

    @TargetApi(29)
    private fun capture(self: Worker) {
        var record: AudioRecord? = null
        var encoder: MediaCodec? = null
        try {
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            @Suppress("MissingPermission")
            record = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(FRAME_BYTES * 8)
                .setAudioPlaybackCaptureConfig(config)
                .build()
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).apply {
                configure(
                    MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, SAMPLE_RATE, 2).apply {
                        setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAME_BYTES)
                    },
                    null, null, MediaCodec.CONFIGURE_FLAG_ENCODE,
                )
                start()
            }
            record.startRecording()

            val pcm = ByteArray(FRAME_BYTES)
            val info = MediaCodec.BufferInfo()
            var rtp = 0
            var ptsUs = 0L
            while (self.running) {
                var filled = 0
                while (filled < FRAME_BYTES && self.running) {
                    val got = record.read(pcm, filled, FRAME_BYTES - filled)
                    if (got <= 0) return
                    filled += got
                }
                if (!self.running) break
                val inIndex = encoder.dequeueInputBuffer(20_000)
                if (inIndex >= 0) {
                    encoder.getInputBuffer(inIndex)?.apply { clear(); put(pcm, 0, FRAME_BYTES) }
                    encoder.queueInputBuffer(inIndex, 0, FRAME_BYTES, ptsUs, 0)
                    ptsUs += 20_000
                }
                while (true) {
                    val outIndex = encoder.dequeueOutputBuffer(info, 0)
                    if (outIndex < 0) break
                    val out = encoder.getOutputBuffer(outIndex)
                    // The first buffers carry the Ogg-style Opus headers, not audio.
                    if (out != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        for (sink in sinks) sink.onAudioPacket(out, info.offset, info.size, rtp)
                        rtp += FRAME_SAMPLES
                    }
                    encoder.releaseOutputBuffer(outIndex, false)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Audio capture stopped", e)
        } finally {
            try { record?.stop() } catch (_: Exception) {}
            try { record?.release() } catch (_: Exception) {}
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            // Died on its own (capture refused, encoder error): let the next viewer start a new one.
            synchronized(this) {
                if (worker === self) worker = null
            }
        }
    }

    private companion object {
        const val TAG = "TailRemote"
        const val SAMPLE_RATE = 48_000
        const val FRAME_SAMPLES = 960 // 20 ms
        const val FRAME_BYTES = FRAME_SAMPLES * 2 * 2 // stereo, 16-bit
    }
}

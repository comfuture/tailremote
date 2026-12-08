package com.tailremote.android.media

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Mirrors the default display into a hardware H.264 encoder and fans the Annex B access units
 * out to every viewer session.
 *
 * MediaProjection (Android 14+) allows a single VirtualDisplay per consent, so there is one
 * capture and one encoder shared by all sessions, unlike the per-session pipelines on desktop.
 * The VirtualDisplay renders straight into the encoder's input Surface (zero copy); the encoder
 * only runs while at least one session is attached.
 */
class ScreenStreamer(
    context: Context,
    private val projection: MediaProjection,
    private val maxLongSide: Int,
    private val listener: Listener,
) {
    interface Listener {
        /** The stream size changed (rotation, fold). Sessions should renegotiate. */
        fun onGeometryChanged()
        /** The user or the system revoked screen capture. */
        fun onProjectionStopped()
    }

    interface Sink {
        /** True when the viewer negotiated H.264 Main/High, false for Constrained Baseline. */
        val wantsHighProfile: Boolean
        /** Called on the encoder thread; [buffer] is only valid during the call. */
        fun onVideoFrame(buffer: ByteBuffer, offset: Int, size: Int, rtpTimestamp: Int, keyframe: Boolean)
    }

    data class Geometry(
        val width: Int,
        val height: Int,
        val screenWidth: Int,
        val screenHeight: Int,
        val densityDpi: Int,
        val refreshRate: Int,
    )

    class Stats(val encoder: String, val frames: Int, val width: Int, val height: Int,
                val bitrate: Int, val fps: Int, val error: String)

    private val appContext = context.applicationContext
    private val displayManager = appContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val thread = HandlerThread("screen-encoder").apply { start() }
    private val handler = Handler(thread.looper)
    private val sinks = CopyOnWriteArrayList<Sink>()

    @Volatile var geometry: Geometry = measure()
        private set
    @Volatile private var stopped = false

    // Everything below is confined to the encoder thread.
    private var virtualDisplay: VirtualDisplay? = null
    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var codecHigh = false
    private var codecFps = 0
    private var parameterSets: ByteArray? = null
    private var scratch: ByteBuffer = ByteBuffer.allocateDirect(256 * 1024)
    private var lastRtp = 0
    private var keyframeWanted = false
    private var kickStage = 0
    private var restartAttempts = 0

    @Volatile private var targetBitrate = 4_000_000
    @Volatile private var targetFps = 60
    @Volatile private var appliedBitrate = 0
    @Volatile private var encoderName = ""
    @Volatile private var frames = 0
    @Volatile private var error = ""

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (stopped) return
            release()
            listener.onProjectionStopped()
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) handler.post(::applyGeometry)
        }
    }

    /** Creates the capture. Throws if the projection token is no longer valid. */
    fun start() {
        val g = geometry
        // Android 14+ requires the callback before the virtual display exists.
        projection.registerCallback(projectionCallback, handler)
        try {
            virtualDisplay = projection.createVirtualDisplay(
                "TailRemote", g.width, g.height, g.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, null, null, handler,
            ) ?: throw IllegalStateException("Screen capture is unavailable")
        } catch (e: Exception) {
            // Do not leave the callback and the encoder thread behind a capture that never began.
            stop()
            throw e
        }
        displayManager.registerDisplayListener(displayListener, handler)
    }

    fun stop() {
        if (stopped) return
        release()
        try { projection.stop() } catch (_: Exception) {}
    }

    private fun release() {
        stopped = true
        try { displayManager.unregisterDisplayListener(displayListener) } catch (_: Exception) {}
        handler.post {
            stopEncoder()
            try { virtualDisplay?.release() } catch (_: Exception) {}
            virtualDisplay = null
            try { projection.unregisterCallback(projectionCallback) } catch (_: Exception) {}
            thread.quitSafely()
        }
    }

    fun addSink(sink: Sink) {
        sinks.addIfAbsent(sink)
        handler.post(::syncEncoder)
    }

    fun removeSink(sink: Sink) {
        sinks.remove(sink)
        handler.post(::syncEncoder)
    }

    fun requestKeyframe() {
        handler.post {
            forceSyncFrame()
            // Repeated requests must not push back the recovery already counting down.
            if (keyframeWanted || codec == null) return@post
            keyframeWanted = true
            kickStage = 0
            handler.postDelayed(keyframeWatchdog, KEYFRAME_WATCHDOG_MS)
        }
    }

    fun setBitrate(bps: Int) {
        targetBitrate = max(MIN_BITRATE, bps)
        handler.post(::applyBitrate)
    }

    fun setFps(fps: Int) {
        targetFps = fps.coerceIn(1, 120)
        handler.post(::syncEncoder)
    }

    fun stats() = Stats(encoderName, frames, geometry.width, geometry.height, appliedBitrate, targetFps, error)

    // ---- encoder thread ----

    private fun syncEncoder() {
        if (stopped) return
        if (sinks.isEmpty()) {
            stopEncoder()
            return
        }
        val high = sinks.all { it.wantsHighProfile }
        if (codec == null || high != codecHigh || targetFps != codecFps) {
            stopEncoder()
            startEncoder(high)
        }
    }

    private fun applyGeometry() {
        if (stopped) return
        val next = measure()
        if (next == geometry) return
        val sizeChanged = next.width != geometry.width || next.height != geometry.height
        geometry = next
        if (!sizeChanged) return
        stopEncoder()
        try {
            virtualDisplay?.resize(next.width, next.height, next.densityDpi)
        } catch (e: Exception) {
            error = "Resize failed: ${e.message}"
        }
        syncEncoder()
        listener.onGeometryChanged()
    }

    private fun startEncoder(high: Boolean) {
        val g = geometry
        val fps = targetFps
        val bitrate = targetBitrate
        var created: MediaCodec? = null
        var surface: Surface? = null
        try {
            created = createCodec(g, fps, bitrate, high)
            surface = created.createInputSurface()
            created.start()
            codec = created
            inputSurface = surface
            codecHigh = high
            codecFps = fps
            appliedBitrate = bitrate
            encoderName = created.name
            parameterSets = null
            error = ""
            // Attaching the surface makes the compositor render a fresh frame immediately.
            virtualDisplay?.surface = surface
        } catch (e: Exception) {
            Log.e(TAG, "Encoder start failed", e)
            error = "Encoder unavailable: ${e.message ?: e.javaClass.simpleName}"
            if (codec == null) {
                // Failed before the encoder was adopted: stopEncoder() does not know about it yet.
                try { created?.release() } catch (_: Exception) {}
                try { surface?.release() } catch (_: Exception) {}
            }
            stopEncoder()
            scheduleRestart()
        }
    }

    private fun createCodec(g: Geometry, fps: Int, bitrate: Int, high: Boolean): MediaCodec {
        fun format(withProfile: Boolean) = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, g.width, g.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            // Keyframes are produced on demand (PLI / new viewer), not on a timer.
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 3600)
            // Keep a still screen alive for late keyframe requests and packet-loss recovery.
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, IDLE_REPEAT_US)
            if (Build.VERSION.SDK_INT >= 29) {
                setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
            if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (withProfile) {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                setInteger(MediaFormat.KEY_LEVEL, avcLevel(g.width, g.height, fps))
            }
        }

        var lastFailure: Exception? = null
        for (withProfile in if (high) listOf(true, false) else listOf(false)) {
            val name = try {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(
                    MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, g.width, g.height),
                )
            } catch (_: Exception) {
                null
            }
            val created = if (name != null) MediaCodec.createByCodecName(name)
            else MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                val fmt = format(withProfile)
                val caps = created.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).encoderCapabilities
                if (caps.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)) {
                    fmt.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                }
                created.setCallback(codecCallback, handler)
                created.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return created
            } catch (e: Exception) {
                lastFailure = e
                try { created.release() } catch (_: Exception) {}
            }
        }
        throw lastFailure ?: IllegalStateException("No H.264 encoder")
    }

    private fun stopEncoder() {
        handler.removeCallbacks(keyframeWatchdog)
        handler.removeCallbacks(restartRunnable)
        keyframeWanted = false // a new encoder always opens with a keyframe
        val old = codec ?: return
        codec = null
        try { virtualDisplay?.surface = null } catch (_: Exception) {}
        try { old.stop() } catch (_: Exception) {}
        try { old.release() } catch (_: Exception) {}
        try { inputSurface?.release() } catch (_: Exception) {}
        inputSurface = null
        appliedBitrate = 0
    }

    private val restartRunnable = Runnable {
        if (!stopped && codec == null && sinks.isNotEmpty()) startEncoder(sinks.all { it.wantsHighProfile })
    }

    private fun scheduleRestart() {
        if (stopped || restartAttempts >= MAX_RESTARTS) return
        restartAttempts++
        handler.removeCallbacks(restartRunnable)
        handler.postDelayed(restartRunnable, 300L * restartAttempts)
    }

    private fun applyBitrate() {
        val c = codec ?: return
        val rate = targetBitrate
        if (rate == appliedBitrate) return
        try {
            c.setParameters(android.os.Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, rate) })
            appliedBitrate = rate
        } catch (_: Exception) {
        }
    }

    private fun forceSyncFrame() {
        val c = codec ?: return
        try {
            c.setParameters(android.os.Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (_: Exception) {
        }
    }

    /**
     * A surface-input encoder only emits when the screen changes (plus a few idle repeats), so a
     * keyframe request on a long-still screen would never be answered. Re-attaching the surface
     * forces one composition; if even that yields nothing, the encoder is rebuilt.
     */
    private val keyframeWatchdog = object : Runnable {
        override fun run() {
            if (stopped || !keyframeWanted || codec == null) return
            when (kickStage++) {
                0 -> {
                    try {
                        virtualDisplay?.surface = null
                        virtualDisplay?.surface = inputSurface
                    } catch (_: Exception) {
                    }
                    forceSyncFrame()
                    handler.postDelayed(this, KEYFRAME_WATCHDOG_MS * 2)
                }
                1 -> {
                    stopEncoder()
                    startEncoder(sinks.all { it.wantsHighProfile })
                }
            }
        }
    }

    private val codecCallback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(c: MediaCodec, index: Int) {}

        override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (c !== codec) return
            try {
                val buffer = c.getOutputBuffer(index)
                if (buffer != null && info.size > 0) {
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        val sets = ByteArray(info.size)
                        buffer.position(info.offset)
                        buffer.get(sets)
                        parameterSets = sets
                    } else {
                        deliver(buffer, info)
                    }
                }
            } finally {
                try { c.releaseOutputBuffer(index, false) } catch (_: Exception) {}
            }
        }

        override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
            if (c !== codec) return
            Log.e(TAG, "Encoder error", e)
            error = "Encoder error: ${e.diagnosticInfo}"
            stopEncoder()
            scheduleRestart()
        }

        override fun onOutputFormatChanged(c: MediaCodec, format: MediaFormat) {
            if (c !== codec || parameterSets != null) return
            val sps = format.getByteBuffer("csd-0") ?: return
            val pps = format.getByteBuffer("csd-1")
            val sets = ByteArray(sps.remaining() + (pps?.remaining() ?: 0))
            sps.duplicate().get(sets, 0, sps.remaining())
            pps?.duplicate()?.get(sets, sps.remaining(), pps.remaining())
            parameterSets = sets
        }
    }

    private fun deliver(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        val keyframe = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        // 90 kHz RTP clock from the capture timestamp, forced strictly increasing.
        var rtp = (info.presentationTimeUs * 9 / 100).toInt()
        if (frames > 0 && rtp - lastRtp <= 0) rtp = lastRtp + 1
        lastRtp = rtp

        var out = buffer
        var offset = info.offset
        var size = info.size
        val sets = parameterSets
        if (keyframe && sets != null) {
            // Browsers need SPS/PPS in-band with every IDR; MediaCodec sends them only once.
            val total = sets.size + info.size
            if (scratch.capacity() < total) scratch = ByteBuffer.allocateDirect(total + total / 2)
            scratch.clear()
            scratch.put(sets)
            buffer.limit(info.offset + info.size)
            buffer.position(info.offset)
            scratch.put(buffer)
            out = scratch
            offset = 0
            size = total
        }
        if (keyframe) {
            keyframeWanted = false
            restartAttempts = 0
            handler.removeCallbacks(keyframeWatchdog)
        }
        frames++
        for (sink in sinks) {
            try {
                sink.onVideoFrame(out, offset, size, rtp, keyframe)
            } catch (e: Exception) {
                Log.w(TAG, "Sink failed", e)
            }
        }
    }

    private fun measure(): Geometry {
        val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)
        val sw = max(2, metrics.widthPixels)
        val sh = max(2, metrics.heightPixels)
        val (w, h) = fitEncoder(sw, sh)
        // Viewers pick 30/60/90/120; mobile H.264 encoders are dependable up to 60.
        val refresh = min(60, max(30, display.refreshRate.roundToInt()))
        return Geometry(w, h, sw, sh, metrics.densityDpi, refresh)
    }

    /** Scales to the configured long side and to a size the device's H.264 encoder accepts. */
    private fun fitEncoder(sw: Int, sh: Int): Pair<Int, Int> {
        val caps = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) } }
                .map { it.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities }
        } catch (_: Exception) {
            emptyList()
        }
        var limit = min(maxLongSide, max(sw, sh))
        while (true) {
            val scale = limit.toDouble() / max(sw, sh)
            val w = max(2, (sw * scale).roundToInt() and 1.inv())
            val h = max(2, (sh * scale).roundToInt() and 1.inv())
            if (caps.isEmpty() || limit <= 640 || caps.any { it.isSizeSupported(w, h) }) return w to h
            limit = limit * 7 / 8
        }
    }

    private fun avcLevel(width: Int, height: Int, fps: Int): Int {
        val mbs = ((width + 15) / 16) * ((height + 15) / 16)
        val rate = mbs.toLong() * fps
        return when {
            mbs <= 3600 && rate <= 108_000 -> MediaCodecInfo.CodecProfileLevel.AVCLevel31
            mbs <= 5120 && rate <= 216_000 -> MediaCodecInfo.CodecProfileLevel.AVCLevel32
            mbs <= 8192 && rate <= 245_760 -> MediaCodecInfo.CodecProfileLevel.AVCLevel4
            mbs <= 8704 && rate <= 522_240 -> MediaCodecInfo.CodecProfileLevel.AVCLevel42
            mbs <= 22_080 && rate <= 589_824 -> MediaCodecInfo.CodecProfileLevel.AVCLevel5
            mbs <= 36_864 && rate <= 983_040 -> MediaCodecInfo.CodecProfileLevel.AVCLevel51
            else -> MediaCodecInfo.CodecProfileLevel.AVCLevel52
        }
    }

    private companion object {
        const val TAG = "TailRemote"
        const val MIN_BITRATE = 300_000
        const val IDLE_REPEAT_US = 250_000L
        const val KEYFRAME_WATCHDOG_MS = 350L
        const val MAX_RESTARTS = 5
    }
}

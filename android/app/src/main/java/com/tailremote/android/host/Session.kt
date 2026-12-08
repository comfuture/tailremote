package com.tailremote.android.host

import android.os.SystemClock
import com.tailremote.android.media.AudioStreamer
import com.tailremote.android.media.ScreenStreamer
import com.tailremote.android.rtc.TailRtc
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

/**
 * One viewer: a TailRTC transport fed by the shared screen (and audio) streamers.
 * Counterpart of windows/host/Session.cpp.
 */
class Session(
    val id: String,
    val owner: String,
    val hostIp: String,
    private val host: Callbacks,
    fps: Int,
    maxBitrate: Int,
) : TailRtc.Listener, ScreenStreamer.Sink, AudioStreamer.Sink {

    /** Implemented by [Host]. Invoked from TailRTC's I/O thread, so nothing here may block. */
    interface Callbacks {
        fun attachVideo(session: Session)
        fun detach(session: Session)
        fun setAudio(session: Session, enabled: Boolean)
        fun requestKeyframe()
        fun ratesChanged()
        fun input(session: Session, message: String)
        fun startBitrate(fps: Int): Int
    }

    @Volatile var fps = fps
        private set
    @Volatile var maxBitrate = maxBitrate
        private set
    private val target = AtomicInteger(min(START_CAP, max(MIN_BITRATE, maxBitrate)))
    private val rtc = TailRtc(this, MIN_BITRATE, max(MIN_BITRATE, maxBitrate))
    private val negotiation = Any()
    private val created = SystemClock.elapsedRealtime()
    private val closed = AtomicBoolean(false)
    private val lastKeyframeRequest = AtomicLong(0)

    @Volatile private var offered = false
    @Volatile private var connected = false
    @Volatile private var dead = false
    @Volatile private var dataChannelOpen = false
    @Volatile private var highProfile = false
    @Volatile var connectedAt = 0L
        private set
    private var remoteUfrag = ""
    private var remotePwd = ""

    override val wantsHighProfile: Boolean get() = highProfile

    /** Bitrate this viewer's link can carry right now (BWE), capped by its own limit. */
    val targetBitrate: Int get() = min(target.get(), max(MIN_BITRATE, maxBitrate))

    fun answer(offer: String, audio: Boolean): String = synchronized(negotiation) {
        check(!closed.get()) { "Session is closed" }
        require(hostIp.isNotEmpty()) { "No local network interface IP available" }
        val ufrag = sdpAttribute(offer, "a=ice-ufrag:")
        val pwd = sdpAttribute(offer, "a=ice-pwd:")
        val sdp: String
        if (!offered) {
            rtc.configure("H264", tailscaleOnly = false)
            rtc.setBitrateLimits(MIN_BITRATE, max(MIN_BITRATE, maxBitrate))
            sdp = try {
                rtc.answer(offer, hostIp, renegotiate = false)
            } catch (e: TailRtc.OfferException) {
                throw IllegalArgumentException("Invalid SDP offer (code ${e.code})")
            }
            remoteUfrag = ufrag
            remotePwd = pwd
            offered = true
            val stats = rtc.stats()
            // Only a High (64xx) answer may get High; Main and Baseline viewers get the encoder's
            // default Baseline stream, which every H.264 decoder accepts.
            highProfile = stats?.profileLevelId.orEmpty().lowercase().startsWith("64")
            target.set(min(host.startBitrate(fps), max(MIN_BITRATE, maxBitrate)))
            host.attachVideo(this)
            host.setAudio(this, audio && stats?.audioEnabled == true)
        } else {
            if ((remoteUfrag.isNotEmpty() && ufrag.isNotEmpty() && ufrag != remoteUfrag) ||
                (remotePwd.isNotEmpty() && pwd.isNotEmpty() && pwd != remotePwd)) {
                throw IllegalArgumentException("ICE restart requires a new session")
            }
            sdp = try {
                rtc.answer(offer, hostIp, renegotiate = true)
            } catch (e: TailRtc.OfferException) {
                throw IllegalArgumentException("SDP renegotiation failed (code ${e.code})")
            }
            host.setAudio(this, audio && rtc.stats()?.audioEnabled == true)
        }
        sdp
    }

    fun updateStream(fps: Int?, maxBitrate: Int?) = synchronized(negotiation) {
        check(offered) { "Stream is not ready" }
        if (fps != null) this.fps = fps
        if (maxBitrate != null) {
            this.maxBitrate = maxBitrate
            rtc.setBitrateLimits(MIN_BITRATE, max(MIN_BITRATE, maxBitrate))
        }
        host.ratesChanged()
    }

    fun sendMessage(text: String) {
        if (dataChannelOpen && !closed.get()) rtc.sendMessage(text)
    }

    val expired: Boolean
        get() = dead || (!connected && SystemClock.elapsedRealtime() - created > CONNECT_TIMEOUT_MS)

    val connectionState: String
        get() = when {
            dead || closed.get() -> "closed"
            connected -> "connected"
            offered -> "connecting"
            else -> "new"
        }

    val iceState: String
        get() = when {
            dead || closed.get() -> "closed"
            connected || rtc.stats()?.iceConnected == true -> "connected"
            offered -> "checking"
            else -> "new"
        }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        host.detach(this)
        rtc.close()
    }

    // ---- ScreenStreamer.Sink / AudioStreamer.Sink (encoder threads) ----

    override fun onVideoFrame(buffer: ByteBuffer, offset: Int, size: Int, rtpTimestamp: Int, keyframe: Boolean) {
        if (!closed.get()) rtc.sendVideo(buffer, offset, size, rtpTimestamp, keyframe, hevc = false)
    }

    override fun onAudioPacket(buffer: ByteBuffer, offset: Int, size: Int, rtpTimestamp: Int) {
        if (!closed.get()) rtc.sendAudio(buffer, offset, size, rtpTimestamp)
    }

    // ---- TailRtc.Listener (TailRTC I/O thread) ----

    override fun onConnected() {
        connected = true
        connectedAt = SystemClock.elapsedRealtime()
        host.requestKeyframe()
    }

    override fun onDisconnected() {
        dead = true
    }

    override fun onRequestKeyframe() = host.requestKeyframe()

    override fun onTargetBitrate(bps: Int) {
        target.set(max(MIN_BITRATE, bps))
        host.ratesChanged()
    }

    override fun onDataChannelOpen(label: String) {
        if (label != "mouse") dataChannelOpen = true
    }

    override fun onDataChannelMessage(text: String) {
        if (text == "request-keyframe") {
            val now = SystemClock.elapsedRealtime()
            val prev = lastKeyframeRequest.get()
            if (now - prev >= 300 && lastKeyframeRequest.compareAndSet(prev, now)) host.requestKeyframe()
            return
        }
        host.input(this, text)
    }

    private fun sdpAttribute(sdp: String, key: String): String {
        for (line in sdp.lineSequence()) {
            if (line.startsWith(key)) return line.substring(key.length).trim()
        }
        return ""
    }

    companion object {
        const val MIN_BITRATE = 300_000
        private const val START_CAP = 4_000_000
        private const val CONNECT_TIMEOUT_MS = 40_000L
    }
}

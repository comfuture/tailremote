package com.tailremote.android.rtc

import java.nio.ByteBuffer

/**
 * Kotlin handle for one TailRTC session (ICE/DTLS/SRTP/SCTP) from the shared `tailrtc/` C engine.
 *
 * Listener methods run on TailRTC's I/O thread. They must return quickly and must not take a
 * lock that is held while [close] runs, because [close] joins that thread.
 */
class TailRtc(
    private val listener: Listener,
    minBitrate: Int,
    maxBitrate: Int,
    mtu: Int = 1200,
) : AutoCloseable {

    interface Listener {
        fun onConnected()
        fun onDisconnected()
        fun onRequestKeyframe()
        fun onTargetBitrate(bps: Int)
        fun onDataChannelOpen(label: String)
        fun onDataChannelMessage(text: String)
    }

    data class Stats(
        val connected: Boolean,
        val iceConnected: Boolean,
        val hevc: Boolean,
        val audioEnabled: Boolean,
        val audioStereo: Boolean,
        val targetBitrate: Int,
        val dataChannelOpen: Boolean,
        val framesSent: Long,
        val profileLevelId: String,
    )

    class OfferException(val code: Int) : Exception("SDP negotiation failed (code $code)")

    private val lock = Any()
    private var handle: Long = nativeCreate(minBitrate, maxBitrate, mtu)

    init {
        check(handle != 0L) { "TailRTC initialization failed" }
    }

    fun configure(codec: String, tailscaleOnly: Boolean) = withHandle {
        nativeConfigure(it, codec, tailscaleOnly)
    }

    fun setBitrateLimits(minBps: Int, maxBps: Int) = withHandle {
        nativeSetBitrateLimits(it, minBps, maxBps)
    }

    /** Answers the first offer, or renegotiates (late audio) on an established session. */
    fun answer(offerSdp: String, hostIp: String, renegotiate: Boolean): String {
        val result = IntArray(1)
        val answer = withHandle { nativeOffer(it, offerSdp, hostIp, renegotiate, result) }
        return answer ?: throw OfferException(result[0])
    }

    /** [buffer] must be a direct buffer holding one Annex B access unit. */
    fun sendVideo(buffer: ByteBuffer, offset: Int, length: Int, rtpTimestamp: Int, keyframe: Boolean, hevc: Boolean): Int =
        withHandle { nativeSendVideo(it, buffer, offset, length, rtpTimestamp, keyframe, hevc) } ?: -1

    /** [buffer] must be a direct buffer holding one Opus packet. */
    fun sendAudio(buffer: ByteBuffer, offset: Int, length: Int, rtpTimestamp: Int): Int =
        withHandle { nativeSendAudio(it, buffer, offset, length, rtpTimestamp) } ?: -1

    fun sendMessage(text: String): Boolean =
        (withHandle { nativeSendMessage(it, text.toByteArray(Charsets.UTF_8)) } ?: -1) == 0

    fun stats(): Stats? {
        val raw = LongArray(8)
        val profile = withHandle { nativeStats(it, raw) } ?: return null
        return Stats(
            connected = raw[0] != 0L,
            iceConnected = raw[1] != 0L,
            hevc = raw[2] == 1L,
            audioEnabled = raw[3] != 0L,
            audioStereo = raw[4] != 0L,
            targetBitrate = raw[5].toInt(),
            dataChannelOpen = raw[6] != 0L,
            framesSent = raw[7],
            profileLevelId = profile,
        )
    }

    override fun close() {
        val h: Long
        synchronized(lock) {
            h = handle
            handle = 0L
        }
        if (h != 0L) nativeDestroy(h)
    }

    // Native calls hold the lock so close() can never free the session underneath them.
    // close() itself destroys outside the lock: callbacks arriving meanwhile see a null handle.
    private inline fun <T> withHandle(block: (Long) -> T): T? {
        synchronized(lock) {
            val h = handle
            if (h == 0L) return null
            return block(h)
        }
    }

    // Called from tailrtc_jni.c by name.
    @Suppress("unused") private fun onNativeConnected() = listener.onConnected()
    @Suppress("unused") private fun onNativeDisconnected() = listener.onDisconnected()
    @Suppress("unused") private fun onNativeRequestKeyframe() = listener.onRequestKeyframe()
    @Suppress("unused") private fun onNativeTargetBitrate(bps: Int) = listener.onTargetBitrate(bps)
    @Suppress("unused") private fun onNativeDataChannelOpen(label: ByteArray) =
        listener.onDataChannelOpen(String(label, Charsets.UTF_8))
    @Suppress("unused") private fun onNativeDataChannelMessage(data: ByteArray) =
        listener.onDataChannelMessage(String(data, Charsets.UTF_8))

    private external fun nativeCreate(minBitrate: Int, maxBitrate: Int, mtu: Int): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeConfigure(handle: Long, codec: String, tailscaleOnly: Boolean)
    private external fun nativeSetBitrateLimits(handle: Long, minBps: Int, maxBps: Int)
    private external fun nativeOffer(handle: Long, offer: String, hostIp: String, renegotiate: Boolean, result: IntArray): String?
    private external fun nativeSendVideo(handle: Long, buffer: ByteBuffer, offset: Int, length: Int, rtpTs: Int, keyframe: Boolean, hevc: Boolean): Int
    private external fun nativeSendAudio(handle: Long, buffer: ByteBuffer, offset: Int, length: Int, rtpTs: Int): Int
    private external fun nativeSendMessage(handle: Long, utf8: ByteArray): Int
    private external fun nativeStats(handle: Long, out: LongArray): String?

    companion object {
        init {
            System.loadLibrary("tailremote")
        }
    }
}

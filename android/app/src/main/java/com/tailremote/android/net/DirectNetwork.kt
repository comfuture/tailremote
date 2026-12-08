package com.tailremote.android.net

import android.os.SystemClock
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Passcode-protected listener, the Android counterpart of the desktop "Direct Network" mode
 * (windows/host/DirectNetwork.cpp). Android has no `tailscale serve`, so the phone is always
 * reached as http://<address>:<port>/?token=... over Tailscale, another VPN, or the LAN.
 */
object DirectNetwork {
    const val DEFAULT_PORT = 7444
    const val COOKIE = "tr_direct"

    data class Interface(val name: String, val address: String, val label: String)

    fun isValidPort(port: Int) = port in 1024..65535 && port != 7443 && port != 17581

    fun generateToken(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        return MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    }

    fun cookieValid(cookieHeader: String, token: String): Boolean {
        if (token.isEmpty() || cookieHeader.isEmpty()) return false
        for (part in cookieHeader.split(';')) {
            val eq = part.indexOf('=')
            if (eq > 0 && part.substring(0, eq).trim() == COOKIE) {
                return constantTimeEquals(part.substring(eq + 1).trim(), token)
            }
        }
        return false
    }

    fun makeCookie(token: String) = "$COOKIE=$token; HttpOnly; SameSite=Lax; Path=/"

    fun shareUrl(address: String, port: Int, token: String) = "http://$address:$port/?token=$token"

    /** Active IPv4 addresses, ordered LAN, VPN (Tailscale 100.64/10 and tunnels), then others. */
    fun interfaces(): List<Interface> {
        class Ranked(val iface: Interface, val rank: Int)
        val items = ArrayList<Ranked>()
        val seen = HashSet<String>()
        val all = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        for (nif in all) {
            val usable = try { nif.isUp && !nif.isLoopback } catch (_: Exception) { false }
            if (!usable) continue
            val name = nif.name ?: ""
            for (addr in nif.inetAddresses) {
                if (addr !is Inet4Address) continue
                val ip = addr.hostAddress ?: continue
                val o = addr.address.map { it.toInt() and 0xff }
                if (o[0] == 127 || (o[0] == 169 && o[1] == 254) || !seen.add(ip)) continue
                // Mobile carrier interfaces are not reachable from a viewer; hide them.
                // 192.0.0.0/29 is the carrier's IPv4-over-IPv6 (464XLAT) address, e.g. on "v4-rmnet2".
                if (name.contains("rmnet") || name.startsWith("ccmni") || name.startsWith("pdp") ||
                    (o[0] == 192 && o[1] == 0 && o[2] == 0)) continue
                val tunnel = name.startsWith("tun") || name.startsWith("wg") || name.startsWith("tailscale") ||
                    name.startsWith("ppp") || name.startsWith("ipsec")
                val cgnat = o[0] == 100 && o[1] in 64..127
                val kind = when {
                    cgnat || tunnel -> "VPN"
                    o[0] == 192 && o[1] == 168 -> "LAN"
                    o[0] == 10 || (o[0] == 172 && o[1] in 16..31) ->
                        if (name.startsWith("wlan") || name.startsWith("eth")) "LAN" else "Private"
                    else -> name.ifEmpty { "Network" }
                }
                val rank = when (kind) { "LAN" -> 0; "VPN" -> 1; "Private" -> 2; else -> 3 }
                items += Ranked(Interface(name.ifEmpty { ip }, ip, "$kind · $ip"), rank)
            }
        }
        return items.sortedWith(compareBy({ it.rank }, { it.iface.name }, { it.iface.address })).map { it.iface }
    }

    /**
     * Picks the local address to advertise as the ICE host candidate: the one the viewer already
     * reached over HTTP, else one sharing a prefix with the viewer, else the first active one.
     */
    fun resolveHostIp(hostHeader: String, clientIp: String): String {
        val active = interfaces()
        if (active.isEmpty()) return ""
        val host = stripPort(hostHeader)
        active.firstOrNull { it.address == host }?.let { return it.address }
        val parts = clientIp.split('.')
        if (parts.size == 4) {
            val prefix24 = "${parts[0]}.${parts[1]}.${parts[2]}."
            active.firstOrNull { it.address.startsWith(prefix24) }?.let { return it.address }
            val prefix16 = "${parts[0]}.${parts[1]}."
            active.firstOrNull { it.address.startsWith(prefix16) }?.let { return it.address }
        }
        return active.first().address
    }

    private fun stripPort(authority: String): String {
        if (authority.isEmpty()) return ""
        if (authority.startsWith("[")) {
            val end = authority.indexOf(']')
            return if (end > 0) authority.substring(1, end) else authority
        }
        val colon = authority.lastIndexOf(':')
        return if (colon >= 0) authority.substring(0, colon) else authority
    }

    /** Five wrong passcodes per minute per peer, like the desktop Direct listener. */
    class RateLimiter {
        private val failures = HashMap<String, ArrayDeque<Long>>()

        enum class Outcome { OK, WRONG, LIMITED }

        @Synchronized
        fun check(peer: String, candidate: String, token: String): Outcome {
            val now = SystemClock.elapsedRealtime()
            val list = failures.getOrPut(peer) { ArrayDeque() }
            while (list.isNotEmpty() && now - list.first() >= WINDOW_MS) list.removeFirst()
            if (list.size >= MAX_FAILURES) return Outcome.LIMITED
            if (constantTimeEquals(candidate, token)) {
                failures.remove(peer)
                return Outcome.OK
            }
            list.addLast(now)
            if (failures.size > 4096) failures.entries.removeAll { it.value.isEmpty() || now - it.value.last() >= WINDOW_MS }
            return Outcome.WRONG
        }

        private companion object {
            const val WINDOW_MS = 60_000L
            const val MAX_FAILURES = 5
        }
    }
}

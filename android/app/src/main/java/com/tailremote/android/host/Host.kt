package com.tailremote.android.host

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.media.projection.MediaProjection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import android.util.Log
import com.tailremote.android.BuildConfig
import com.tailremote.android.input.InputService
import com.tailremote.android.media.AudioStreamer
import com.tailremote.android.media.ScreenStreamer
import com.tailremote.android.net.DirectNetwork
import com.tailremote.android.net.HttpServer
import com.tailremote.android.net.HttpServer.Request
import com.tailremote.android.net.HttpServer.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.URLDecoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * The Android host: serves the shared browser viewer, answers WebRTC offers, and wires viewer
 * sessions to the screen capture and the input service.
 *
 * It implements the same HTTP contract as the desktop "Direct Network" listener
 * (windows/host/Host.cpp + HostRoutes.cpp), so the unmodified `web/` viewer works against it.
 */
class Host(context: Context, private val listener: Listener) : Session.Callbacks, ScreenStreamer.Listener {

    interface Listener {
        /** Viewer count or readiness changed; called on arbitrary threads. */
        fun onStateChanged()
        /** Screen capture was revoked; the host can no longer serve viewers. */
        fun onProjectionStopped()
    }

    private val appContext = context.applicationContext
    val settings = HostSettings(appContext)
    private val server = HttpServer()
    private val sessions = ConcurrentHashMap<String, Session>()
    private val limiter = DirectNetwork.RateLimiter()
    private val assets = ConcurrentHashMap<String, ByteArray>()
    private val main = Handler(Looper.getMainLooper())
    private var maintenance: ScheduledExecutorService? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var tokenObserver: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null
    private val admission = Any()
    @Volatile private var stopped = false

    @Volatile private var screen: ScreenStreamer? = null
    @Volatile private var audio: AudioStreamer? = null
    @Volatile private var lastSessionError = ""

    val connections: Int get() = sessions.size

    /** Starts capturing and listening. Throws if the port is taken or the projection is invalid. */
    fun start(projection: MediaProjection) {
        val streamer = ScreenStreamer(appContext, projection, settings.maxLongSide, this)
        streamer.start()
        screen = streamer
        audio = AudioStreamer(appContext, projection)
        registerRoutes()
        try {
            server.start(settings.port)
        } catch (e: Exception) {
            streamer.stop()
            screen = null
            audio = null
            throw e
        }
        val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "host-maintenance").apply { isDaemon = true } }
            .also { it.scheduleWithFixedDelay(::maintain, 1, 1, TimeUnit.SECONDS) }
        maintenance = worker
        // A WebRTC session never shows its cookie again, so a new passcode must end the old ones.
        tokenObserver = settings.observeToken {
            try { worker.execute(::revokeSessions) } catch (_: Exception) {}
        }
    }

    fun stop() {
        // Close admission first so an offer still in flight cannot add a session after the drain.
        synchronized(admission) { stopped = true }
        tokenObserver?.let(settings::stopObserving)
        tokenObserver = null
        maintenance?.shutdownNow()
        maintenance = null
        server.stop()
        for (id in sessions.keys.toList()) sessions.remove(id)?.close()
        audio?.stop()
        audio = null
        screen?.stop()
        screen = null
        updateWakeLock()
        InputService.instance?.releaseAll()
    }

    private fun maintain() {
        try {
            var changed = false
            for ((id, session) in sessions) {
                if (session.expired && sessions.remove(id, session)) {
                    session.close()
                    changed = true
                }
            }
            if (changed) sessionsChanged()
        } catch (e: Exception) {
            Log.w(TAG, "Maintenance failed", e)
        }
    }

    private fun revokeSessions() {
        val revoked = sessions.keys.toList().mapNotNull { sessions.remove(it) }
        for (session in revoked) session.close()
        if (revoked.isNotEmpty()) sessionsChanged()
    }

    private fun sessionsChanged() {
        ratesChanged()
        updateWakeLock()
        if (sessions.isEmpty()) InputService.instance?.releaseAll()
        listener.onStateChanged()
    }

    /** Keeps the screen on while someone is viewing; a dark screen captures as black. */
    @Synchronized
    private fun updateWakeLock() {
        val wanted = !stopped && sessions.isNotEmpty()
        val held = wakeLock
        if (wanted && held == null) {
            val power = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            wakeLock = power.newWakeLock(
                PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "TailRemote:viewing",
            ).apply { acquire() }
        } else if (!wanted && held != null) {
            try { held.release() } catch (_: Exception) {}
            wakeLock = null
        }
    }

    // ---- Session.Callbacks ----

    override fun attachVideo(session: Session) {
        ratesChanged()
        screen?.addSink(session)
    }

    override fun detach(session: Session) {
        screen?.removeSink(session)
        audio?.removeSink(session)
        InputService.instance?.release(session.id)
    }

    override fun setAudio(session: Session, enabled: Boolean) {
        val streamer = audio ?: return
        if (enabled) streamer.addSink(session) else streamer.removeSink(session)
    }

    override fun requestKeyframe() {
        screen?.requestKeyframe()
    }

    /** One encoder serves every viewer: run it at the slowest link's bitrate and the highest fps. */
    override fun ratesChanged() {
        val streamer = screen ?: return
        val active = sessions.values
        if (active.isEmpty()) return
        streamer.setBitrate(active.minOf { it.targetBitrate })
        streamer.setFps(active.maxOf { it.fps }.coerceAtMost(streamer.geometry.refreshRate))
    }

    override fun input(session: Session, message: String) {
        InputService.instance?.receive(session.id, message)
    }

    override fun startBitrate(fps: Int): Int {
        val g = screen?.geometry ?: return 4_000_000
        return (g.width.toLong() * g.height * fps * 0.06).toLong().coerceIn(1_500_000, 16_000_000).toInt()
    }

    // ---- ScreenStreamer.Listener ----

    override fun onGeometryChanged() {
        for (session in sessions.values) session.sendMessage("display-configuration-changed")
        listener.onStateChanged()
    }

    override fun onProjectionStopped() {
        main.post { listener.onProjectionStopped() }
    }

    // ---- HTTP ----

    private fun registerRoutes() {
        server.errorHandler = { error, res ->
            val client = error is IllegalArgumentException || error is IllegalStateException ||
                error is org.json.JSONException
            if (!client) Log.e(TAG, "Request failed", error)
            replyError(res, error.message ?: "Android operation failed", if (client) 400 else 500)
        }
        server.preRouting = HttpServer.PreRouting(::authorize)

        server.post("/api/auth") { req, res ->
            val body = try { JSONObject(req.bodyText()) } catch (_: Exception) { null }
            val candidate = body?.optString("token", "")?.trim().orEmpty()
            if (body == null || !body.has("token")) return@post replyAuthError(res, "Enter the passcode to connect.", 400)
            val token = settings.token
            when (limiter.check(req.remoteAddress, candidate, token)) {
                DirectNetwork.RateLimiter.Outcome.LIMITED ->
                    replyAuthError(res, "Too many failed attempts. Try again in a minute.", 429)
                DirectNetwork.RateLimiter.Outcome.WRONG -> replyAuthError(res, "Incorrect passcode.", 401)
                DirectNetwork.RateLimiter.Outcome.OK -> {
                    res.headers["Set-Cookie"] = DirectNetwork.makeCookie(token)
                    reply(res, JSONObject().put("ok", true))
                }
            }
        }

        server.get("/api/device") { req, res ->
            reply(res, JSONObject()
                .put("service", "tailremote")
                .put("name", settings.deviceName)
                .put("deviceType", deviceType())
                .put("language", language())
                .put("viewing", sessions.values.any { it.owner == req.remoteAddress }))
        }

        server.get("/api/status") { _, res -> reply(res, statusDoc()) }

        val control = HttpServer.Handler { req, res ->
            val owner = req.remoteAddress
            if (req.method == "POST") {
                val kicked = sessions.entries.filter { it.value.owner == owner }
                for ((id, session) in kicked) {
                    session.sendMessage("direction-switched")
                    if (sessions.remove(id, session)) session.close()
                }
                if (kicked.isNotEmpty()) sessionsChanged()
            }
            reply(res, JSONObject().put("viewing", sessions.values.any { it.owner == owner }))
        }
        server.get("/api/control-state", control)
        server.post("/api/control-state", control)

        server.post("/api/offer", ::offer)

        server.get("/api/sessions/{session}/stats") { req, res ->
            sessionFor(req, res) ?: return@get
            val s = screen?.stats()
            val encoder = s?.encoder.orEmpty()
            reply(res, JSONObject()
                .put("encoderImplementation", encoder)
                .put("powerEfficientEncoder", encoder.isNotEmpty() && !isSoftwareCodec(encoder))
                .put("framesEncoded", s?.frames ?: 0)
                .put("frameWidth", s?.width ?: 0)
                .put("frameHeight", s?.height ?: 0)
                .put("targetBitrate", s?.bitrate ?: 0)
                .put("maxBitrate", sessions[req.segment]?.maxBitrate ?: 0)
                .put("captureFps", s?.fps ?: 0)
                .put("totalEncodeTime", 0)
                .put("error", s?.error.orEmpty()))
        }
        server.post("/api/sessions/{session}/audio") { req, res ->
            val session = sessionFor(req, res) ?: return@post
            val body = JSONObject(req.bodyText())
            require(body.opt("sdp") is String) { "Missing sdp" }
            reply(res, JSONObject().put("sdp", session.answer(body.getString("sdp"), audio = true)))
        }
        server.post("/api/sessions/{session}/stream") { req, res ->
            val session = sessionFor(req, res) ?: return@post
            val body = JSONObject(req.bodyText())
            val fps = if (body.isNull("fps")) null else frameRate(body.opt("fps"))
            val cap = if (body.optBoolean("updateBitrate", false)) bitrateLimit(body) else null
            session.updateStream(fps, cap)
            replyEmpty(res)
        }
        server.post("/api/sessions/{session}/display") { req, res ->
            val session = sessionFor(req, res) ?: return@post
            if (session.expired) return@post replyError(res, "Session closed", 404)
            val body = JSONObject(req.bodyText())
            val id = body.optString("displayId", body.optString("displayID", ""))
            require(id.isNotEmpty()) { "Missing displayId" }
            if (id != DISPLAY_ID) return@post replyError(res, "Display unavailable", 404)
            replyEmpty(res)
        }
        server.delete("/api/sessions/{session}") { req, res ->
            val session = sessionFor(req, res) ?: return@delete
            if (sessions.remove(req.segment, session)) {
                session.close()
                sessionsChanged()
            }
            replyEmpty(res)
        }

        server.get("/api/clipboard") { _, res -> reply(res, JSONObject().put("text", clipboardText())) }
        server.post("/api/clipboard") { req, res ->
            val body = JSONObject(req.bodyText())
            when {
                body.opt("html") is String ->
                    setClipboard(ClipData.newHtmlText("TailRemote", body.optString("text", ""), body.getString("html")))
                body.opt("text") is String -> setClipboard(ClipData.newPlainText("TailRemote", body.getString("text")))
                body.opt("files") is JSONArray -> Unit // Uploaded files already live in Downloads.
                else -> throw IllegalArgumentException("Expected clipboard text, html, or files")
            }
            replyEmpty(res)
        }
        server.post("/api/files/upload", ::upload)
        server.get("/api/files/download") { _, res -> replyError(res, "File is no longer available.", 404) }

        // The phone has one fixed screen: no display modes, virtual displays, or remote updates.
        server.get("/api/displays/{id}/modes") { _, res -> replyError(res, "Physical display modes unavailable", 404) }
        server.post("/api/displays/{id}/mode") { _, res -> replyError(res, "Physical display modes unavailable", 404) }
        server.post("/api/displays") { _, res -> replyError(res, "Virtual displays unavailable", 404) }
        server.delete("/api/displays/{id}") { _, res -> replyError(res, "Virtual displays unavailable", 404) }
        server.post("/api/update/check") { _, res -> replyError(res, "Local access required.", 403) }
        server.post("/api/update/install") { _, res -> replyError(res, "No update available.", 409) }

        val index = HttpServer.Handler { req, res -> serveIndex(req, res) }
        server.get("/", index)
        server.get("/index.html", index)
        server.get("/display/{id}", index)
        server.fallback { req, res -> serveAsset(req.path, res) }
    }

    /** Passcode gate, same rules as the desktop Direct listener's pre-routing handler. */
    private fun authorize(req: Request, res: Response): Boolean {
        val host = req.header("Host")
        if (req.hasHeader("Tailscale-Funnel-Request") || host.isEmpty()) {
            replyError(res, "Direct connection required.", 403)
            return true
        }
        val origin = "http://$host"
        val token = settings.token

        if (req.method == "GET" && !req.path.startsWith("/api/") && req.query.containsKey("token")) {
            when (limiter.check(req.remoteAddress, req.query["token"].orEmpty(), token)) {
                DirectNetwork.RateLimiter.Outcome.LIMITED -> {
                    replyAuthError(res, "Too many failed attempts. Try again in a minute.", 429)
                    return true
                }
                DirectNetwork.RateLimiter.Outcome.OK -> {
                    res.headers["Cache-Control"] = "no-store"
                    res.headers["Set-Cookie"] = DirectNetwork.makeCookie(token)
                    if (req.path == "/" || req.path == "/index.html" || req.path.startsWith("/display/")) {
                        res.headers["Referrer-Policy"] = "no-referrer"
                        return false
                    }
                    val safe = req.path.takeIf { it.length > 1 && it.startsWith("/") && !it.startsWith("//") && '\\' !in it } ?: "/"
                    res.status = 302
                    res.headers["Location"] = Uri.encode(safe, "/")
                    res.headers["X-Frame-Options"] = "DENY"
                    res.content("", "text/plain")
                    return true
                }
                DirectNetwork.RateLimiter.Outcome.WRONG -> Unit
            }
        }

        if (req.path == "/api/auth" && req.method == "POST") {
            if (!req.header("Origin").equals(origin, ignoreCase = true)) {
                replyError(res, "Open this action from TailRemote.", 403)
                return true
            }
            return !bodyWithinLimit(req, res)
        }

        if (req.path.startsWith("/api/")) {
            if (!DirectNetwork.cookieValid(req.header("Cookie"), token)) {
                replyAuthError(res, "Authentication required.", 401)
                return true
            }
            if (req.method != "GET" && req.method != "HEAD") {
                if (!req.header("Origin").equals(origin, ignoreCase = true)) {
                    replyError(res, "Open this action from TailRemote.", 403)
                    return true
                }
                return !bodyWithinLimit(req, res)
            }
        }
        return false
    }

    private fun bodyWithinLimit(req: Request, res: Response): Boolean {
        if (req.path == "/api/files/upload") return true
        val limit = if (req.path == "/api/clipboard") 4L * 1024 * 1024 else 512L * 1024
        if (req.contentLength > limit) {
            replyError(res, "Request body too large", 413)
            return false
        }
        return true
    }

    private fun offer(req: Request, res: Response) {
        val body = JSONObject(req.bodyText())
        val fps = frameRate(body.opt("fps"))
        val cap = bitrateLimit(body)
        require(body.opt("displayID") is String) { "Missing displayID" }
        require(body.opt("sdp") is String) { "Missing sdp" }
        val streamer = screen
        if (streamer == null || body.getString("displayID") != DISPLAY_ID) {
            return replyError(res, "Display unavailable", 404)
        }
        val owner = req.remoteAddress
        val ip = DirectNetwork.resolveHostIp(req.header("Host"), owner)
        if (ip.isEmpty()) return replyError(res, "No active IPv4 interface available for Direct Network.", 500)

        val id = UUID.randomUUID().toString()
        // Check the limit and take the slot in one step; offers arrive on parallel workers.
        val session = synchronized(admission) {
            if (stopped) return replyError(res, "Display unavailable", 404)
            if (sessions.size >= MAX_SESSIONS) return replyError(res, "Host session limit reached", 429)
            Session(id, owner, ip, this, fps.coerceAtMost(streamer.geometry.refreshRate), cap).also { sessions[id] = it }
        }
        try {
            val sdp = session.answer(body.getString("sdp"), body.optBoolean("audio", false))
            if (stopped) {
                // The host shut down while this offer was negotiating; undo what it attached.
                sessions.remove(id)
                session.close()
                detach(session)
                updateWakeLock()
                return replyError(res, "Display unavailable", 404)
            }
            lastSessionError = ""
            sessionsChanged()
            reply(res, JSONObject().put("sessionID", id).put("sdp", sdp))
        } catch (e: Exception) {
            sessions.remove(id)
            session.close()
            lastSessionError = e.message ?: "Session offer failed"
            sessionsChanged()
            throw e
        }
    }

    private fun sessionFor(req: Request, res: Response): Session? {
        val session = sessions[req.segment]
        if (session == null || session.owner != req.remoteAddress) {
            replyError(res, "Session closed", 404)
            return null
        }
        return session
    }

    private fun statusDoc(): JSONObject {
        val streamer = screen
        val displays = JSONArray()
        if (streamer != null) {
            val g = streamer.geometry
            val scale = g.densityDpi / 160.0 * g.width / g.screenWidth
            displays.put(JSONObject()
                .put("id", DISPLAY_ID)
                .put("name", settings.deviceName)
                .put("width", (g.width / scale).roundToInt().coerceAtLeast(1))
                .put("height", (g.height / scale).roundToInt().coerceAtLeast(1))
                .put("pixelWidth", g.width)
                .put("pixelHeight", g.height)
                .put("refreshRate", g.refreshRate)
                .put("primary", true)
                .put("isVirtual", false))
        }
        val sessionRows = JSONArray()
        val stats = streamer?.stats()
        for ((id, session) in sessions) {
            sessionRows.put(JSONObject()
                .put("id", id)
                .put("direct", true)
                .put("connectionState", session.connectionState)
                .put("iceState", session.iceState)
                .put("width", stats?.width ?: 0)
                .put("height", stats?.height ?: 0)
                .put("fps", session.fps)
                .put("framesEncoded", stats?.frames ?: 0)
                .put("encoder", stats?.encoder.orEmpty())
                .put("capture", "MediaProjection"))
        }
        val port = settings.port
        val addresses = JSONArray()
        for (iface in DirectNetwork.interfaces()) {
            addresses.put(JSONObject()
                .put("interface", iface.name)
                .put("address", iface.address)
                .put("label", iface.label)
                .put("url", "http://${iface.address}:$port"))
        }
        val doc = JSONObject()
            .put("name", settings.deviceName)
            .put("platform", "android")
            .put("deviceType", deviceType())
            .put("language", language())
            .put("url", "")
            .put("screenRecording", streamer != null)
            .put("accessibility", InputService.instance != null)
            .put("codecs", JSONArray().put("H264"))
            .put("sameDevice", false)
            .put("localSettings", false)
            .put("displays", displays)
            .put("connections", sessions.size)
            .put("networkError", "")
            .put("launchAtLogin", false)
            .put("remoteUnlock", false)
            .put("displayModes", false)
            .put("virtualDisplays", false)
            .put("sessions", sessionRows)
            .put("update", JSONObject().put("current", BuildConfig.VERSION_NAME).put("state", "idle"))
            .put("direct", JSONObject().put("enabled", true).put("port", port).put("addresses", addresses))
        val error = stats?.error?.takeIf { it.isNotEmpty() } ?: lastSessionError
        if (error.isNotEmpty()) doc.put("lastSessionError", error)
        return doc
    }

    private fun serveIndex(req: Request, res: Response) {
        val html = asset("index.html") ?: run {
            res.status = 404
            return
        }
        // Signed-in viewers get the status inlined, saving the first /api/status round trip.
        val authed = res.headers.containsKey("Set-Cookie") || DirectNetwork.cookieValid(req.header("Cookie"), settings.token)
        if (authed && req.method == "GET") {
            val text = String(html, Charsets.UTF_8)
            val at = text.indexOf("<script")
            if (at >= 0) {
                val json = statusDoc().toString()
                    .replace("<", "\\u003c").replace(">", "\\u003e").replace("&", "\\u0026")
                    .replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
                res.headers["Cache-Control"] = "no-store"
                res.content(text.substring(0, at) + "<script>window.__trInitialStatus=$json;</script>" + text.substring(at),
                    "text/html; charset=utf-8")
                return
            }
        }
        res.headers["Cache-Control"] = "no-cache"
        res.content(html, "text/html; charset=utf-8")
    }

    private fun serveAsset(path: String, res: Response) {
        val name = path.trimStart('/')
        val bytes = if (name.isEmpty() || ".." in name || '\\' in name) null else asset(name)
        if (bytes == null) {
            res.status = 404
            res.content("Not found", "text/plain")
            return
        }
        res.headers["Cache-Control"] = "no-cache"
        res.content(bytes, contentType(name))
    }

    private fun asset(name: String): ByteArray? {
        assets[name]?.let { return it }
        return try {
            appContext.assets.open("web/$name").use { it.readBytes() }.also { assets[name] = it }
        } catch (_: Exception) {
            null
        }
    }

    private fun contentType(name: String) = when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "html" -> "text/html; charset=utf-8"
        "js", "mjs" -> "text/javascript; charset=utf-8"
        "css" -> "text/css; charset=utf-8"
        "json", "webmanifest" -> "application/json"
        "svg" -> "image/svg+xml"
        "png" -> "image/png"
        "ico" -> "image/x-icon"
        else -> "application/octet-stream"
    }

    private fun upload(req: Request, res: Response) {
        val requested = try {
            URLDecoder.decode(req.header("X-Filename").replace("+", "%2B"), "UTF-8")
        } catch (_: Exception) {
            ""
        }
        val name = requested.substringAfterLast('/').substringAfterLast('\\')
            .filter { it >= ' ' && it !in "<>:\"|?*" }.trim().trim('.').take(160).ifEmpty { "file" }
        // Android has no Desktop and cannot put a file on the clipboard; say so rather than
        // report a place the file did not go.
        val destination = req.header("X-Destination").lowercase(Locale.ROOT)
        if (destination == "desktop" || destination == "clipboard") {
            return replyError(res, "This device can only receive files into Downloads.", 400)
        }
        var bytes = 0L
        var ok = false
        val target = openDownload(name)
        try {
            target.stream.use { out ->
                ok = req.readBody { data, len ->
                    out.write(data, 0, len)
                    bytes += len
                    true
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Upload failed", e)
            ok = false
        }
        target.finish(ok)
        if (!ok) return replyError(res, "File upload failed", 500)
        reply(res, JSONObject().put("name", target.name).put("destination", "downloads").put("size", bytes))
    }

    private class Download(val name: String, val stream: OutputStream, val finish: (Boolean) -> Unit)

    /** Received files go to the shared Downloads/TailRemote folder. */
    private fun openDownload(name: String): Download {
        if (Build.VERSION.SDK_INT >= 29) {
            val resolver = appContext.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/TailRemote")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Downloads folder unavailable")
            val stream = try {
                resolver.openOutputStream(uri)
            } catch (_: Exception) {
                null
            }
            if (stream == null) {
                resolver.delete(uri, null, null)
                throw IllegalStateException("Downloads folder unavailable")
            }
            return Download(name, stream) { ok ->
                if (ok) {
                    resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                } else {
                    resolver.delete(uri, null, null)
                }
            }
        }
        // Android 8-9: the shared Downloads folder needs the storage permission.
        check(appContext.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED) {
            "Allow storage access in the TailRemote app on the device to receive files."
        }
        @Suppress("DEPRECATION")
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val dir = File(downloads, "TailRemote").apply { mkdirs() }
        var file = File(dir, name)
        var n = 1
        while (file.exists()) {
            file = File(dir, "${name.substringBeforeLast('.')} ($n)${if ('.' in name) "." + name.substringAfterLast('.') else ""}")
            n++
        }
        return Download(file.name, FileOutputStream(file)) { ok -> if (!ok) file.delete() }
    }

    /** Android only lets the focused app (or the IME) read the clipboard, so this is often empty. */
    private fun clipboardText(): String = try {
        val clipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(appContext)?.toString().orEmpty()
    } catch (_: Exception) {
        ""
    }

    private fun setClipboard(clip: ClipData) {
        main.post {
            try {
                (appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(clip)
            } catch (e: Exception) {
                Log.w(TAG, "Clipboard write failed", e)
            }
        }
    }

    private fun frameRate(value: Any?): Int {
        val fps = (value as? Number)?.toInt()
        require(fps != null && fps in intArrayOf(30, 60, 90, 120) && value.toDouble() == fps.toDouble()) { "Unsupported frame rate" }
        return fps
    }

    private fun bitrateLimit(body: JSONObject): Int {
        if (body.isNull("maxBitrateMbps")) return 50_000_000
        val value = body.opt("maxBitrateMbps")
        require(value is Int || value is Long) { "Expected an integer bitrate limit" }
        return (value as Number).toInt().coerceIn(1, 50) * 1_000_000
    }

    private fun deviceType() =
        if (appContext.resources.configuration.smallestScreenWidthDp >= 600) "tablet" else "phone"

    private fun language(): String {
        val locale = Locale.getDefault()
        return when (locale.language) {
            "zh" -> if (locale.country in setOf("TW", "HK", "MO") || locale.script == "Hant") "zh-TW" else "zh-CN"
            "de", "es", "fr", "ja", "ko", "pt" -> locale.language
            else -> "en"
        }
    }

    private fun isSoftwareCodec(name: String) =
        name.startsWith("c2.android.") || name.startsWith("OMX.google.") || name.contains(".sw.")

    private fun reply(res: Response, body: JSONObject, status: Int = 200) {
        res.status = status
        res.content(body.toString(), "application/json")
    }

    private fun replyEmpty(res: Response) {
        res.status = 200
        res.content("{}", "application/json")
    }

    private fun replyError(res: Response, message: String, status: Int) =
        reply(res, JSONObject().put("error", message), status)

    private fun replyAuthError(res: Response, message: String, status: Int) =
        reply(res, JSONObject().put("error", message).put("authRequired", true).put("language", language()), status)

    companion object {
        private const val TAG = "TailRemote"
        private const val MAX_SESSIONS = 8
        const val DISPLAY_ID = "screen"
    }
}

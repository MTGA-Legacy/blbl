package blbl.cat3399.core.remote

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.media.AudioManager
import android.os.SystemClock
import android.view.KeyEvent
import blbl.cat3399.core.log.AppLog
import blbl.cat3399.ui.MainActivity
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Small LAN-only HTTP server for the phone remote.
 *
 * The server owns no Android UI. It translates a small, fixed command vocabulary into the
 * currently resumed Activity's existing key dispatch path, so the TV pages keep one source of
 * truth for navigation and playback behavior.
 */
class RemoteControlManager(
    private val application: Application,
) {
    data class ServerInfo(
        val url: String,
        val token: String,
        val address: String,
        val port: Int,
    )

    private val lock = Any()
    private var serverSocket: ServerSocket? = null
    private var workerPool: java.util.concurrent.ExecutorService? = null
    private var acceptThread: Thread? = null
    private var serverToken: String? = null
    private var resumedActivity: Activity? = null
    private var lifecycleRegistered = false

    private val lifecycleCallbacks =
        object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: android.os.Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit

            override fun onActivityResumed(activity: Activity) {
                synchronized(lock) { resumedActivity = activity }
            }

            override fun onActivityPaused(activity: Activity) {
                synchronized(lock) {
                    if (resumedActivity === activity) resumedActivity = null
                }
            }

            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: android.os.Bundle) = Unit

            override fun onActivityDestroyed(activity: Activity) {
                synchronized(lock) {
                    if (resumedActivity === activity) resumedActivity = null
                }
            }
        }

    init {
        registerLifecycleCallbacks()
    }

    fun start(): ServerInfo? {
        synchronized(lock) {
            val existingSocket = serverSocket
            val existingToken = serverToken
            if (existingSocket != null && !existingSocket.isClosed && !existingToken.isNullOrBlank()) {
                return buildServerInfo(existingToken)
            }

            val token = UUID.randomUUID().toString().replace("-", "")
            val socket =
                runCatching {
                    ServerSocket(PORT, 32, InetAddress.getByName("0.0.0.0"))
                }.onFailure {
                    AppLog.w(TAG, "failed to bind remote server port=$PORT", it)
                }.getOrNull()
                    ?: return null

            serverSocket = socket
            serverToken = token
            workerPool =
                Executors.newFixedThreadPool(WORKER_COUNT) { runnable ->
                    Thread(runnable, "blbl-remote-worker").apply { isDaemon = true }
                }
            acceptThread =
                thread(name = "blbl-remote-accept", isDaemon = true) {
                    acceptLoop(socket)
                }
            AppLog.i(TAG, "remote server started port=$PORT address=${localAddress()}")
            return buildServerInfo(token)
        }
    }

    fun stop() {
        synchronized(lock) {
            serverToken = null
            runCatching { serverSocket?.close() }
            serverSocket = null
            workerPool?.shutdownNow()
            workerPool = null
            acceptThread = null
            AppLog.i(TAG, "remote server stopped")
        }
    }

    fun isRunning(): Boolean {
        synchronized(lock) {
            return serverSocket?.isClosed == false && !serverToken.isNullOrBlank()
        }
    }

    private fun registerLifecycleCallbacks() {
        synchronized(lock) {
            if (lifecycleRegistered) return
            application.registerActivityLifecycleCallbacks(lifecycleCallbacks)
            lifecycleRegistered = true
        }
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (!socket.isClosed) {
            val client = runCatching { socket.accept() }.getOrNull() ?: break
            val executor = synchronized(lock) { workerPool }
            if (executor == null) {
                runCatching { client.close() }
            } else {
                executor.execute {
                    runCatching { handleClient(client) }
                        .onFailure { AppLog.w(TAG, "remote request failed", it) }
                }
            }
        }
        AppLog.i(TAG, "remote accept loop ended")
    }

    private fun handleClient(socket: Socket) {
        socket.soTimeout = 8_000
        socket.use { client ->
            val input = BufferedReader(InputStreamReader(client.getInputStream(), StandardCharsets.ISO_8859_1))
            val requestLine = input.readLine()?.trim().orEmpty()
            if (requestLine.isBlank()) return
            val parts = requestLine.split(' ', limit = 3)
            if (parts.size < 2) {
                respond(client, 400, "Bad Request", "bad request")
                return
            }

            val method = parts[0].uppercase(java.util.Locale.US)
            val target = parts[1]
            val headers = HashMap<String, String>()
            while (true) {
                val line = input.readLine() ?: break
                if (line.isEmpty()) break
                val separator = line.indexOf(':')
                if (separator > 0) {
                    headers[line.substring(0, separator).trim().lowercase(java.util.Locale.US)] =
                        line.substring(separator + 1).trim()
                }
            }
            // The web client sends commands in the query string. Consume a possible body before
            // returning so malformed clients do not leave a worker blocked on the socket.
            val bodyLength = headers["content-length"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            if (bodyLength > 0) {
                val bodyBuffer = CharArray(bodyLength)
                var remaining = bodyLength
                while (remaining > 0) {
                    val read = input.read(bodyBuffer, bodyLength - remaining, remaining)
                    if (read <= 0) break
                    remaining -= read
                }
            }

            if (method == "OPTIONS") {
                respond(client, 204, "No Content", "")
                return
            }

            val path = target.substringBefore('?')
            val params = parseQuery(target.substringAfter('?', ""))
            if (!isValidToken(params["token"])) {
                respond(client, 403, "Forbidden", "invalid token")
                return
            }

            when {
                method == "GET" && path == "/remote" ->
                    respond(client, 200, "OK", remoteHtml(params["token"].orEmpty()), "text/html; charset=utf-8")

                method == "GET" && path == "/api/status" ->
                    respond(client, 200, "OK", "{\"ok\":true}", "application/json; charset=utf-8")

                method == "POST" && path == "/api/command" -> {
                    val command = params["key"]?.trim().orEmpty()
                    if (command.isBlank()) {
                        respond(client, 400, "Bad Request", "missing key")
                    } else if (dispatch(command)) {
                        respond(client, 200, "OK", "{\"ok\":true}", "application/json; charset=utf-8")
                    } else {
                        respond(client, 409, "Conflict", "{\"ok\":false}", "application/json; charset=utf-8")
                    }
                }

                method == "POST" && path == "/api/text" -> {
                    val text = params["text"] ?: ""
                    if (dispatchText(text)) {
                        respond(client, 200, "OK", "{\"ok\":true}", "application/json; charset=utf-8")
                    } else {
                        respond(client, 409, "Conflict", "{\"ok\":false}", "application/json; charset=utf-8")
                    }
                }

                method == "POST" && path == "/api/submit" -> {
                    if (dispatchSubmit()) {
                        respond(client, 200, "OK", "{\"ok\":true}", "application/json; charset=utf-8")
                    } else {
                        respond(client, 409, "Conflict", "{\"ok\":false}", "application/json; charset=utf-8")
                    }
                }

                else -> respond(client, 404, "Not Found", "not found")
            }
        }
    }

    private fun dispatch(command: String): Boolean {
        if (command == "home") return dispatchHome()

        val keyCode: Int? =
            when (command) {
                "up" -> KeyEvent.KEYCODE_DPAD_UP
                "down" -> KeyEvent.KEYCODE_DPAD_DOWN
                "left" -> KeyEvent.KEYCODE_DPAD_LEFT
                "right" -> KeyEvent.KEYCODE_DPAD_RIGHT
                "ok" -> KeyEvent.KEYCODE_DPAD_CENTER
                "back" -> KeyEvent.KEYCODE_BACK
                "play" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                "enter" -> KeyEvent.KEYCODE_ENTER
                else -> null
            }

        if (command == "volume_up" || command == "volume_down" || command == "mute") {
            val direction =
                when (command) {
                    "volume_up" -> AudioManager.ADJUST_RAISE
                    "volume_down" -> AudioManager.ADJUST_LOWER
                    else -> AudioManager.ADJUST_TOGGLE_MUTE
                }
            val audio = application.getSystemService(android.content.Context.AUDIO_SERVICE) as? AudioManager ?: return false
            return runCatching {
                audio.adjustSuggestedStreamVolume(
                    direction,
                    AudioManager.USE_DEFAULT_STREAM_TYPE,
                    AudioManager.FLAG_SHOW_UI,
                )
                true
            }.getOrDefault(false)
        }

        val resolvedKeyCode = keyCode ?: return false
        val activity = synchronized(lock) { resumedActivity }
            ?: return false
        return runOnActivity(activity) {
            if (activity is RemoteCommandHost) {
                activity.handleRemoteKey(resolvedKeyCode)
            } else {
                val now = SystemClock.uptimeMillis()
                val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, resolvedKeyCode, 0)
                val up = KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, resolvedKeyCode, 0)
                activity.dispatchKeyEvent(down)
                activity.dispatchKeyEvent(up)
                true
            }
        }
    }

    private fun dispatchText(text: String): Boolean {
        val activity = synchronized(lock) { resumedActivity } ?: return false
        return runOnActivity(activity) {
            (activity as? RemoteCommandHost)?.handleRemoteText(text) ?: false
        }
    }

    private fun dispatchSubmit(): Boolean {
        val activity = synchronized(lock) { resumedActivity } ?: return false
        return runOnActivity(activity) {
            (activity as? RemoteCommandHost)?.handleRemoteSubmit() ?: false
        }
    }

    private fun dispatchHome(): Boolean {
        val activity = synchronized(lock) { resumedActivity }
        if (activity is RemoteCommandHost) return runOnActivity(activity) { activity.handleRemoteHome() }

        val intent =
            Intent(application, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_HOME_REQUEST, true)
        return runCatching {
            application.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    private fun runOnActivity(activity: Activity, block: () -> Boolean): Boolean {
        if (activity.isFinishing || activity.isDestroyed) return false
        val latch = CountDownLatch(1)
        var result = false
        activity.runOnUiThread {
            result = runCatching { block() }.getOrDefault(false)
            latch.countDown()
        }
        return runCatching { latch.await(2, TimeUnit.SECONDS) && result }.getOrDefault(false)
    }

    private fun buildServerInfo(token: String): ServerInfo {
        val address = localAddress() ?: "127.0.0.1"
        return ServerInfo(
            url = "http://$address:$PORT/remote?token=$token",
            token = token,
            address = address,
            port = PORT,
        )
    }

    private fun localAddress(): String? {
        var fallback: String? = null
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return null
        while (interfaces.hasMoreElements()) {
            val networkInterface = interfaces.nextElement()
            if (runCatching { !networkInterface.isUp || networkInterface.isLoopback }.getOrDefault(true)) continue
            val addresses = networkInterface.inetAddresses
            while (addresses.hasMoreElements()) {
                val address = addresses.nextElement()
                if (address !is Inet4Address || address.isLoopbackAddress) continue
                if (address.isSiteLocalAddress) return address.hostAddress
                if (fallback == null) fallback = address.hostAddress
            }
        }
        return fallback
    }

    private fun isValidToken(candidate: String?): Boolean {
        val expected = synchronized(lock) { serverToken }
        return !candidate.isNullOrBlank() && candidate == expected
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        return query.split('&').mapNotNull { item ->
            val separator = item.indexOf('=')
            if (separator <= 0) return@mapNotNull null
            val key = decode(item.substring(0, separator))
            val value = decode(item.substring(separator + 1))
            key to value
        }.toMap()
    }

    private fun decode(value: String): String {
        return runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
    }

    private fun respond(
        socket: Socket,
        code: Int,
        message: String,
        body: String,
        contentType: String = "text/plain; charset=utf-8",
    ) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val output = BufferedOutputStream(socket.getOutputStream())
        output.write("HTTP/1.1 $code $message\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        output.write("Connection: close\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        output.write("Cache-Control: no-store\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        output.write("Access-Control-Allow-Origin: *\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        output.write("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        output.write("Content-Type: $contentType\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        output.write("Content-Length: ${bytes.size}\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        output.write(bytes)
        output.flush()
    }

    private fun remoteHtml(token: String): String {
        val template =
            runCatching {
                application.assets.open(REMOTE_HTML_ASSET).bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            }.getOrElse {
                AppLog.w(TAG, "failed to load remote web page", it)
                "<html><body><h1>Blbl 遥控器</h1><p>网页资源加载失败</p></body></html>"
            }
        return template.replace("__REMOTE_TOKEN__", token)
    }

    companion object {
        private const val TAG = "RemoteControl"
        private const val PORT = 18080
        private const val WORKER_COUNT = 4
        private const val REMOTE_HTML_ASSET = "remote/index.html"
        const val EXTRA_HOME_REQUEST = "blbl.remote.home"
    }
}

package io.github.takafu.webdroid

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import com.google.gson.Gson
import fi.iki.elonen.NanoHTTPD
import java.io.IOException

class AutomationService : Service() {

    companion object {
        private const val TAG = "AutomationService"
        private const val PORT = 8765
        private const val ACTION_STOP_SERVICES = "io.github.takafu.webdroid.STOP_SERVICES"
        private var server: AutomationServer? = null
        private val gson = Gson()

        /** Port the server actually bound, or 0 when it could not start. */
        @Volatile
        var activePort: Int = 0
            private set

        /**
         * Port the caller asked for. Persisted so a restart keeps it, since the
         * service is START_STICKY and the caller has no other way to know which
         * port it came back on.
         */
        @Volatile
        private var requestedPort: Int = PORT

        /** Instance, so a rebind request can reach the live service. */
        @Volatile
        private var instance: AutomationService? = null

        fun getRequestedPort(): Int = requestedPort

        /**
         * Bind the HTTP API to [port] and restart the server on it.
         *
         * Returns false when the port is unusable, leaving the current binding
         * alone so a bad request does not take the API down.
         */
        fun setPort(context: Context, port: Int): Boolean {
            if (port !in 1024..65535) return false
            val live = instance
            if (live != null && !live.rebind(port)) return false
            requestedPort = port
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putInt(KEY_PORT, port).apply()
            return true
        }

        /** Restore the port chosen by a previous run. */
        fun restorePort(context: Context) {
            requestedPort = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getInt(KEY_PORT, PORT)
        }

        private const val PREFS = "webdroid"
        private const val KEY_PORT = "http_port"

        // Event callbacks
        fun onPageEvent(event: String, data: String) {
            Log.d(TAG, "Page event: $event - $data")
        }

        fun onConsoleMessage(message: String) {
            Log.d(TAG, "Console: $message")
        }

        fun onProgressChanged(progress: Int) {
            // Progress update
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        restorePort(this)
        // Profiles persist across process restarts; drop anything the previous
        // run left behind before the first WebView exists.
        FullReset.pruneProfiles(FullReset.currentProfileName())
        createNotificationChannel()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                1,
                createNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(1, createNotification())
        }

        startServer()
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
        stopServer()
    }

    /**
     * Stop the current binding and start on [port]. The old binding is restored
     * if the new port cannot be bound, so a failed request never leaves the API
     * unreachable.
     */
    private fun rebind(port: Int): Boolean {
        val previous = activePort
        stopServer()
        if (tryBind(port)) {
            updateNotification()
            return true
        }
        Log.w(TAG, "Rebind to $port failed; restoring $previous")
        if (previous > 0 && tryBind(previous)) {
            updateNotification()
        } else {
            startServer()
        }
        return false
    }

    /** Bind one specific port. Returns false instead of falling back. */
    private fun tryBind(port: Int): Boolean = try {
        val s = AutomationServer(port)
        s.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        server = s
        activePort = port
        Log.i(TAG, "HTTP Server started on port $port")
        true
    } catch (e: IOException) {
        Log.w(TAG, "Port $port unavailable: ${e.message}")
        false
    }

    private fun updateNotification() {
        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager.notify(1, createNotification())
        } catch (e: Exception) {
            Log.w(TAG, "notification update failed", e)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_SERVICES) {
            stopService(Intent(this, FloatingBubbleService::class.java))
            stopSelf()
        }
        return START_STICKY
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                "browser_automation",
                "Browser Automation",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "HTTP server for browser automation"
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        val stopIntent = Intent(this, AutomationService::class.java).apply {
            action = ACTION_STOP_SERVICES
        }
        val stopPendingIntent = android.app.PendingIntent.getService(
            this, 0, stopIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, "browser_automation")
                .setContentTitle("Browser Automation")
                .setContentText("HTTP Server running on port $PORT")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setDeleteIntent(stopPendingIntent)  // swipe = stop services
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPendingIntent)
                .build()
        } else {
            Notification.Builder(this)
                .setContentTitle("Browser Automation")
                .setContentText("HTTP Server running on port $PORT")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setDeleteIntent(stopPendingIntent)  // swipe = stop services
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPendingIntent)
                .build()
        }
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }

    /**
     * Bind the HTTP server on [requestedPort], moving to the next free port if
     * it is taken.
     *
     * A silent bind failure is the worst outcome here: the app looks installed
     * and running, and every request goes to whatever else owns the port. The
     * chosen port is recorded in [activePort] and reported on `/ping` and in the
     * notification, so a caller can find it instead of guessing.
     */
    private fun startServer() {
        val base = if (requestedPort in 1024..65535) requestedPort else PORT
        for (candidate in base until base + 20) {
            if (candidate > 65535) break
            if (tryBind(candidate)) {
                if (candidate != base) {
                    Log.w(TAG, "Port $base busy; serving on $candidate instead")
                }
                return
            }
        }
        Log.e(TAG, "No free port in $base..${base + 19}; HTTP API disabled")
        activePort = 0
    }

    private fun stopServer() {
        server?.stop()
        server = null
        activePort = 0
    }

    inner class AutomationServer(port: Int) : NanoHTTPD(port) {

        override fun serve(session: IHTTPSession): Response {
            val uri = session.uri
            val method = session.method

            Log.d(TAG, "Request: $method $uri")

            return when {
                uri == "/navigate" && method == Method.POST -> handleNavigate(session)
                uri == "/execute" && method == Method.POST -> handleExecute(session)
                uri == "/eval" && method == Method.POST -> handleEval(session)
                uri == "/screenshot" && method == Method.GET -> handleScreenshot()
                uri == "/back" && method == Method.POST -> handleBack()
                uri == "/forward" && method == Method.POST -> handleForward()
                uri == "/refresh" && method == Method.POST -> handleRefresh()
                uri == "/url" && method == Method.GET -> handleGetUrl()
                uri == "/title" && method == Method.GET -> handleGetTitle()
                uri == "/html" && method == Method.GET -> handleGetHtml()
                uri == "/ping" && method == Method.GET -> handlePing()
                uri == "/bubble/start" && method == Method.POST -> handleStartBubble()
                uri == "/bubble/stop" && method == Method.POST -> handleStopBubble()
                uri == "/bubble/minimize" && method == Method.POST -> handleMinimizeBubble()
                // UserAgent preset endpoints
                uri == "/ua" && method == Method.GET -> handleGetUa()
                uri == "/ua/default" && method == Method.POST -> handleSetUaDefault()
                uri == "/ua/google-login" && method == Method.POST -> handleSetUaGoogleLogin()
                uri == "/ua/custom" && method == Method.POST -> handleSetUaCustom(session)
                // Fingerprint injection
                uri == "/fingerprint" && method == Method.GET -> handleGetFingerprint()
                uri == "/fingerprint" && method == Method.POST -> handleSetFingerprint(session)
                uri == "/fingerprint/apply" && method == Method.POST -> handleApplyFingerprint()
                uri == "/fingerprint/reset" && method == Method.POST -> handleResetFingerprint()
                uri == "/fingerprint/validate" && method == Method.POST -> handleValidateFingerprint(session)
                uri == "/fingerprint/probe" && method == Method.GET -> handleProbeFingerprint()
                // HTTP server port
                uri == "/port" && method == Method.GET -> handleGetPort()
                uri == "/port" && method == Method.POST -> handleSetPort(session)
                // Proxy (one-shot set and clear)
                uri == "/proxy" && method == Method.GET -> handleGetProxy()
                uri == "/proxy" && method == Method.POST -> handleSetProxy(session)
                uri == "/proxy/clear" && method == Method.POST -> handleClearProxy()
                // Castle token minting without loading x.com
                uri == "/castle/mint" && method == Method.POST -> handleCastleMint(session)
                uri == "/castle/run" && method == Method.POST -> handleCastleRun(session)
                uri == "/castle/page" && method == Method.POST -> handleCastlePage()
                // CSP override
                uri == "/csp" && method == Method.GET -> handleGetCsp()
                uri == "/csp" && method == Method.POST -> handleSetCsp(session)
                // Full wipe of app_webview / app_textures / cache / shared_prefs
                uri == "/reset" && method == Method.POST -> handleReset()
                else -> newFixedLengthResponse(
                    Response.Status.NOT_FOUND,
                    "application/json",
                    """{"error":"Not found"}"""
                )
            }
        }

        private fun handleNavigate(session: IHTTPSession): Response {
            val params = parseBody(session)
            val url = params["url"] as? String

            return if (url != null) {
                runOnMainThread {
                    BrowserActivity.webView?.loadUrl(url)
                }
                successResponse("Navigating to $url")
            } else {
                errorResponse("Missing 'url' parameter")
            }
        }

        private fun handleExecute(session: IHTTPSession): Response {
            val params = parseBody(session)
            val script = params["script"] as? String

            return if (script != null) {
                runOnMainThread {
                    BrowserActivity.webView?.evaluateJavascript(script, null)
                }
                successResponse("Script executed")
            } else {
                errorResponse("Missing 'script' parameter")
            }
        }

        private fun handleEval(session: IHTTPSession): Response {
            val params = parseBody(session)
            val script = params["script"] as? String

            return if (script != null) {
                var result: String? = null
                val lock = Object()

                runOnMainThread {
                    BrowserActivity.webView?.evaluateJavascript(script) { value ->
                        synchronized(lock) {
                            result = value
                            lock.notify()
                        }
                    }
                }

                // Wait for result
                synchronized(lock) {
                    try {
                        lock.wait(5000) // 5 second timeout
                    } catch (e: InterruptedException) {
                        return errorResponse("Timeout")
                    }
                }

                successResponse(result ?: "null", "result" to result)
            } else {
                errorResponse("Missing 'script' parameter")
            }
        }

        private fun handleScreenshot(): Response {
            var screenshot: String? = null
            val lock = Object()

            runOnMainThread {
                synchronized(lock) {
                    val webView = BrowserActivity.webView
                    if (webView != null) {
                        // Get WebView size (use default size if in bubble state)
                        var width = webView.width
                        var height = webView.height

                        // If in bubble state (size is 0), measure/layout with default size
                        if (width <= 0 || height <= 0) {
                            width = 1080  // Default width
                            height = 1920  // Default height

                            webView.measure(
                                android.view.View.MeasureSpec.makeMeasureSpec(width, android.view.View.MeasureSpec.EXACTLY),
                                android.view.View.MeasureSpec.makeMeasureSpec(height, android.view.View.MeasureSpec.EXACTLY)
                            )
                            webView.layout(0, 0, width, height)
                        }

                        val bitmap = android.graphics.Bitmap.createBitmap(
                            width,
                            height,
                            android.graphics.Bitmap.Config.ARGB_8888
                        )
                        val canvas = android.graphics.Canvas(bitmap)
                        webView.draw(canvas)

                        val outputStream = java.io.ByteArrayOutputStream()
                        bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, outputStream)
                        val bytes = outputStream.toByteArray()

                        screenshot = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                    }
                    lock.notify()
                }
            }

            synchronized(lock) {
                try {
                    lock.wait(5000)
                } catch (e: InterruptedException) {
                    return errorResponse("Timeout")
                }
            }

            return if (screenshot != null) {
                successResponse("Screenshot captured", "screenshot" to screenshot)
            } else {
                errorResponse("Failed to capture screenshot")
            }
        }

        private fun handleBack(): Response {
            runOnMainThread {
                BrowserActivity.webView?.goBack()
            }
            return successResponse("Navigated back")
        }

        private fun handleForward(): Response {
            runOnMainThread {
                BrowserActivity.webView?.goForward()
            }
            return successResponse("Navigated forward")
        }

        private fun handleRefresh(): Response {
            runOnMainThread {
                BrowserActivity.webView?.reload()
            }
            return successResponse("Page refreshed")
        }

        private fun handleGetUrl(): Response {
            var url: String? = null
            val lock = Object()

            runOnMainThread {
                synchronized(lock) {
                    url = BrowserActivity.webView?.url
                    lock.notify()
                }
            }

            synchronized(lock) {
                try {
                    lock.wait(1000)
                } catch (e: InterruptedException) {
                    return errorResponse("Timeout")
                }
            }

            return successResponse(url ?: "about:blank", "url" to url)
        }

        private fun handleGetTitle(): Response {
            var title: String? = null
            val lock = Object()

            runOnMainThread {
                synchronized(lock) {
                    title = BrowserActivity.webView?.title
                    lock.notify()
                }
            }

            synchronized(lock) {
                try {
                    lock.wait(1000)
                } catch (e: InterruptedException) {
                    return errorResponse("Timeout")
                }
            }

            return successResponse(title ?: "", "title" to title)
        }

        private fun handleGetHtml(): Response {
            var html: String? = null
            val lock = Object()

            runOnMainThread {
                BrowserActivity.webView?.evaluateJavascript(
                    "document.documentElement.outerHTML"
                ) { value ->
                    synchronized(lock) {
                        html = value
                        lock.notify()
                    }
                }
            }

            synchronized(lock) {
                try {
                    lock.wait(5000)
                } catch (e: InterruptedException) {
                    return errorResponse("Timeout")
                }
            }

            return successResponse("HTML retrieved", "html" to html)
        }

        private fun handlePing(): Response {
            return successResponse("pong",
                "status" to "ok",
                "port" to activePort,
                "requestedPort" to PORT
            )
        }

        private fun handleStartBubble(): Response {
            val intent = Intent(applicationContext, FloatingBubbleService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                applicationContext.startForegroundService(intent)
            } else {
                applicationContext.startService(intent)
            }
            return successResponse("Floating bubble started")
        }

        private fun handleStopBubble(): Response {
            val intent = Intent(applicationContext, FloatingBubbleService::class.java)
            applicationContext.stopService(intent)
            return successResponse("Floating bubble stopped")
        }

        private fun handleMinimizeBubble(): Response {
            FloatingBubbleService.minimizeWindow()
            return successResponse("Window minimized to bubble")
        }

        // UserAgent preset handlers
        private fun handleGetUa(): Response {
            val mode = FloatingBubbleService.getUaMode()
            val ua = FloatingBubbleService.getCurrentUa()
            return successResponse("Current UA mode: $mode",
                "mode" to mode,
                "userAgent" to ua
            )
        }

        private fun handleSetUaDefault(): Response {
            FloatingBubbleService.setUaMode(FloatingBubbleService.UA_MODE_DEFAULT)
            return successResponse("UA set to the engine's own Android WebView UA",
                "mode" to FloatingBubbleService.UA_MODE_DEFAULT,
                "userAgent" to FloatingBubbleService.getCurrentUa()
            )
        }

        private fun handleSetUaGoogleLogin(): Response {
            // Google login mode: Android Chrome UA + window.chrome injection
            // Bypasses Google's WebView detection
            FloatingBubbleService.setUaMode(FloatingBubbleService.UA_MODE_GOOGLE_LOGIN)
            return successResponse("UA set to google-login (Android Chrome + WebView bypass)",
                "mode" to FloatingBubbleService.UA_MODE_GOOGLE_LOGIN,
                "userAgent" to FloatingBubbleService.getCurrentUa()
            )
        }

        private fun handleSetUaCustom(session: IHTTPSession): Response {
            val params = parseBody(session)
            val ua = params["ua"] as? String
            return if (ua != null) {
                FloatingBubbleService.setUaMode(FloatingBubbleService.UA_MODE_CUSTOM, ua)
                successResponse("UA set to custom",
                    "mode" to FloatingBubbleService.UA_MODE_CUSTOM,
                    "userAgent" to ua
                )
            } else {
                errorResponse("Missing 'ua' parameter")
            }
        }

        private fun parseBody(session: IHTTPSession): Map<String, Any> {
            val files = mutableMapOf<String, String>()
            try {
                session.parseBody(files)
                val postData = files["postData"] ?: return emptyMap()
                return gson.fromJson(postData, Map::class.java) as Map<String, Any>
            } catch (e: Exception) {
                Log.e(TAG, "Failed to parse body", e)
                return emptyMap()
            }
        }

        /**
         * Raw request body as org.json, which is what FingerprintProfile parses.
         * Gson is only used for serialising responses.
         */
        private fun parseBodyJson(session: IHTTPSession): org.json.JSONObject? {
            val files = mutableMapOf<String, String>()
            return try {
                session.parseBody(files)
                val postData = files["postData"] ?: return null
                org.json.JSONObject(postData)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to parse body as JSON", e)
                null
            }
        }

        // ---- port -----------------------------------------------------------

        private fun handleGetPort(): Response = successResponse(
            "HTTP API port",
            "port" to activePort,
            "requestedPort" to getRequestedPort()
        )

        /**
         * Move the HTTP API to a caller-chosen port.
         *
         * The response carries the port the server actually ended up on, which
         * may differ from the request when it is taken — and the caller needs
         * that value to keep talking to the API.
         */
        private fun handleSetPort(session: IHTTPSession): Response {
            val params = parseBody(session)
            val port = when (val raw = params["port"]) {
                is Number -> raw.toInt()
                is String -> raw.toIntOrNull()
                else -> null
            } ?: return errorResponse("Missing or invalid 'port'")

            if (port !in 1024..65535) {
                return errorResponse("Port must be between 1024 and 65535")
            }
            if (!setPort(applicationContext, port)) {
                return newFixedLengthResponse(
                    Response.Status.CONFLICT, "application/json",
                    gson.toJson(mapOf(
                        "success" to false,
                        "error" to "Port $port is unavailable",
                        "port" to activePort
                    ))
                )
            }
            return successResponse(
                "HTTP API moved to port $activePort",
                "port" to activePort,
                "requestedPort" to port
            )
        }

        // ---- proxy ----------------------------------------------------------

        private fun handleGetProxy(): Response = successResponse(
            "Proxy status",
            "supported" to WebViewProxy.isSupported(),
            "proxy" to WebViewProxy.current()
        )

        /**
         * Install a proxy for every WebView request. One-shot: the rules apply
         * until `/proxy/clear` or the process restarts, and nothing is persisted,
         * so a proxy cannot silently outlive the run that asked for it.
         */
        private fun handleSetProxy(session: IHTTPSession): Response {
            val params = parseBody(session)
            val spec = params["proxy"] as? String ?: params["url"] as? String
                ?: return errorResponse("Missing 'proxy' (host:port or scheme://host:port)")
            if (!WebViewProxy.isSupported()) {
                return errorResponse(
                    "This WebView build does not support proxy override " +
                        "(PROXY_OVERRIDE feature missing)"
                )
            }
            var failure: String? = null
            val lock = Object()
            WebViewProxy.set(spec) { err ->
                synchronized(lock) { failure = err; lock.notify() }
            }
            synchronized(lock) {
                try {
                    lock.wait(8000)
                } catch (e: InterruptedException) {
                    return errorResponse("Timeout waiting for proxy to apply")
                }
            }
            val err = failure
            return if (err == null) {
                successResponse(
                    "Proxy set; reload the page to route through it",
                    "proxy" to WebViewProxy.current()
                )
            } else {
                errorResponse(err)
            }
        }

        private fun handleClearProxy(): Response {
            if (!WebViewProxy.isSupported()) {
                return errorResponse("This WebView build does not support proxy override")
            }
            var failure: String? = null
            val lock = Object()
            WebViewProxy.clear { err ->
                synchronized(lock) { failure = err; lock.notify() }
            }
            synchronized(lock) {
                try {
                    lock.wait(8000)
                } catch (e: InterruptedException) {
                    return errorResponse("Timeout waiting for proxy to clear")
                }
            }
            val err = failure
            return if (err == null) {
                successResponse("Proxy cleared; traffic is direct again")
            } else {
                errorResponse(err)
            }
        }

        // ---- Castle token minting -------------------------------------------

        /**
         * Mint a Castle request token in a blank document, without loading x.com.
         *
         * Castle's SDK is pure client-side: given the publishable key it
         * collects the fingerprint and returns a token, with no network call of
         * its own. Loading the whole x.com onboarding page just to get one is
         * unnecessary — a blank page plus the SDK script produces the same
         * token, because the signals it reads are properties of the engine, not
         * of the site.
         *
         * Body: {"pk": "pk_...", "script": "<SDK source or URL>", "wait": ms}
         *   - `script` may be raw JavaScript, or a URL to fetch it from.
         *   - `pk` is the Castle publishable key.
         *
         * Returns {"token": "ds_..."} or the error the SDK raised.
         */
        private fun handleCastleMint(session: IHTTPSession): Response {
            val params = parseBody(session)
            val pk = params["pk"] as? String
                ?: return errorResponse("Missing 'pk'")
            val script = params["script"] as? String
                ?: return errorResponse("Missing 'script' (SDK source or URL)")
            val wait = (params["wait"] as? Number)?.toLong() ?: 8000L

            val webView = BrowserActivity.webView
                ?: return errorResponse("WebView not ready")

            // A blank same-origin document. `about:blank` has an opaque origin
            // in some builds, which makes script injection awkward; a data: URL
            // with a minimal document is a normal document with a real origin.
            val blank = "data:text/html,<html><head></head><body></body></html>"

            val scriptJson = gson.toJson(script)
            val pkJson = gson.toJson(pk)
            val runner = """
                (function () {
                  window.__castleResult = null;
                  window.__castleError = null;
                  function boot(src) {
                    try {
                      var el = document.createElement('script');
                      el.textContent = src;
                      document.head.appendChild(el);
                    } catch (e) {
                      window.__castleError = 'inject: ' + e;
                      return;
                    }
                    var C = window.Castle || window.__CASTLE ||
                            (window.CastleJS && window.CastleJS.default);
                    if (!C) {
                      window.__castleError = 'SDK did not expose Castle';
                      return;
                    }
                    try { C.configure({ pk: $pkJson }); } catch (e) {}
                    Promise.resolve(C.createRequestToken())
                      .then(function (t) { window.__castleResult = t; })
                      .catch(function (e) { window.__castleError = String(e); });
                  }
                  var src = $scriptJson;
                  if (/^https?:\/\//.test(src)) {
                    var x = new XMLHttpRequest();
                    x.open('GET', src, true);
                    x.onload = function () { boot(x.responseText); };
                    x.onerror = function () { window.__castleError = 'fetch failed'; };
                    x.send();
                  } else {
                    boot(src);
                  }
                })();
            """.trimIndent()

            var token: String? = null
            var failure: String? = null
            val lock = Object()

            runOnMainThread {
                webView.loadUrl(blank)
                webView.postDelayed({
                    webView.evaluateJavascript(runner) {
                        // Poll until the promise settles or the budget expires.
                        val deadline = System.currentTimeMillis() + wait
                        val poll = object : Runnable {
                            override fun run() {
                                webView.evaluateJavascript(
                                    "JSON.stringify({t:window.__castleResult,e:window.__castleError})"
                                ) { raw ->
                                    val v = try {
                                        gson.fromJson(raw, String::class.java)
                                    } catch (e: Exception) { null }
                                    val o = try {
                                        if (v != null) org.json.JSONObject(v) else null
                                    } catch (e: Exception) { null }
                                    val t = o?.optString("t")?.takeIf { it.isNotEmpty() && it != "null" }
                                    val e = o?.optString("e")?.takeIf { it.isNotEmpty() && it != "null" }
                                    if (t != null || e != null ||
                                        System.currentTimeMillis() > deadline) {
                                        synchronized(lock) {
                                            token = t
                                            failure = e
                                            lock.notify()
                                        }
                                    } else {
                                        webView.postDelayed(this, 250)
                                    }
                                }
                            }
                        }
                        webView.postDelayed(poll, 250)
                    }
                }, 350)
            }

            synchronized(lock) {
                try {
                    lock.wait(wait + 3000)
                } catch (e: InterruptedException) {
                    return errorResponse("Timeout")
                }
            }

            val t = token
            return if (t != null) {
                successResponse("Token minted", "token" to t, "length" to t.length)
            } else {
                errorResponse(failure ?: "No token produced within ${wait}ms")
            }
        }

        /**
         * Run arbitrary JavaScript in a blank document and return the result.
         *
         * This is the escape hatch for driving the SDK directly: the caller can
         * post the SDK source, its own glue code, and read back whatever it
         * computed — without loading a third-party page or having the WebView
         * navigate away from what it was showing.
         *
         * Body: {"script": "...", "wait": ms}
         */
        private fun handleCastleRun(session: IHTTPSession): Response {
            val params = parseBody(session)
            val script = params["script"] as? String
                ?: return errorResponse("Missing 'script'")
            val wait = (params["wait"] as? Number)?.toLong() ?: 8000L

            val webView = BrowserActivity.webView
                ?: return errorResponse("WebView not ready")

            val blank = "data:text/html,<html><head></head><body></body></html>"
            val wrapped = """
                (function () {
                  window.__runResult = null;
                  window.__runError = null;
                  try {
                    Promise.resolve((function () { $script })())
                      .then(function (v) { window.__runResult = v; })
                      .catch(function (e) { window.__runError = String(e); });
                  } catch (e) {
                    window.__runError = String(e);
                  }
                })();
            """.trimIndent()

            var result: String? = null
            var failure: String? = null
            val lock = Object()

            runOnMainThread {
                webView.loadUrl(blank)
                webView.postDelayed({
                    webView.evaluateJavascript(wrapped) {
                        val deadline = System.currentTimeMillis() + wait
                        val poll = object : Runnable {
                            override fun run() {
                                webView.evaluateJavascript(
                                    "JSON.stringify({r:window.__runResult,e:window.__runError})"
                                ) { raw ->
                                    val v = try {
                                        gson.fromJson(raw, String::class.java)
                                    } catch (e: Exception) { null }
                                    val o = try {
                                        if (v != null) org.json.JSONObject(v) else null
                                    } catch (e: Exception) { null }
                                    val r = o?.optString("r")
                                    val e = o?.optString("e")?.takeIf { it != "null" && it.isNotEmpty() }
                                    val done = (r != null && r != "null" && r.isNotEmpty()) ||
                                        e != null || System.currentTimeMillis() > deadline
                                    if (done) {
                                        synchronized(lock) {
                                            result = r
                                            failure = e
                                            lock.notify()
                                        }
                                    } else {
                                        webView.postDelayed(this, 200)
                                    }
                                }
                            }
                        }
                        webView.postDelayed(poll, 200)
                    }
                }, 350)
            }

            synchronized(lock) {
                try {
                    lock.wait(wait + 3000)
                } catch (e: InterruptedException) {
                    return errorResponse("Timeout")
                }
            }

            val r = result
            return if (r != null && r != "null") {
                // `r` is whatever the script resolved to, already JSON-encoded
                // by JSON.stringify on the page side. If it is not valid JSON
                // (a bare string the page returned), fall back to encoding it.
                val asJson = try {
                    org.json.JSONTokener(r).nextValue()
                    r
                } catch (e: Exception) {
                    gson.toJson(r)
                }
                newFixedLengthResponse(
                    Response.Status.OK, "application/json",
                    """{"success":true,"message":"ran","result":$asJson}"""
                )
            } else {
                errorResponse(failure ?: "No result within ${wait}ms")
            }
        }

        /**
         * Mint a token from the x.com page that is already loaded.
         *
         * The page ships Castle itself, so once it has booted there is no need
         * to inject anything: call the SDK the page already loaded. This is the
         * cheapest path and the one closest to what a real visitor produces,
         * because it runs against the same origin, cookies and loaded resources.
         *
         * The page must already be on an x.com URL; this does not navigate.
         */
        private fun handleCastlePage(): Response {
            val webView = BrowserActivity.webView
                ?: return errorResponse("WebView not ready")
            val url = webView.url ?: ""
            if (!url.contains("x.com")) {
                return errorResponse(
                    "WebView is on \"$url\"; navigate to x.com first " +
                        "(or use /castle/mint with an explicit SDK source)"
                )
            }

            var token: String? = null
            var failure: String? = null
            val lock = Object()
            val script = """
                (function () {
                  var C = window.Castle || window.__CASTLE ||
                          (window.CastleJS && window.CastleJS.default);
                  if (!C) return JSON.stringify({e: 'Castle not present on this page'});
                  window.__pageTok = null;
                  window.__pageErr = null;
                  Promise.resolve(C.createRequestToken())
                    .then(function (t) { window.__pageTok = t; })
                    .catch(function (e) { window.__pageErr = String(e); });
                  return 'started';
                })();
            """.trimIndent()

            runOnMainThread {
                webView.evaluateJavascript(script) {
                    val deadline = System.currentTimeMillis() + 12000
                    val poll = object : Runnable {
                        override fun run() {
                            webView.evaluateJavascript(
                                "JSON.stringify({t:window.__pageTok,e:window.__pageErr})"
                            ) { raw ->
                                val v = try {
                                    gson.fromJson(raw, String::class.java)
                                } catch (e: Exception) { null }
                                val o = try {
                                    if (v != null) org.json.JSONObject(v) else null
                                } catch (e: Exception) { null }
                                val t = o?.optString("t")?.takeIf { it.isNotEmpty() && it != "null" }
                                val e = o?.optString("e")?.takeIf { it.isNotEmpty() && it != "null" }
                                if (t != null || e != null ||
                                    System.currentTimeMillis() > deadline) {
                                    synchronized(lock) {
                                        token = t
                                        failure = e
                                        lock.notify()
                                    }
                                } else {
                                    webView.postDelayed(this, 250)
                                }
                            }
                        }
                    }
                    webView.postDelayed(poll, 250)
                }
            }

            synchronized(lock) {
                try {
                    lock.wait(15000)
                } catch (e: InterruptedException) {
                    return errorResponse("Timeout")
                }
            }

            val t = token
            return if (t != null) {
                successResponse("Token minted from the loaded page",
                    "token" to t, "length" to t.length, "url" to url)
            } else {
                errorResponse(failure ?: "No token within 12s")
            }
        }

        // ---- CSP ------------------------------------------------------------

        private fun handleGetCsp(): Response = successResponse(
            "CSP override status",
            "enabled" to FloatingBubbleService.isIgnoringCsp()
        )

        /**
         * Turn CSP stripping on or off.
         *
         * Body: {"enabled": true, "hosts": "x\\.com$"} — `hosts` is a regular
         * expression matched against the request URL, defaulting to every host.
         */
        private fun handleSetCsp(session: IHTTPSession): Response {
            val params = parseBody(session)
            val enabled = when (val v = params["enabled"]) {
                is Boolean -> v
                is String -> v.equals("true", true) || v == "1"
                null -> true
                else -> true
            }
            val hosts = params["hosts"] as? String ?: ".*"
            if (!FloatingBubbleService.setIgnoreCsp(enabled, hosts)) {
                return errorResponse("Invalid 'hosts' regular expression")
            }
            // The policy is applied per document, so the current page keeps the
            // old behaviour until it reloads.
            runOnMainThread { BrowserActivity.webView?.reload() }
            return successResponse(
                if (enabled) "CSP will be stripped for /$hosts/ and the page reloaded"
                else "CSP override disabled and the page reloaded",
                "enabled" to enabled, "hosts" to hosts
            )
        }

        // ---- full reset -----------------------------------------------------

        /**
         * Roll the WebView onto a fresh profile.
         *
         * No process restart and no directory deletion: a profile owns its own
         * cookie jar, Local Storage, IndexedDB and cache, so replacing it clears
         * all of that state at once while the app keeps running. The proxy is
         * process-wide and is therefore unaffected.
         *
         * Requires the WebView to support multi-profile; the response says so
         * when it does not.
         */
        private fun handleReset(): Response {
            // A reset destroys the WebView and builds a replacement, but that
            // replacement only runs JavaScript once it is attached to a window —
            // which the bubble service owns. Start it first so the reset does
            // not leave the app with a WebView that silently does nothing.
            if (!FloatingBubbleService.isRunning()) {
                try {
                    val intent = Intent(applicationContext,
                        FloatingBubbleService::class.java)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        applicationContext.startForegroundService(intent)
                    } else {
                        applicationContext.startService(intent)
                    }
                    // Give it a moment to reach onCreate and build its window.
                    Thread.sleep(600)
                } catch (e: Exception) {
                    Log.w(TAG, "could not start bubble service before reset", e)
                }
            }

            var report: FullReset.Report? = null
            val lock = Object()
            runOnMainThread {
                report = FullReset.run(applicationContext) { fresh ->
                    FloatingBubbleService.adoptWebView(fresh)
                }
                synchronized(lock) { lock.notify() }
            }
            synchronized(lock) {
                try {
                    lock.wait(20000)
                } catch (e: InterruptedException) {
                    return errorResponse("Timeout during reset")
                }
            }
            val r = report ?: return errorResponse("Reset did not run")

            if (!r.supported) {
                return newFixedLengthResponse(
                    Response.Status.NOT_IMPLEMENTED, "application/json",
                    gson.toJson(mapOf(
                        "success" to false,
                        "error" to "This WebView build has no multi-profile support, " +
                            "so an in-process reset is not possible",
                        "supported" to false
                    ))
                )
            }

            return newFixedLengthResponse(
                Response.Status.OK, "application/json",
                gson.toJson(mapOf(
                    "success" to r.failed.isEmpty(),
                    "message" to if (r.failed.isEmpty()) "Reset complete"
                                  else "Reset incomplete: ${r.failed.joinToString()}",
                    "cleared" to r.cleared,
                    "failed" to r.failed,
                    "profile" to r.profile
                ))
            )
        }

        // ---- fingerprint ----------------------------------------------------

        private fun handleGetFingerprint(): Response {
            val fp = FloatingBubbleService.getFingerprint()
            return successResponse(
                if (fp.isEmpty) "No fingerprint set" else "Fingerprint active",
                "fingerprint" to gson.toJson(fp.raw + fingerprintFields(fp)),
                "active" to !fp.isEmpty
            )
        }

        private fun fingerprintFields(fp: FingerprintProfile): Map<String, Any?> =
            buildMap {
                fp.userAgent?.let { put("userAgent", it) }
                fp.platform?.let { put("platform", it) }
                fp.vendor?.let { put("vendor", it) }
                fp.language?.let { put("language", it) }
                fp.languages?.let { put("languages", it) }
                fp.hardwareConcurrency?.let { put("hardwareConcurrency", it) }
                fp.deviceMemory?.let { put("deviceMemory", it) }
                fp.maxTouchPoints?.let { put("maxTouchPoints", it) }
                fp.screenWidth?.let { put("screenWidth", it) }
                fp.screenHeight?.let { put("screenHeight", it) }
                fp.availWidth?.let { put("availWidth", it) }
                fp.availHeight?.let { put("availHeight", it) }
                fp.colorDepth?.let { put("colorDepth", it) }
                fp.devicePixelRatio?.let { put("devicePixelRatio", it) }
                fp.webglVendor?.let { put("webglVendor", it) }
                fp.webglRenderer?.let { put("webglRenderer", it) }
                fp.timezone?.let { put("timezone", it) }
                fp.webdriver?.let { put("webdriver", it) }
                fp.chromeObject?.let { put("chromeObject", it) }
                fp.canvasNoise?.let { put("canvasNoise", it) }
                fp.audioNoise?.let { put("audioNoise", it) }
            }

        /**
         * Accepts either the fingerprint object directly or `{"fingerprint": {...}}`,
         * so a caller can post a whole config blob without unwrapping it.
         *
         * Self-contradictory profiles are rejected rather than applied: a
         * desktop plugin list on an Android UA is not a cosmetic problem, it is
         * the exact pair of values a spoof check compares, so letting it through
         * would waste an attempt.
         */
        private fun handleSetFingerprint(session: IHTTPSession): Response {
            val root = parseBodyJson(session) ?: return errorResponse("Invalid JSON body")
            val obj = root.optJSONObject("fingerprint") ?: root
            if (obj.length() == 0) return errorResponse("Empty fingerprint object")
            val profile = FingerprintProfile.fromJson(obj)

            val problems = profile.inconsistencies()
            if (problems.isNotEmpty()) {
                return newFixedLengthResponse(
                    Response.Status.BAD_REQUEST, "application/json",
                    gson.toJson(mapOf(
                        "success" to false,
                        "error" to "Fingerprint is self-contradictory",
                        "inconsistencies" to problems
                    ))
                )
            }

            FloatingBubbleService.setFingerprint(profile)
            return successResponse(
                "Fingerprint set (${obj.length()} fields)",
                "fingerprint" to gson.toJson(fingerprintFields(profile)),
                "userAgent" to FloatingBubbleService.getCurrentUa()
            )
        }

        /**
         * Report contradictions in a profile without applying it, so a caller
         * can validate a config before spending a request on it.
         */
        private fun handleValidateFingerprint(session: IHTTPSession): Response {
            val root = parseBodyJson(session) ?: return errorResponse("Invalid JSON body")
            val obj = root.optJSONObject("fingerprint") ?: root
            val problems = FingerprintProfile.fromJson(obj).inconsistencies()
            return newFixedLengthResponse(
                Response.Status.OK, "application/json",
                gson.toJson(mapOf(
                    "success" to true,
                    "consistent" to problems.isEmpty(),
                    "inconsistencies" to problems
                ))
            )
        }

        /**
         * Re-apply the current profile.
         *
         * Setting a profile already reloads; this exists for the case where the
         * page navigated somewhere that discarded the overrides and the caller
         * wants them back without re-posting the profile.
         */
        private fun handleApplyFingerprint(): Response {
            val fp = FloatingBubbleService.getFingerprint()
            if (fp.isEmpty) return errorResponse("No fingerprint set")
            FloatingBubbleService.setFingerprint(fp)
            return successResponse("Fingerprint re-applied and page reloaded")
        }

        private fun handleResetFingerprint(): Response {
            FloatingBubbleService.clearFingerprint()
            return successResponse("Fingerprint cleared")
        }

        /**
         * Read back what the page actually reports, so a caller can verify the
         * overrides landed instead of assuming they did.
         */
        private fun handleProbeFingerprint(): Response {
            var result: String? = null
            val lock = Object()
            val script = """
                (function () {
                  var gl = null;
                  try {
                    var c = document.createElement('canvas');
                    gl = c.getContext('webgl') || c.getContext('experimental-webgl');
                  } catch (e) {}
                  var out = {
                    userAgent: navigator.userAgent,
                    platform: navigator.platform,
                    vendor: navigator.vendor,
                    language: navigator.language,
                    languages: navigator.languages,
                    hardwareConcurrency: navigator.hardwareConcurrency,
                    deviceMemory: navigator.deviceMemory,
                    maxTouchPoints: navigator.maxTouchPoints,
                    webdriver: navigator.webdriver,
                    hasChrome: !!window.chrome,
                    plugins: navigator.plugins ? navigator.plugins.length : null,
                    mimeTypes: navigator.mimeTypes ? navigator.mimeTypes.length : null,
                    screen: [screen.width, screen.height, screen.availWidth, screen.availHeight, screen.colorDepth],
                    devicePixelRatio: window.devicePixelRatio,
                    timezone: Intl.DateTimeFormat().resolvedOptions().timeZone,
                    tzOffset: new Date().getTimezoneOffset(),
                    webglVendor: gl ? gl.getParameter(37445) : null,
                    webglRenderer: gl ? gl.getParameter(37446) : null,
                    uaDataPlatform: navigator.userAgentData ? navigator.userAgentData.platform : null,
                    notifPermission: (typeof Notification !== 'undefined') ? Notification.permission : null,
                    canvasLen: (function () {
                      try {
                        var c = document.createElement('canvas');
                        c.width = 200; c.height = 50;
                        var x = c.getContext('2d');
                        x.textBaseline = 'top'; x.font = '14px Arial';
                        x.fillStyle = '#f60'; x.fillRect(0, 0, 100, 20);
                        x.fillStyle = '#069'; x.fillText('Cwm fjordbank', 2, 2);
                        return c.toDataURL().length;
                      } catch (e) { return -1; }
                    })()
                  };
                  return JSON.stringify(out);
                })();
            """.trimIndent()

            runOnMainThread {
                BrowserActivity.webView?.evaluateJavascript(script) { value ->
                    synchronized(lock) {
                        result = value
                        lock.notify()
                    }
                }
            }

            synchronized(lock) {
                try {
                    lock.wait(5000)
                } catch (e: InterruptedException) {
                    return errorResponse("Timeout")
                }
            }

            val raw = result ?: return errorResponse("No result")
            // evaluateJavascript returns a JSON-encoded string; unwrap it so the
            // caller gets an object rather than a doubly-encoded blob.
            val unwrapped = try {
                gson.fromJson(raw, String::class.java)
            } catch (e: Exception) {
                raw
            }
            return newFixedLengthResponse(
                Response.Status.OK, "application/json",
                """{"success":true,"message":"probe","probe":$unwrapped}"""
            )
        }

        private fun successResponse(message: String, vararg data: Pair<String, Any?>): Response {
            val result = mutableMapOf<String, Any?>(
                "success" to true,
                "message" to message
            )
            data.forEach { (key, value) ->
                result[key] = value
            }
            return newFixedLengthResponse(
                Response.Status.OK,
                "application/json",
                gson.toJson(result)
            )
        }

        private fun errorResponse(message: String): Response {
            val result = mapOf(
                "success" to false,
                "error" to message
            )
            return newFixedLengthResponse(
                Response.Status.BAD_REQUEST,
                "application/json",
                gson.toJson(result)
            )
        }

        private fun runOnMainThread(action: () -> Unit) {
            Handler(Looper.getMainLooper()).post(action)
        }
    }
}

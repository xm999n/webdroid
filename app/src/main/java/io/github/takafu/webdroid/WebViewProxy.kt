package io.github.takafu.webdroid

import android.content.Context
import android.util.Log
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import java.util.concurrent.Executor

/**
 * One-shot proxy configuration for the WebView.
 *
 * WebView proxy settings are process-wide and asynchronous: `setProxyOverride`
 * returns before the new rules are live, and the caller has to wait for the
 * callback. Both directions are exposed so a caller can set a proxy, verify the
 * page is actually going through it, and clear it again.
 *
 * Requires the WebView APK to support proxy overrides; that is checked before
 * anything is attempted, because calling into an unsupported feature throws.
 */
object WebViewProxy {

    private const val TAG = "WebViewProxy"

    /** Direct executor: the callback runs on the WebView's thread and only flips a flag. */
    private val executor = Executor { it.run() }

    @Volatile
    private var current: String? = null

    fun isSupported(): Boolean =
        WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)

    /** The proxy currently installed, or null for direct. */
    fun current(): String? = current

    /**
     * Install a proxy for every request the WebView makes.
     *
     * Accepts `host:port`, `http://host:port` or `socks5://host:port`. A bare
     * `host:port` is treated as HTTP, which is what a local forwarder such as
     * `127.0.0.1:2080` speaks.
     *
     * The callback fires once the rules are applied; [onResult] gets null on
     * success or the failure reason.
     */
    fun set(spec: String, onResult: (String?) -> Unit) {
        if (!isSupported()) {
            onResult("WebView does not support proxy override")
            return
        }
        val normalized = normalize(spec)
        if (normalized == null) {
            onResult("Invalid proxy \"$spec\"; expected host:port or scheme://host:port")
            return
        }
        try {
            val config = ProxyConfig.Builder()
                .addProxyRule(normalized)
                .build()
            // No addDirect() fallback: that rule sends anything not matching a
            // proxy straight out, so a request to a host the rule missed would
            // leak the real address. With one catch-all rule every request
            // matches it, which is the intent.
            ProxyController.getInstance().setProxyOverride(config, executor) {
                current = normalized
                Log.i(TAG, "proxy set: $normalized")
                onResult(null)
            }
        } catch (e: Exception) {
            Log.e(TAG, "setProxyOverride failed", e)
            onResult(e.message ?: e.toString())
        }
    }

    /** Clear the override and go direct again. */
    fun clear(onResult: (String?) -> Unit) {
        if (!isSupported()) {
            onResult("WebView does not support proxy override")
            return
        }
        try {
            ProxyController.getInstance().clearProxyOverride(executor) {
                current = null
                Log.i(TAG, "proxy cleared")
                onResult(null)
            }
        } catch (e: Exception) {
            Log.e(TAG, "clearProxyOverride failed", e)
            onResult(e.message ?: e.toString())
        }
    }

    /**
     * Normalise a proxy spec to the `scheme://host:port` form ProxyConfig wants.
     * Returns null when it cannot be parsed, so a typo is reported instead of
     * silently becoming a direct connection.
     */
    private fun normalize(spec: String): String? {
        val s = spec.trim()
        if (s.isEmpty()) return null
        val withScheme = if (s.contains("://")) s else "http://$s"
        val scheme = withScheme.substringBefore("://").lowercase()
        if (scheme !in setOf("http", "https", "socks", "socks4", "socks5")) return null
        val rest = withScheme.substringAfter("://")
        if (rest.isEmpty()) return null
        // Strip any credentials: ProxyConfig takes them separately, and leaving
        // them in the host part makes the rule unmatchable.
        val hostPort = rest.substringAfterLast("@")
        val host = hostPort.substringBeforeLast(":", "")
        val port = hostPort.substringAfterLast(":", "")
        if (host.isEmpty()) return null
        if (port.isEmpty() || port.toIntOrNull() !in 1..65535) return null
        return "$scheme://$host:$port"
    }
}

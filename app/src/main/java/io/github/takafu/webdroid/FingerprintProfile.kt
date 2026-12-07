package io.github.takafu.webdroid

import org.json.JSONObject

/**
 * A browser fingerprint supplied by the caller, applied to every page the
 * WebView loads.
 *
 * The point of driving this from the API rather than from constants is that a
 * WebView's real identity is fixed at the engine level: `navigator.platform`
 * says "Linux armv8l", the UA string contains a "wv" token, `window.chrome` is
 * missing, and WebGL reports whatever the device GPU happens to be. Any
 * anti-bot check that cross-references two of those surfaces sees the mismatch.
 * Everything here is a lie the caller chooses, so the whole set can be kept
 * self-consistent with the User-Agent that is actually sent.
 *
 * Fields are all optional. Anything absent is left at the engine's real value,
 * so a partial profile degrades to a partial override rather than to garbage.
 */
data class FingerprintProfile(
    val userAgent: String? = null,
    val platform: String? = null,
    val vendor: String? = null,
    val appVersion: String? = null,
    val language: String? = null,
    val languages: List<String>? = null,
    val hardwareConcurrency: Int? = null,
    val deviceMemory: Double? = null,
    val maxTouchPoints: Int? = null,
    val screenWidth: Int? = null,
    val screenHeight: Int? = null,
    val availWidth: Int? = null,
    val availHeight: Int? = null,
    val colorDepth: Int? = null,
    val devicePixelRatio: Double? = null,
    val webglVendor: String? = null,
    val webglRenderer: String? = null,
    val timezone: String? = null,
    val webdriver: Boolean? = null,
    val chromeObject: Boolean? = null,
    val plugins: List<String>? = null,
    val mimeTypes: List<String>? = null,
    val canvasNoise: Double? = null,
    val audioNoise: Double? = null,
    val uaBrands: String? = null,
    val uaMobile: Boolean? = null,
    val uaPlatform: String? = null,
    val notifPermission: String? = null,
    val pdfViewerEnabled: Boolean? = null,
    val connection: Map<String, Any>? = null,
    val battery: Map<String, Any>? = null,
    val raw: Map<String, Any?> = emptyMap(),
) {
    /**
     * True when the profile carries nothing to apply.
     *
     * Every named field counts, not just `raw`: a profile built from the API's
     * documented fields lands in the named properties and leaves `raw` empty,
     * so testing only `raw` reported "no fingerprint set" for a profile that
     * was fully populated.
     */
    val isEmpty: Boolean
        get() = raw.isEmpty() &&
            userAgent == null && platform == null && vendor == null &&
            appVersion == null && language == null && languages == null &&
            hardwareConcurrency == null && deviceMemory == null &&
            maxTouchPoints == null && screenWidth == null &&
            screenHeight == null && availWidth == null && availHeight == null &&
            colorDepth == null && devicePixelRatio == null &&
            webglVendor == null && webglRenderer == null && timezone == null &&
            webdriver == null && chromeObject == null && plugins == null &&
            mimeTypes == null && canvasNoise == null && audioNoise == null &&
            uaBrands == null && uaMobile == null && uaPlatform == null &&
            notifPermission == null && pdfViewerEnabled == null &&
            connection == null && battery == null

    /**
     * Cross-field contradictions that a fingerprinting script can read without
     * any heuristics.
     *
     * These are not style warnings. Each one is a pair of values that cannot
     * both be true of one browser, and the checks that look for them are cheap:
     * an Android UA next to a desktop plugin list, or a mobile UA next to
     * `platform: Win32`, is exactly the shape a spoofed profile takes.
     *
     * This WebView runs on Android. A profile describing another OS is rejected
     * rather than applied, because the engine's own surfaces (WebGL, fonts,
     * canvas, the Android system WebView build) still say Android no matter what
     * the getters return, so the lie cannot be made whole.
     *
     * Returns an empty list when the profile is self-consistent.
     */
    fun inconsistencies(): List<String> {
        val problems = mutableListOf<String>()
        val ua = userAgent ?: ""
        val uaMobile = Regex("Mobile|Android|iPhone|iPad").containsMatchIn(ua)
        val uaAndroid = ua.contains("Android", ignoreCase = true)
        val uaDesktop = ua.isNotEmpty() && !uaMobile

        // This is an Android WebView; claiming to be another OS is not a
        // profile choice, it is an unwinnable contradiction.
        if (ua.isNotEmpty() && !uaAndroid) {
            problems += "userAgent is not Android; this WebView runs on Android " +
                "and cannot hide that from the engine's own surfaces"
        }
        if (platform != null && platform != "Linux armv8l" && platform != "Linux aarch64") {
            problems += "platform \"$platform\" contradicts Android (expected Linux armv8l)"
        }
        if (uaDesktop) {
            problems += "userAgent claims a desktop OS; this WebView runs on Android"
        }

        // Chrome on Android reports an empty plugin list; the PDF Viewer
        // entries are desktop-only.
        if (uaAndroid && !plugins.isNullOrEmpty()) {
            problems += "userAgent claims Android but plugins has " +
                "${plugins.size} entries (Android Chrome reports none)"
        }
        if (uaAndroid && !mimeTypes.isNullOrEmpty()) {
            problems += "userAgent claims Android but mimeTypes has " +
                "${mimeTypes.size} entries (Android Chrome reports none)"
        }
        if (uaAndroid && pdfViewerEnabled == true) {
            problems += "userAgent claims Android but pdfViewerEnabled is true " +
                "(Android Chrome reports false)"
        }

        // Touch points: a phone always has them.
        maxTouchPoints?.let { t ->
            if (uaAndroid && t == 0) {
                problems += "userAgent claims Android but maxTouchPoints is 0"
            }
        }

        // A desktop GPU string on a phone is the classic spoof signature.
        webglRenderer?.let { r ->
            val desktopGpu = listOf("NVIDIA", "GeForce", "Radeon", "Intel", "Direct3D11")
                .any { r.contains(it, ignoreCase = true) }
            if (uaAndroid && desktopGpu) {
                problems += "userAgent claims Android but webglRenderer is \"$r\""
            }
            val mobileGpu = r.contains("Adreno", true) || r.contains("Mali", true)
            if (uaAndroid && !mobileGpu) {
                problems += "webglRenderer \"$r\" is not an Android GPU " +
                    "(expected Adreno or Mali)"
            }
        }

        // Screen geometry: a phone is portrait and small.
        screenWidth?.let { w ->
            screenHeight?.let { h ->
                if (uaAndroid && w > h) {
                    problems += "userAgent claims Android but screen is landscape " +
                        "(${w}x$h); a phone's screen is portrait"
                }
                if (uaAndroid && w > 1080) {
                    problems += "screen width $w is larger than any phone viewport"
                }
            }
        }

        // uaPlatform mirrors the UA-CH platform, which follows the OS.
        uaPlatform?.let { p ->
            if (uaAndroid && p != "Android") {
                problems += "userAgent claims Android but uaPlatform is \"$p\""
            }
        }
        uaMobile?.let { m ->
            if (uaAndroid && !m) {
                problems += "userAgent claims Android but uaMobile is false"
            }
        }

        // deviceMemory / hardwareConcurrency: phones top out well below desktops.
        deviceMemory?.let { m ->
            if (uaAndroid && m > 16) {
                problems += "deviceMemory $m is higher than any Android device reports"
            }
        }
        hardwareConcurrency?.let { c ->
            if (uaAndroid && c > 16) {
                problems += "hardwareConcurrency $c is higher than any Android device reports"
            }
        }

        return problems
    }

    companion object {
        private fun JSONObject.optIntOrNull(key: String): Int? =
            if (has(key) && !isNull(key)) optInt(key) else null

        private fun JSONObject.optDoubleOrNull(key: String): Double? =
            if (has(key) && !isNull(key)) optDouble(key) else null

        private fun JSONObject.optBoolOrNull(key: String): Boolean? =
            if (has(key) && !isNull(key)) optBoolean(key) else null

        private fun JSONObject.optStringOrNull(key: String): String? =
            if (has(key) && !isNull(key)) optString(key) else null

        private fun JSONObject.optStringList(key: String): List<String>? {
            if (!has(key) || isNull(key)) return null
            val arr = optJSONArray(key) ?: return null
            return (0 until arr.length()).map { arr.optString(it) }
        }

        private fun JSONObject.optMap(key: String): Map<String, Any>? {
            if (!has(key) || isNull(key)) return null
            val o = optJSONObject(key) ?: return null
            val out = mutableMapOf<String, Any>()
            for (k in o.keys()) {
                // get() throws when the key is absent; opt() cannot, and the
                // value may legitimately be JSON null.
                o.opt(k)?.let { out[k] = it }
            }
            return out
        }

        /** Parse the `fingerprint` object of an API request body. */
        fun fromJson(o: JSONObject?): FingerprintProfile {
            if (o == null) return FingerprintProfile()
            val known = setOf(
                "userAgent", "platform", "vendor", "appVersion", "language",
                "languages", "hardwareConcurrency", "deviceMemory",
                "maxTouchPoints", "screenWidth", "screenHeight", "availWidth",
                "availHeight", "colorDepth", "devicePixelRatio", "webglVendor",
                "webglRenderer", "timezone", "webdriver", "chromeObject",
                "plugins", "mimeTypes", "canvasNoise", "audioNoise", "uaBrands",
                "uaMobile", "uaPlatform", "notifPermission", "pdfViewerEnabled",
                "connection", "battery",
            )
            val extra = mutableMapOf<String, Any?>()
            for (k in o.keys()) {
                if (k !in known) extra[k] = o.opt(k)
            }
            return FingerprintProfile(
                userAgent = o.optStringOrNull("userAgent"),
                platform = o.optStringOrNull("platform"),
                vendor = o.optStringOrNull("vendor"),
                appVersion = o.optStringOrNull("appVersion"),
                language = o.optStringOrNull("language"),
                languages = o.optStringList("languages"),
                hardwareConcurrency = o.optIntOrNull("hardwareConcurrency"),
                deviceMemory = o.optDoubleOrNull("deviceMemory"),
                maxTouchPoints = o.optIntOrNull("maxTouchPoints"),
                screenWidth = o.optIntOrNull("screenWidth"),
                screenHeight = o.optIntOrNull("screenHeight"),
                availWidth = o.optIntOrNull("availWidth"),
                availHeight = o.optIntOrNull("availHeight"),
                colorDepth = o.optIntOrNull("colorDepth"),
                devicePixelRatio = o.optDoubleOrNull("devicePixelRatio"),
                webglVendor = o.optStringOrNull("webglVendor"),
                webglRenderer = o.optStringOrNull("webglRenderer"),
                timezone = o.optStringOrNull("timezone"),
                webdriver = o.optBoolOrNull("webdriver"),
                chromeObject = o.optBoolOrNull("chromeObject"),
                plugins = o.optStringList("plugins"),
                mimeTypes = o.optStringList("mimeTypes"),
                canvasNoise = o.optDoubleOrNull("canvasNoise"),
                audioNoise = o.optDoubleOrNull("audioNoise"),
                uaBrands = o.optStringOrNull("uaBrands"),
                uaMobile = o.optBoolOrNull("uaMobile"),
                uaPlatform = o.optStringOrNull("uaPlatform"),
                notifPermission = o.optStringOrNull("notifPermission"),
                pdfViewerEnabled = o.optBoolOrNull("pdfViewerEnabled"),
                connection = o.optMap("connection"),
                battery = o.optMap("battery"),
                raw = extra,
            )
        }
    }
}

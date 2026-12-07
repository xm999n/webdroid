package io.github.takafu.webdroid

/**
 * Builds the JavaScript that installs a [FingerprintProfile] into a page.
 *
 * Two properties matter for anything that checks for tampering:
 *
 *  - The overrides are installed on the **prototype** where the real value
 *    lives, not as own properties on the instance. A check that compares
 *    `navigator.hasOwnProperty('platform')` or walks `getOwnPropertyDescriptor`
 *    then sees the ordinary shape.
 *  - Each replacement getter keeps the original descriptor's `enumerable` and
 *    `configurable`, and reports the same `name`/`length` through
 *    `Function.prototype.toString` by proxying the original function where one
 *    existed.
 *
 * The script is injected with `evaluateJavascript` on `onPageStarted` and again
 * from a `WebViewClient` document-start hook, so it must be idempotent.
 */
object FingerprintScript {

    fun build(profile: FingerprintProfile): String {
        if (profile.isEmpty) return ""

        val parts = mutableListOf<String>()

        parts += """
        (function () {
          if (window.__wdFpInstalled) return;
          window.__wdFpInstalled = true;

          // Replace a getter on a prototype while preserving the descriptor
          // shape and the function's toString() output.
          function defGetter(proto, prop, makeValue) {
            try {
              var d = Object.getOwnPropertyDescriptor(proto, prop);
              if (!d) return false;
              var orig = d.get;
              var g = function () { return makeValue(orig ? orig.call(this) : undefined); };
              try {
                Object.defineProperty(g, 'name', { value: 'get ' + prop, configurable: true });
              } catch (e) {}
              if (orig) {
                try {
                  var s = Function.prototype.toString.call(orig);
                  Object.defineProperty(g, 'toString', {
                    value: function () { return s; }, configurable: true
                  });
                } catch (e) {}
              }
              Object.defineProperty(proto, prop, {
                get: g,
                set: d.set,
                enumerable: d.enumerable,
                configurable: true
              });
              return true;
            } catch (e) { return false; }
          }

          function defValue(proto, prop, value) {
            try {
              var d = Object.getOwnPropertyDescriptor(proto, prop);
              Object.defineProperty(proto, prop, {
                get: function () { return value; },
                set: d && d.set,
                enumerable: d ? d.enumerable : true,
                configurable: true
              });
              return true;
            } catch (e) { return false; }
          }
        """.trimIndent()

        profile.userAgent?.let {
            parts += "defValue(Navigator.prototype, 'userAgent', ${str(it)});"
        }
        profile.appVersion?.let {
            parts += "defValue(Navigator.prototype, 'appVersion', ${str(it)});"
        }
        profile.platform?.let {
            parts += "defValue(Navigator.prototype, 'platform', ${str(it)});"
        }
        profile.vendor?.let {
            parts += "defValue(Navigator.prototype, 'vendor', ${str(it)});"
        }
        profile.language?.let {
            parts += "defValue(Navigator.prototype, 'language', ${str(it)});"
        }
        profile.languages?.let {
            parts += "defValue(Navigator.prototype, 'languages', ${strArray(it)});"
        }
        profile.hardwareConcurrency?.let {
            parts += "defValue(Navigator.prototype, 'hardwareConcurrency', $it);"
        }
        profile.deviceMemory?.let {
            parts += "defValue(Navigator.prototype, 'deviceMemory', ${num(it)});"
        }
        profile.maxTouchPoints?.let {
            parts += "defValue(Navigator.prototype, 'maxTouchPoints', $it);"
        }
        profile.pdfViewerEnabled?.let {
            parts += "defValue(Navigator.prototype, 'pdfViewerEnabled', $it);"
        }
        profile.webdriver?.let { wd ->
            parts += if (wd) "defValue(Navigator.prototype, 'webdriver', true);"
            else "defValue(Navigator.prototype, 'webdriver', false);"
        }

        // screen.* lives on Screen.prototype in Chrome.
        profile.screenWidth?.let {
            parts += "defValue(Screen.prototype, 'width', $it);"
        }
        profile.screenHeight?.let {
            parts += "defValue(Screen.prototype, 'height', $it);"
        }
        profile.availWidth?.let {
            parts += "defValue(Screen.prototype, 'availWidth', $it);"
        }
        profile.availHeight?.let {
            parts += "defValue(Screen.prototype, 'availHeight', $it);"
        }
        profile.colorDepth?.let {
            parts += "defValue(Screen.prototype, 'colorDepth', $it);" +
                     "defValue(Screen.prototype, 'pixelDepth', $it);"
        }
        profile.devicePixelRatio?.let {
            parts += "defGetter(window, 'devicePixelRatio', function () { return ${num(it)}; });"
        }

        // plugins / mimeTypes have to agree with each other: a non-empty plugin
        // list with an empty mimeType list is a shape Chrome never produces.
        if (profile.plugins != null || profile.mimeTypes != null) {
            parts += pluginBlock(profile.plugins ?: emptyList(), profile.mimeTypes ?: emptyList())
        }

        // WebGL: patch getParameter so both the extension object path and the
        // raw enum path return the same values.
        if (profile.webglVendor != null || profile.webglRenderer != null) {
            parts += glBlock(profile.webglVendor, profile.webglRenderer)
        }

        // Canvas: perturb a few pixels so the hash is stable per profile but
        // differs from the engine's real output.
        profile.canvasNoise?.let { parts += canvasBlock(it) }

        // Audio: perturb the rendered buffer by a fixed ratio.
        profile.audioNoise?.let { parts += audioBlock(it) }

        // userAgentData: keep brands/mobile/platform consistent with the UA.
        if (profile.uaBrands != null || profile.uaMobile != null || profile.uaPlatform != null) {
            parts += uaDataBlock(profile)
        }

        profile.timezone?.let { parts += timezoneBlock(it) }

        profile.notifPermission?.let {
            parts += """
            try {
              var od = Object.getOwnPropertyDescriptor(Notification, 'permission');
              Object.defineProperty(Notification, 'permission', {
                get: function () { return ${str(it)}; },
                enumerable: od ? od.enumerable : true, configurable: true
              });
            } catch (e) {}
            """.trimIndent()
        }

        profile.connection?.let { parts += connectionBlock(it) }
        profile.battery?.let { parts += batteryBlock(it) }

        // Chrome's window.chrome object. Its absence is one of the most widely
        // checked WebView tells.
        if (profile.chromeObject == true) {
            parts += chromeBlock()
        }

        parts += "})();"
        return parts.joinToString("\n")
    }

    private fun pluginBlock(plugins: List<String>, mimeTypes: List<String>): String = """
        try {
          var names = ${strArray(plugins)};
          var mimes = ${strArray(mimeTypes)};
          var pluginArr = names.map(function (n) {
            return { name: n, filename: n, description: n, length: 0 };
          });
          var mimeArr = mimes.map(function (m) {
            return { type: m, suffixes: m.split('/').pop(), description: m, enabledPlugin: pluginArr[0] || null };
          });
          pluginArr.forEach(function (p, i) { p.item = function () { return pluginArr[i]; }; });
          var wrap = function (arr, key) {
            var o = arr.slice();
            o.item = function (i) { return arr[i] || null; };
            o.namedItem = function (n) { return arr.filter(function (x) { return x[key] === n; })[0] || null; };
            o.refresh = function () {};
            return o;
          };
          defValue(Navigator.prototype, 'plugins', wrap(pluginArr, 'name'));
          defValue(Navigator.prototype, 'mimeTypes', wrap(mimeArr, 'type'));
        } catch (e) {}
    """.trimIndent()

    private fun glBlock(vendor: String?, renderer: String?): String = """
        try {
          var protos = [];
          if (window.WebGLRenderingContext) protos.push(WebGLRenderingContext.prototype);
          if (window.WebGL2RenderingContext) protos.push(WebGL2RenderingContext.prototype);
          var V = ${vendor?.let { str(it) } ?: "null"};
          var R = ${renderer?.let { str(it) } ?: "null"};
          protos.forEach(function (proto) {
            var origGetParameter = proto.getParameter;
            var origGetExtension = proto.getExtension;
            var ext = {
              UNMASKED_VENDOR_WEBGL: 37445,
              UNMASKED_RENDERER_WEBGL: 37446
            };
            Object.defineProperty(proto, 'getParameter', {
              value: function (p) {
                if (p === 37445 && V !== null) return V;
                if (p === 37446 && R !== null) return R;
                return origGetParameter.call(this, p);
              },
              writable: true, enumerable: false, configurable: true
            });
            Object.defineProperty(proto, 'getExtension', {
              value: function (name) {
                if (name === 'WEBGL_debug_renderer_info') return ext;
                return origGetExtension.call(this, name);
              },
              writable: true, enumerable: false, configurable: true
            });
          });
        } catch (e) {}
    """.trimIndent()

    private fun canvasBlock(noise: Double): String = """
        try {
          var origGetImageData = CanvasRenderingContext2D.prototype.getImageData;
          var origToDataURL = HTMLCanvasElement.prototype.toDataURL;
          var origToBlob = HTMLCanvasElement.prototype.toBlob;
          var seed = ${num(noise)};
          var rnd = function (i) {
            var x = Math.sin(seed + i * 12.9898) * 43758.5453;
            return x - Math.floor(x);
          };
          CanvasRenderingContext2D.prototype.getImageData = function () {
            var d = origGetImageData.apply(this, arguments);
            for (var i = 0; i < d.data.length; i += 4) {
              d.data[i] = (d.data[i] + Math.round(rnd(i) * 2)) & 0xFF;
            }
            return d;
          };
          HTMLCanvasElement.prototype.toDataURL = function () {
            try {
              var ctx = this.getContext('2d');
              if (ctx && this.width && this.height) {
                var d = origGetImageData.call(ctx, 0, 0, this.width, this.height);
                for (var i = 0; i < d.data.length; i += 4) {
                  d.data[i] = (d.data[i] + Math.round(rnd(i) * 2)) & 0xFF;
                }
                ctx.putImageData(d, 0, 0);
              }
            } catch (e) {}
            return origToDataURL.apply(this, arguments);
          };
        } catch (e) {}
    """.trimIndent()

    private fun audioBlock(noise: Double): String = """
        try {
          var Ctx = window.AnalyserNode && AnalyserNode.prototype;
          var origGetFloatFrequencyData = Ctx && Ctx.getFloatFrequencyData;
          if (origGetFloatFrequencyData) {
            AnalyserNode.prototype.getFloatFrequencyData = function (arr) {
              origGetFloatFrequencyData.call(this, arr);
              for (var i = 0; i < arr.length; i++) arr[i] += ${num(noise)};
            };
          }
          var origCopyFromChannel = AudioBuffer.prototype.copyFromChannel;
          AudioBuffer.prototype.copyFromChannel = function (dest) {
            origCopyFromChannel.apply(this, arguments);
            for (var i = 0; i < dest.length; i++) dest[i] += ${num(noise)};
          };
        } catch (e) {}
    """.trimIndent()

    private fun uaDataBlock(p: FingerprintProfile): String {
        // Built from parts rather than one interpolated template: nesting a raw
        // string inside another raw string is what makes this unreadable, and
        // the brands default is long enough to deserve its own line.
        val brandsJs = p.uaBrands ?: """
            [
              { brand: 'Not_A Brand', version: '24' },
              { brand: 'Chromium', version: major },
              { brand: 'Google Chrome', version: major }
            ]
        """.trimIndent()
        val mobileJs = (p.uaMobile ?: true).toString()
        val platformJs = str(p.uaPlatform ?: "Android")
        return """
        try {
          var ua = navigator.userAgent;
          var major = (ua.match(/Chrome\/(\d+)/) || [])[1] || '131';
          var brands = $brandsJs;
          var mobile = $mobileJs;
          var platform = $platformJs;
          var full = ua.match(/Chrome\/([\d.]+)/);
          var fullVersion = full ? full[1] : major + '.0.0.0';
          var fullList = brands.map(function (b) {
            return { brand: b.brand, version: b.version.indexOf('.') >= 0 ? b.version : b.version + '.0.0.0' };
          });
          var hev = {
            brands: brands, mobile: mobile, platform: platform,
            architecture: mobile ? 'arm' : 'x86',
            bitness: mobile ? '' : '64',
            model: '', platformVersion: mobile ? '13.0.0' : '19.0.0',
            uaFullVersion: fullVersion, fullVersionList: fullList, wow64: false
          };
          var uaData = {
            brands: brands, mobile: mobile, platform: platform,
            getHighEntropyValues: function (hints) {
              var out = { brands: brands, mobile: mobile, platform: platform };
              (hints || []).forEach(function (h) { if (h in hev) out[h] = hev[h]; });
              return Promise.resolve(out);
            },
            toJSON: function () { return { brands: brands, mobile: mobile, platform: platform }; }
          };
          defValue(Navigator.prototype, 'userAgentData', uaData);
        } catch (e) {}
        """.trimIndent()
    }

    private fun timezoneBlock(tz: String): String = """
        try {
          var TZ = ${str(tz)};
          var origResolved = Intl.DateTimeFormat.prototype.resolvedOptions;
          Intl.DateTimeFormat.prototype.resolvedOptions = function () {
            var o = origResolved.call(this);
            o.timeZone = TZ;
            return o;
          };
          var OrigDTF = Intl.DateTimeFormat;
          var patched = function (locales, opts) {
            opts = opts || {};
            if (!opts.timeZone) opts.timeZone = TZ;
            return new OrigDTF(locales, opts);
          };
          patched.prototype = OrigDTF.prototype;
          patched.supportedLocalesOf = OrigDTF.supportedLocalesOf;
          Intl.DateTimeFormat = patched;
          var origOffset = Date.prototype.getTimezoneOffset;
          var zoneOffset = (function () {
            try {
              var d = new Date();
              var utc = new Date(d.toLocaleString('en-US', { timeZone: 'UTC' }));
              var loc = new Date(d.toLocaleString('en-US', { timeZone: TZ }));
              return Math.round((utc - loc) / 60000);
            } catch (e) { return origOffset.call(new Date()); }
          })();
          Date.prototype.getTimezoneOffset = function () { return zoneOffset; };
        } catch (e) {}
    """.trimIndent()

    private fun connectionBlock(conn: Map<String, Any>): String {
        val fields = conn.entries.joinToString(",\n") { (k, v) ->
            "$k: ${jsonValue(v)}"
        }
        return """
        try {
          var conn = { $fields };
          conn.addEventListener = function () {};
          conn.removeEventListener = function () {};
          defValue(Navigator.prototype, 'connection', conn);
        } catch (e) {}
        """.trimIndent()
    }

    private fun batteryBlock(b: Map<String, Any>): String {
        val fields = b.entries.joinToString(",\n") { (k, v) -> "$k: ${jsonValue(v)}" }
        return """
        try {
          var battery = { $fields };
          battery.addEventListener = function () {};
          battery.removeEventListener = function () {};
          defValue(Navigator.prototype, 'getBattery', function () { return Promise.resolve(battery); });
        } catch (e) {}
        """.trimIndent()
    }

    private fun chromeBlock(): String = """
        try {
          if (!window.chrome) {
            window.chrome = {
              app: { isInstalled: false, InstallState: { DISABLED: 'disabled', INSTALLED: 'installed', NOT_INSTALLED: 'not_installed' }, RunningState: { CANNOT_RUN: 'cannot_run', READY_TO_RUN: 'ready_to_run', RUNNING: 'running' } },
              runtime: {
                OnInstalledReason: { CHROME_UPDATE: 'chrome_update', INSTALL: 'install', SHARED_MODULE_UPDATE: 'shared_module_update', UPDATE: 'update' },
                OnRestartRequiredReason: { APP_UPDATE: 'app_update', OS_UPDATE: 'os_update', PERIODIC: 'periodic' },
                PlatformArch: { ARM: 'arm', ARM64: 'arm64', MIPS: 'mips', MIPS64: 'mips64', X86_32: 'x86-32', X86_64: 'x86-64' },
                PlatformOs: { ANDROID: 'android', CROS: 'cros', LINUX: 'linux', MAC: 'mac', OPENBSD: 'openbsd', WIN: 'win' },
                RequestUpdateCheckStatus: { NO_UPDATE: 'no_update', THROTTLED: 'throttled', UPDATE_AVAILABLE: 'update_available' },
                connect: function () {}, sendMessage: function () {}
              },
              loadTimes: function () {
                return { requestTime: 0, startLoadTime: 0, commitLoadTime: 0, finishLoadTime: 0, firstPaintTime: 0, firstPaintAfterLoadTime: 0, navigationType: 'Other', wasFetchedViaSpdy: false, wasNpnNegotiated: false, npnNegotiatedProtocol: 'unknown', wasAlternateProtocolAvailable: false, connectionInfo: 'unknown' };
              },
              csi: function () {
                return { onloadT: 0, startE: 0, pageT: 0, tran: 15 };
              }
            };
          }
        } catch (e) {}
    """.trimIndent()

    // ---- JSON helpers -------------------------------------------------------

    private fun jsonValue(v: Any?): String = when (v) {
        null -> "null"
        is Boolean -> v.toString()
        is Int -> v.toString()
        is Long -> v.toString()
        is Double -> num(v)
        is Float -> num(v.toDouble())
        is String -> str(v)
        is List<*> -> v.joinToString(",", "[", "]") { jsonValue(it) }
        is Map<*, *> -> v.entries.joinToString(",", "{", "}") {
            "${it.key}:${jsonValue(it.value)}"
        }
        else -> str(v.toString())
    }

    private fun str(s: String): String = buildString {
        append('"')
        for (c in s) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                ' ' -> append("\\u2028")
                ' ' -> append("\\u2029")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
        }
        append('"')
    }

    private fun strArray(items: List<String>): String =
        items.joinToString(",", "[", "]") { str(it) }

    private fun num(d: Double): String =
        if (d == d.toLong().toDouble()) d.toLong().toString() else d.toString()
}

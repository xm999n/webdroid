# WebDroid

A WebView-based browser automation app controllable from Termux via HTTP API. Features a floating bubble interface for overlay browsing.

## Features

- **Floating Bubble UI** - Draggable overlay window with resize support
- **HTTP API** - Control browser from Termux on localhost:8765
- **Desktop Mode** - Desktop user agent for full-featured web apps
- **JavaScript Execution** - Run scripts and get results
- **Screenshot Capture** - Capture page as PNG
- **Password Manager Support** - Works with Bitwarden via auth dialog

## Quick Start

### 1. Build

The APK is built by GitHub Actions — no local Android SDK needed.

Push to `main`, open a PR, or run the workflow manually from the Actions tab.
The debug and release APKs are attached to the run as `webdroid-apk`.

Tag a commit with `v*` to attach the APKs to a GitHub release:

```bash
git tag v1.0.0 && git push origin v1.0.0
```

### 2. Install

```bash
adb install -r app-debug.apk
```

### 3. Grant the overlay permission

The browser is a floating window, which needs "display over other apps". The app
prompts for it on first launch; without it the overlay service cannot add any
view and stops itself rather than crashing.

```bash
adb shell am start -a android.settings.action.MANAGE_OVERLAY_PERMISSION
```

### 4. Launch

```bash
adb shell am start -n io.github.takafu.webdroid/.BrowserActivity
```

### 5. Control from Termux

```bash
source ~/webdroid/client/browser.sh

browser_goto "https://example.com"
browser_title
browser_screenshot screenshot.png
browser_eval "document.querySelectorAll('a').length"
```

## API Endpoints

HTTP server runs on `localhost:8765`.

| Method | Endpoint | Description |
|--------|----------|-------------|
| GET | `/ping` | Health check |
| GET | `/url` | Get current URL |
| GET | `/title` | Get page title |
| GET | `/html` | Get page HTML |
| GET | `/screenshot` | Get screenshot (Base64) |
| POST | `/navigate` | Navigate to URL |
| POST | `/back` | Go back |
| POST | `/forward` | Go forward |
| POST | `/refresh` | Reload page |
| POST | `/execute` | Run JavaScript |
| POST | `/eval` | Run JavaScript and return result |
| GET | `/fingerprint` | Show the active fingerprint |
| POST | `/fingerprint` | Set the fingerprint (JSON body) |
| POST | `/fingerprint/validate` | Check a profile for contradictions |
| POST | `/fingerprint/apply` | Reload so injection takes effect |
| POST | `/fingerprint/reset` | Clear the fingerprint |
| GET | `/fingerprint/probe` | Read back what the page reports |

## Fingerprint injection

This is an Android WebView. Its real identity is fixed at the engine level:
`navigator.platform` reports `Linux armv8l`, the UA string carries a `wv` token,
`window.chrome` is absent, and WebGL returns the device GPU. Any check that
cross-references two of those surfaces sees the mismatch.

Posting a profile overrides them all from the caller's side, so every surface
agrees with the UA that actually goes on the wire:

```bash
source ~/webdroid/client/browser.sh

browser_fingerprint_android          # coherent Android profile
browser_fingerprint_apply            # reload so it takes effect
browser_fingerprint_probe            # verify what the page now reports
```

Or post a custom profile:

```bash
curl -X POST http://localhost:8765/fingerprint \
  -H "Content-Type: application/json" \
  -d '{
    "userAgent": "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36",
    "platform": "Linux armv8l",
    "maxTouchPoints": 5,
    "screenWidth": 412,
    "screenHeight": 915,
    "webglVendor": "Google Inc. (ARM)",
    "webglRenderer": "ANGLE (ARM, Mali-G715, OpenGL ES 3.2)",
    "timezone": "America/New_York",
    "webdriver": false,
    "chromeObject": true,
    "uaMobile": true,
    "uaPlatform": "Android"
  }'
```

### Supported fields

| Field | Notes |
|---|---|
| `userAgent` | Also sets the WebView UA string, so token and headers agree |
| `platform` | Must be `Linux armv8l` on this engine |
| `vendor`, `appVersion`, `language`, `languages` | |
| `hardwareConcurrency`, `deviceMemory`, `maxTouchPoints` | |
| `screenWidth`, `screenHeight`, `availWidth`, `availHeight`, `colorDepth`, `devicePixelRatio` | |
| `webglVendor`, `webglRenderer` | Patches `getParameter` and `getExtension` together |
| `timezone` | Patches `Intl.DateTimeFormat` and `getTimezoneOffset` |
| `webdriver`, `chromeObject` | |
| `plugins`, `mimeTypes`, `pdfViewerEnabled` | Leave empty on Android |
| `canvasNoise`, `audioNoise` | Stable per-profile perturbation |
| `uaBrands`, `uaMobile`, `uaPlatform` | Drives `userAgentData` |
| `notifPermission`, `connection`, `battery` | |

### Consistency is enforced

Self-contradictory profiles are **rejected**, not applied. A desktop plugin list
on an Android UA, `platform: Win32`, a GeForce renderer, a landscape screen, or
`maxTouchPoints: 0` are all pairs of values that cannot both be true of one
browser — and they are exactly what a spoof check compares.

```bash
curl -X POST http://localhost:8765/fingerprint/validate \
  -H "Content-Type: application/json" \
  -d '{"userAgent":"...Android...","platform":"Win32"}'
# {"success":true,"consistent":false,"inconsistencies":["platform \"Win32\" contradicts Android ..."]}
```

A profile describing another OS cannot be made whole: WebGL, fonts, canvas and
the Android system WebView build all still say Android regardless of what the
getters return. That is why the API refuses it instead of pretending.

### How the overrides are installed

Each value is replaced on the **prototype** where the real one lives, keeping the
original descriptor's `enumerable` and `configurable`, and proxying
`Function.prototype.toString` so a hooked getter does not read as native code.
That defeats the `getOwnPropertyDescriptor` cross-validation that catches naive
`defineProperty` lies.

The script is injected on `onPageStarted`, before parsing begins, and is
idempotent (`window.__wdFpInstalled`).


### Examples

```bash
# Navigate
curl -X POST http://localhost:8765/navigate \
  -H "Content-Type: application/json" \
  -d '{"url":"https://example.com"}'

# Get title
curl http://localhost:8765/title

# Execute JavaScript
curl -X POST http://localhost:8765/eval \
  -H "Content-Type: application/json" \
  -d '{"script":"document.title"}'
```

## Client Library

```bash
source ~/webdroid/client/browser.sh

browser_goto <url>          # Navigate to URL
browser_back                # Go back
browser_forward             # Go forward
browser_refresh             # Reload
browser_url                 # Get URL
browser_title               # Get title
browser_html                # Get HTML
browser_execute <script>    # Run JavaScript
browser_eval <script>       # Run JavaScript and return result
browser_screenshot [file]   # Take screenshot
browser_ping                # Health check
```

## Architecture

```
Termux (curl/browser.sh)
    |
    | HTTP (localhost:8765)
    v
AutomationService (NanoHTTPD)
    |
    v
FloatingBubbleService
    |
    v
WebView (floating overlay)
```

## Requirements

- Android 8.0+ (for overlay permissions)
- Termux with ADB access
- Display over other apps permission

## Tech Stack

- Kotlin
- Gradle 9.2.0
- NanoHTTPD 2.3.1
- Gson 2.10.1
- AndroidX WebKit

## License

MIT License

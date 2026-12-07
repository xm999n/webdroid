# API Reference

## Base URL

`http://localhost:8765`

## Response Format

### Success
```json
{
  "success": true,
  "message": "Description",
  "key": "value"
}
```

### Error
```json
{
  "success": false,
  "error": "Error message"
}
```

---

## Navigation

### POST /navigate

Navigate to a URL.

```bash
curl -X POST http://localhost:8765/navigate \
  -H "Content-Type: application/json" \
  -d '{"url":"https://example.com"}'
```

### POST /back

Go back in history.

### POST /forward

Go forward in history.

### POST /refresh

Reload the page.

---

## Information

### GET /url

Get current URL.

```bash
curl http://localhost:8765/url
# {"success":true,"url":"https://example.com/"}
```

### GET /title

Get page title.

### GET /html

Get full page HTML (JSON escaped).

### GET /screenshot

Get screenshot as Base64 PNG.

```bash
curl -s http://localhost:8765/screenshot | jq -r '.screenshot' | base64 -d > screenshot.png
```

---

## JavaScript

### POST /execute

Run JavaScript without return value (fast).

```bash
curl -X POST http://localhost:8765/execute \
  -H "Content-Type: application/json" \
  -d '{"script":"console.log(\"Hello\")"}'
```

### POST /eval

Run JavaScript and get result (5s timeout).

```bash
curl -X POST http://localhost:8765/eval \
  -H "Content-Type: application/json" \
  -d '{"script":"document.title"}'
```

---

## Utility

### GET /ping

Health check.

```bash
curl http://localhost:8765/ping
# {"success":true,"message":"pong","status":"ok"}
```

---

## Fingerprint

This is an Android WebView, and its real identity is fixed at the engine level:
`navigator.platform` reports `Linux armv8l`, the UA carries a `wv` token,
`window.chrome` is absent, and WebGL returns the device GPU. These endpoints
override that surface so every value agrees with the UA that actually goes on the
wire.

### POST /fingerprint

Set the profile. Accepts either the object directly or wrapped in
`{"fingerprint": {...}}`.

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

A `userAgent` in the profile also sets the WebView UA string, so the token and
the request headers cannot disagree.

Setting a profile does **not** reload the page — call `/fingerprint/apply` for
that, so a mid-flow change does not discard page state.

**Rejected profiles.** A self-contradictory profile returns 400 with the list of
problems instead of being applied:

```json
{
  "success": false,
  "error": "Fingerprint is self-contradictory",
  "inconsistencies": ["platform \"Win32\" contradicts Android (expected Linux armv8l)"]
}
```

### POST /fingerprint/validate

Check a profile without applying it.

```bash
curl -X POST http://localhost:8765/fingerprint/validate \
  -H "Content-Type: application/json" \
  -d '{"userAgent":"...Android...","platform":"Win32","plugins":["PDF Viewer"]}'
# {"success":true,"consistent":false,"inconsistencies":[
#   "platform \"Win32\" contradicts Android (expected Linux armv8l)",
#   "userAgent claims Android but plugins has 1 entries (Android Chrome reports none)"]}
```

### POST /fingerprint/apply

Reload so the injected script runs against a fresh document.

### POST /fingerprint/reset

Clear the profile and stop injecting.

### GET /fingerprint

Show the active profile, or `{"active": false}` when none is set.

### GET /fingerprint/probe

Read back what the page actually reports, to verify the overrides landed.

```bash
curl -s http://localhost:8765/fingerprint/probe | jq '.probe'
```

```json
{
  "userAgent": "Mozilla/5.0 (Linux; Android 14; Pixel 8) ...",
  "platform": "Linux armv8l",
  "maxTouchPoints": 5,
  "webdriver": false,
  "hasChrome": true,
  "screen": [412, 915, 412, 915, 24],
  "timezone": "America/New_York",
  "webglVendor": "Google Inc. (ARM)",
  "webglRenderer": "ANGLE (ARM, Mali-G715, OpenGL ES 3.2)",
  "uaDataPlatform": "Android",
  "canvasLen": 240326
}
```

### Supported fields

| Field | Type | Notes |
|---|---|---|
| `userAgent` | string | Also sets the WebView UA string |
| `platform` | string | `Linux armv8l` on this engine |
| `vendor` | string | |
| `appVersion` | string | |
| `language` | string | |
| `languages` | string[] | |
| `hardwareConcurrency` | int | |
| `deviceMemory` | number | |
| `maxTouchPoints` | int | |
| `screenWidth` | int | |
| `screenHeight` | int | |
| `availWidth` | int | |
| `availHeight` | int | |
| `colorDepth` | int | Also sets `pixelDepth` |
| `devicePixelRatio` | number | |
| `webglVendor` | string | Patches `getParameter` and `getExtension` together |
| `webglRenderer` | string | |
| `timezone` | string | Patches `Intl.DateTimeFormat` and `getTimezoneOffset` |
| `webdriver` | bool | |
| `chromeObject` | bool | Installs `window.chrome` |
| `plugins` | string[] | Empty on Android |
| `mimeTypes` | string[] | Empty on Android |
| `pdfViewerEnabled` | bool | False on Android |
| `canvasNoise` | number | Stable per-profile perturbation |
| `audioNoise` | number | |
| `uaBrands` | string | JS array literal for `userAgentData.brands` |
| `uaMobile` | bool | |
| `uaPlatform` | string | |
| `notifPermission` | string | |
| `connection` | object | |
| `battery` | object | |

---

## Client Library

```bash
source ~/webdroid/client/browser.sh

browser_goto <url>          # Navigate
browser_back                # Go back
browser_forward             # Go forward
browser_refresh             # Reload
browser_url                 # Get URL
browser_title               # Get title
browser_html                # Get HTML
browser_execute <script>    # Run JS (no return)
browser_eval <script>       # Run JS (with return)
browser_screenshot [file]   # Take screenshot
browser_ping                # Health check

browser_fingerprint <file>        # Set from JSON file ("-" = stdin)
browser_fingerprint_json <json>   # Set from inline JSON
browser_fingerprint_get           # Show the active profile
browser_fingerprint_apply         # Reload so it takes effect
browser_fingerprint_reset         # Clear it
browser_fingerprint_probe         # Read back what the page reports
browser_fingerprint_android [ua]  # Coherent Android profile
```

---

## Error Handling

| Error | Cause | Solution |
|-------|-------|----------|
| `Timeout` | Operation took too long | Wait longer, retry |
| `Missing parameter` | Required param missing | Check request JSON |
| `Not found` | Invalid endpoint | Check URL |

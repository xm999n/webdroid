#!/data/data/com.termux/files/usr/bin/bash

# Browser Automation Client Library
# Helper functions to control Android Browser from Termux

BASE_URL="http://localhost:8765"

# Navigate to URL
browser_goto() {
    local url="$1"
    curl -s -X POST "$BASE_URL/navigate" \
        -H "Content-Type: application/json" \
        -d "{\"url\":\"$url\"}" | jq -r '.message'
}

# Execute JavaScript (no return value)
browser_execute() {
    local script="$1"
    curl -s -X POST "$BASE_URL/execute" \
        -H "Content-Type: application/json" \
        -d "{\"script\":$(echo "$script" | jq -R .)}" | jq -r '.message'
}

# Execute JavaScript (with return value)
browser_eval() {
    local script="$1"
    curl -s -X POST "$BASE_URL/eval" \
        -H "Content-Type: application/json" \
        -d "{\"script\":$(echo "$script" | jq -R .)}" | jq -r '.result'
}

# Get current URL
browser_url() {
    curl -s "$BASE_URL/url" | jq -r '.url'
}

# Get page title
browser_title() {
    curl -s "$BASE_URL/title" | jq -r '.title'
}

# Get full HTML
browser_html() {
    curl -s "$BASE_URL/html" | jq -r '.html'
}

# Take screenshot (Base64)
browser_screenshot() {
    local output="${1:-screenshot.png}"
    local response
    response=$(curl -s "$BASE_URL/screenshot")
    local screenshot
    screenshot=$(echo "$response" | jq -r '.screenshot // empty')
    if [ -z "$screenshot" ] || [ "$screenshot" = "null" ]; then
        echo "Screenshot failed: $(echo "$response" | jq -r '.error // "unknown error"')" >&2
        return 1
    fi
    echo "$screenshot" | base64 -d > "$output"
    local size
    size=$(wc -c < "$output")
    if [ "$size" -lt 100 ]; then
        echo "Screenshot failed: file too small (${size} bytes), WebView may not be ready" >&2
        rm -f "$output"
        return 1
    fi
    echo "Screenshot saved to $output"
}

# Go back
browser_back() {
    curl -s -X POST "$BASE_URL/back" | jq -r '.message'
}

# Go forward
browser_forward() {
    curl -s -X POST "$BASE_URL/forward" | jq -r '.message'
}

# Reload page
browser_refresh() {
    curl -s -X POST "$BASE_URL/refresh" | jq -r '.message'
}

# Check server connection
browser_ping() {
    curl -s "$BASE_URL/ping" | jq -r '.status'
}

# Start floating bubble
browser_bubble_start() {
    curl -s -X POST "$BASE_URL/bubble/start" | jq -r '.message'
}

# Stop floating bubble
browser_bubble_stop() {
    curl -s -X POST "$BASE_URL/bubble/stop" | jq -r '.message'
}

# Get current UA mode
browser_ua() {
    curl -s "$BASE_URL/ua" | jq -r '"Mode: \(.mode)\nUA: \(.userAgent)"'
}

# Set UA to the engine's own Android WebView UA
browser_ua_default() {
    curl -s -X POST "$BASE_URL/ua/default" | jq -r '.message'
}

# Set UA to google-login (Android Chrome + WebView bypass)
# Use this before navigating to accounts.google.com
browser_ua_google() {
    curl -s -X POST "$BASE_URL/ua/google-login" | jq -r '.message'
}

# Set custom UA
browser_ua_custom() {
    local ua="$1"
    curl -s -X POST "$BASE_URL/ua/custom" \
        -H "Content-Type: application/json" \
        -d "{\"ua\":\"$ua\"}" | jq -r '.message'
}

# ---------------------------------------------------------------------------
# Fingerprint injection
#
# The WebView's real identity is fixed: platform reports Linux armv8l, the UA
# carries a "wv" token, window.chrome is absent, and WebGL returns the device
# GPU. Posting a profile here overrides all of it from the caller's side, so
# every surface agrees with the UA that actually goes on the wire.
# ---------------------------------------------------------------------------

# Set the fingerprint from a JSON file (or "-" for stdin).
browser_fingerprint() {
    local file="${1:--}"
    curl -s -X POST "$BASE_URL/fingerprint" \
        -H "Content-Type: application/json" \
        --data-binary "@$file"
}

# Set the fingerprint from an inline JSON string.
browser_fingerprint_json() {
    local json="$1"
    curl -s -X POST "$BASE_URL/fingerprint" \
        -H "Content-Type: application/json" \
        -d "$json"
}

# Show the active fingerprint.
browser_fingerprint_get() {
    curl -s "$BASE_URL/fingerprint" | jq '.'
}

# Reload so the injected script runs against a fresh document.
browser_fingerprint_apply() {
    curl -s -X POST "$BASE_URL/fingerprint/apply" | jq -r '.message'
}

# Clear the fingerprint.
browser_fingerprint_reset() {
    curl -s -X POST "$BASE_URL/fingerprint/reset" | jq -r '.message'
}

# Read back what the page reports, to verify the overrides landed.
browser_fingerprint_probe() {
    curl -s "$BASE_URL/fingerprint/probe" | jq '.probe'
}

# ---------------------------------------------------------------------------
# HTTP API port
#
# The default is 8765, but the server walks forward if that is taken. This
# prints where it actually landed, which is the only reliable way to find it.
# ---------------------------------------------------------------------------

browser_port() {
    curl -s "$BASE_URL/port" | jq '"port: \(.port)  (requested \(.requestedPort))"'
}

# Move the API to a specific port. Prints the port it ended up on, which may
# differ from the request when it is unavailable.
browser_port_set() {
    local port="$1"
    curl -s -X POST "$BASE_URL/port" \
        -H "Content-Type: application/json" \
        -d "{\"port\":$port}" | jq -r '"port: \(.port)  \(.message // .error)"'
}

# ---------------------------------------------------------------------------
# Proxy
#
# One-shot: the rules apply to every WebView request until cleared or the
# process restarts. Nothing is persisted, so a proxy cannot outlive the run
# that asked for it.
# ---------------------------------------------------------------------------

browser_proxy() {
    curl -s "$BASE_URL/proxy" | jq '.'
}

# Set a proxy, e.g. 127.0.0.1:2080 or socks5://127.0.0.1:1080
browser_proxy_set() {
    local spec="$1"
    curl -s -X POST "$BASE_URL/proxy" \
        -H "Content-Type: application/json" \
        -d "{\"proxy\":$(printf '%s' "$spec" | jq -R .)}" \
        | jq -r '.message // .error'
}

# Go direct again.
browser_proxy_clear() {
    curl -s -X POST "$BASE_URL/proxy/clear" | jq -r '.message // .error'
}

# A coherent Android Chrome profile.
#
# Everything is tied to one device so no two surfaces contradict each other.
#
# Deliberately absent: plugins, mimeTypes, pdfViewerEnabled. Chrome on Android
# reports an EMPTY plugin list -- the PDF Viewer entries are desktop-only. The
# WebView already reports the correct Android values, so overriding them with a
# desktop list is what would make the profile fail a cross-check.
#
# The renderer is Adreno or Mali because that is what an Android device has; a
# GeForce or Radeon string here would be the exact pair a spoof check compares
# against the UA.
browser_fingerprint_android() {
    local ua="${1:-Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36}"
    browser_fingerprint_json "$(jq -nc --arg ua "$ua" '{
      userAgent: $ua,
      platform: "Linux armv8l",
      vendor: "Google Inc.",
      language: "en-US",
      languages: ["en-US", "en"],
      hardwareConcurrency: 8,
      deviceMemory: 8,
      maxTouchPoints: 5,
      screenWidth: 412,
      screenHeight: 915,
      availWidth: 412,
      availHeight: 915,
      colorDepth: 24,
      devicePixelRatio: 2.625,
      webglVendor: "Google Inc. (ARM)",
      webglRenderer: "ANGLE (ARM, Mali-G715, OpenGL ES 3.2)",
      timezone: "America/New_York",
      webdriver: false,
      chromeObject: true,
      canvasNoise: 0.37,
      audioNoise: 0.0001,
      uaMobile: true,
      uaPlatform: "Android",
      notifPermission: "default"
    }')"
}

# Show help
browser_help() {
    cat << 'EOF'
Browser Automation Client - Usage

Navigation:
  browser_goto <url>          Navigate to URL
  browser_back                Go back
  browser_forward             Go forward
  browser_refresh             Reload page

Information:
  browser_url                 Get current URL
  browser_title               Get page title
  browser_html                Get full HTML

JavaScript:
  browser_execute <script>    Execute script (no return)
  browser_eval <script>       Execute script and get result

UserAgent:
  browser_ua                  Show current UA mode
  browser_ua_default          Set to the engine's own Android UA (default)
  browser_ua_google           Set to google-login mode (for Google login)
  browser_ua_custom <ua>      Set custom UA string

Fingerprint:
  browser_fingerprint <file>  Set from JSON file ("-" for stdin)
  browser_fingerprint_json <json>  Set from inline JSON
  browser_fingerprint_get     Show the active fingerprint
  browser_fingerprint_apply   Reload so injection takes effect
  browser_fingerprint_reset   Clear the fingerprint
  browser_fingerprint_probe   Read back what the page reports
  browser_fingerprint_android [ua]  Coherent Android profile

Other:
  browser_screenshot [file]   Save screenshot (default: screenshot.png)
  browser_ping                Check server connection
  browser_bubble_start        Show floating bubble (overlay with Termux)
  browser_bubble_stop         Close floating bubble
  browser_help                Show this help

Examples:
  browser_goto "https://example.com"
  browser_title
  browser_eval "document.querySelector('h1').textContent"
  browser_screenshot my-screenshot.png

  # Fingerprint
  browser_fingerprint_android
  browser_fingerprint_apply
  browser_fingerprint_probe

  # Google login flow
  browser_ua_google
  browser_goto "https://accounts.google.com"
  # ... complete login ...
  browser_ua_default
EOF
}

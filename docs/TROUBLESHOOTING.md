# Troubleshooting

## Runtime Errors

### The app installs but nothing happens

**Cause:** the overlay permission was never granted.

Every view is added with `TYPE_APPLICATION_OVERLAY`, which throws
`BadTokenException` without "display over other apps". The service checks the
grant on start, opens the settings screen, and stops itself — so there is no
crash, but also no browser.

**Fix:** grant it, then relaunch.

```bash
adb shell am start -a android.settings.action.MANAGE_OVERLAY_PERMISSION
# or: Settings → Apps → Browser Automation → Display over other apps
```

Verify:

```bash
adb shell appops get io.github.takafu.webdroid SYSTEM_ALERT_WINDOW
```

### `ForegroundServiceDidNotStartInTimeException`

**Cause:** a service started with `startForegroundService()` did not post its
notification within five seconds.

Both services now post theirs in `onCreate()`, and the manifest declares
`foregroundServiceType` for each. If this reappears, check that the manifest
entry still carries `android:foregroundServiceType="specialUse"` — the platform
rejects `startForeground()` from a service that does not declare one.

### `IllegalStateException: Not allowed to start service`

**Cause:** `startService()` was used from a background context on Android 8+.

`BrowserActivity` now uses `startForegroundService()`.

---

## Fingerprint

### `Fingerprint is self-contradictory`

The profile was rejected, not applied. The response lists the exact pairs that
cannot both be true:

```json
{"success":false,"error":"Fingerprint is self-contradictory",
 "inconsistencies":["platform \"Win32\" contradicts Android (expected Linux armv8l)"]}
```

This is intentional. A desktop plugin list on an Android UA, a GeForce renderer,
a landscape screen or `maxTouchPoints: 0` are what a spoof check compares — the
request would be wasted. Check a profile without applying it:

```bash
curl -X POST http://localhost:8765/fingerprint/validate \
  -H "Content-Type: application/json" -d @profile.json
```

### The profile is set but the page still reports the old values

Setting a profile does not reload. Call apply:

```bash
curl -X POST http://localhost:8765/fingerprint/apply
curl -s http://localhost:8765/fingerprint/probe | jq '.probe'
```

If `probe` still shows engine values, the page was loaded before injection —
reload it. The script runs on `onPageStarted`, so a document already in flight
when the profile was set will not have it.

---

## Build Errors

### AAPT2 Daemon Error

```
AAPT2 aapt2-8.7.3-12006047-linux Daemon: Unexpected error
```

**Fix (Termux only):** add to `gradle.properties`:
```properties
android.aapt2FromMavenOverride=/data/data/com.termux/files/usr/bin/aapt2
```

The CI workflow strips this line, because that path does not exist on a runner
and the Android plugin resolves aapt2 from the SDK instead.

---

## ADB Issues

### Protocol Fault Error

```
error: protocol fault (couldn't read status message): Success
```

**Cause:** Termux adb ARM64 bug.

**Fix:** Use PC for initial setup:
```bash
# On PC with USB connected
adb tcpip 5555
# Disconnect USB
# On Termux
adb connect 192.168.x.x:5555
```

### No Devices Found

```bash
adb kill-server
adb start-server
adb connect 192.168.x.x:5555
```

---

## HTTP Server Issues

### Can't Connect (port 8765)

```bash
# Check if app is running
adb shell pidof io.github.takafu.webdroid

# Start app if not running
adb shell am start -n io.github.takafu.webdroid/.BrowserActivity
sleep 3
curl http://localhost:8765/ping
```

### Empty Reply

Server crashed. Check logs and restart:
```bash
adb logcat -d -s AndroidRuntime:E
adb shell am force-stop io.github.takafu.webdroid
adb shell am start -n io.github.takafu.webdroid/.BrowserActivity
```

---

## Page Loading Issues

### Page is Blank

1. Wait longer (`sleep 5`)
2. Reload: `browser_refresh`
3. Check logs: `adb logcat -s chromium:E`

### JavaScript Returns Empty

Page not fully loaded. Wait and retry:
```bash
browser_goto "https://example.com"
sleep 5
browser_eval "document.title"
```

---

## Termux Issues

### Session Killed in Background

Run these commands:
```bash
adb shell "settings put global settings_enable_monitor_phantom_procs false"
adb shell cmd appops set com.termux RUN_IN_BACKGROUND allow
adb shell cmd deviceidle whitelist +com.termux
```

---

## Reset Everything

```bash
adb uninstall io.github.takafu.webdroid
rm -rf ~/.gradle/caches/
cd ~/webdroid
gradle clean
gradle assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

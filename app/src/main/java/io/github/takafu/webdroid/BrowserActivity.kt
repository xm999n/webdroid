package io.github.takafu.webdroid

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.webkit.WebView

class BrowserActivity : Activity() {

    companion object {
        @SuppressLint("StaticFieldLeak")
        var instance: BrowserActivity? = null

        var webView: WebView? = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        instance = this

        // Both services post a foreground notification, so they must be started
        // with startForegroundService() on O+. Using startService() here throws
        // IllegalStateException once this activity finishes, which is immediate.
        val automation = Intent(this, AutomationService::class.java)
        val bubble = Intent(this, FloatingBubbleService::class.java)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            startForegroundService(automation)
            startForegroundService(bubble)
        } else {
            startService(automation)
            startService(bubble)
        }
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
    }
}

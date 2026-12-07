package io.github.takafu.webdroid

import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.File

/**
 * Wipes everything the app has stored, without killing the process.
 *
 * The naive approach — deleting `app_webview` — cannot work: the default
 * profile is a process-wide singleton and Chromium holds its cookies, Local
 * Storage and renderer caches in memory, so removing the directory only changes
 * the disk. The open handles also make the delete fail outright, and forcing it
 * through a shell leaves the running engine pointing at an orphaned inode,
 * which surfaces later as SQLite errors.
 *
 * The supported way is a new profile. A profile owns its own cookie jar, storage
 * and cache; creating one and deleting the old one replaces all of that state at
 * once, in-process, with no directory surgery.
 *
 * The default profile (`"Default"`) cannot be deleted, so the app always runs in
 * a named profile and that name is what gets rolled.
 */
object FullReset {

    private const val TAG = "FullReset"

    /** Names are reused, so the counter only has to avoid the current one. */
    private var seq = 0

    @Volatile
    private var currentProfile: String? = null

    fun isSupported(): Boolean =
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    fun currentProfileName(): String? = currentProfile

    data class Report(
        val cleared: List<String>,
        val failed: List<String>,
        val profile: String?,
        val supported: Boolean,
    )

    /**
     * Roll the WebView onto a fresh profile.
     *
     * Must run on the main thread: it destroys and rebuilds the WebView.
     * [rebuild] receives the new instance so the caller can wire it up the way
     * it wires the first one.
     */
    fun run(context: Context, rebuild: ((WebView) -> Unit)?): Report {
        val cleared = mutableListOf<String>()
        val failed = mutableListOf<String>()

        if (!isSupported()) {
            // Without the multi-profile API there is no in-process reset: the
            // only honest answer is to say so rather than pretend a directory
            // delete did something.
            return Report(cleared, failed + "multi-profile unsupported",
                currentProfile, false)
        }

        val store = ProfileStore.getInstance()

        // 1. Drop the live WebView first: a profile that is in use cannot be
        //    deleted, and the engine keeps writing to it until it is gone.
        try {
            BrowserActivity.webView?.let { wv ->
                (wv.parent as? android.view.ViewGroup)?.removeView(wv)
                wv.stopLoading()
                wv.loadUrl("about:blank")
                wv.clearHistory()
                wv.destroy()
            }
            BrowserActivity.webView = null
            cleared += "webview destroyed"
        } catch (e: Exception) {
            Log.w(TAG, "webview destroy failed", e)
            failed += "webview destroy"
        }

        // 2. Delete the profile the old WebView was using. That takes the
        //    cookies, Local Storage, IndexedDB, service workers and the HTTP
        //    cache with it — on disk and in the engine's own bookkeeping.
        currentProfile?.let { old ->
            try {
                store.deleteProfile(old)
                cleared += "profile:$old"
            } catch (e: Exception) {
                Log.w(TAG, "profile delete failed: $old", e)
                failed += "profile:$old"
            }
        }

        // 3. Create the replacement and attach the new WebView to it before it
        //    loads anything — setProfile only works on an empty WebView.
        val name = "p${++seq}"
        var fresh: WebView? = null
        try {
            store.getOrCreateProfile(name)
            currentProfile = name
            cleared += "profile:$name"
        } catch (e: Exception) {
            Log.e(TAG, "profile create failed: $name", e)
            failed += "profile:$name"
        }

        try {
            val wv = WebView(context)
            if (currentProfile != null) {
                WebViewCompat.setProfile(wv, currentProfile!!)
            }
            BrowserActivity.webView = wv
            fresh = wv
        } catch (e: Exception) {
            Log.e(TAG, "WebView rebuild failed", e)
            failed += "webview rebuild"
        }

        // 4. Belt and braces: the profile is new, so these are already empty,
        //    but clearing them costs nothing and covers a build where the
        //    profile was reused.
        try {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
            cleared += "cookies"
        } catch (e: Exception) {
            Log.w(TAG, "cookie clear failed", e)
        }
        try {
            WebStorage.getInstance().deleteAllData()
            cleared += "webstorage"
        } catch (e: Exception) {
            Log.w(TAG, "webstorage clear failed", e)
        }

        // 5. Cache directories are not held open by the engine the way the
        //    profile is, so removing them is safe and reclaims the space.
        val root = context.filesDir?.parentFile
        if (root != null) {
            for (name2 in listOf("cache", "app_textures")) {
                val dir = File(root, name2)
                if (!dir.exists()) continue
                if (deleteTree(dir)) cleared += name2 else failed += name2
            }
        }

        // 6. App preferences. Clear through the API rather than deleting the
        //    file: the process caches the parsed map and would rewrite it.
        try {
            val prefsDir = File(root ?: context.filesDir, "shared_prefs")
            val names = prefsDir.listFiles()
                ?.filter { it.name.endsWith(".xml") }
                ?.map { it.name.removeSuffix(".xml") }
                ?: emptyList()
            for (n in names) {
                context.getSharedPreferences(n, Context.MODE_PRIVATE)
                    .edit().clear().commit()
            }
            cleared += "shared_prefs(${names.size})"
        } catch (e: Exception) {
            Log.w(TAG, "prefs clear failed", e)
            failed += "shared_prefs"
        }

        // 7. Hand the fresh WebView back for wiring.
        try {
            if (fresh != null) rebuild?.invoke(fresh)
        } catch (e: Exception) {
            Log.w(TAG, "rebuild failed", e)
        }

        return Report(cleared, failed, currentProfile, true)
    }

    /**
     * Delete every named profile except the one in use.
     *
     * Call once at startup, before the first WebView exists: profiles persist
     * across process restarts, so a cold start would otherwise come back with
     * whatever the previous run left behind.
     */
    fun pruneProfiles(keep: String?) {
        if (!isSupported()) return
        val store = try {
            ProfileStore.getInstance()
        } catch (e: Exception) {
            return
        }
        val names = try {
            store.allProfileNames
        } catch (e: Exception) {
            return
        }
        for (name in names) {
            if (name == keep || name == "Default") continue
            try {
                store.deleteProfile(name)
                Log.i(TAG, "pruned profile: $name")
            } catch (e: Exception) {
                Log.w(TAG, "prune failed: $name", e)
            }
        }
    }

    /** Recursive delete that reports whether the tree is actually gone. */
    private fun deleteTree(file: File): Boolean {
        if (file.isDirectory) {
            file.listFiles()?.forEach { deleteTree(it) }
        }
        return try {
            file.delete() || !file.exists()
        } catch (e: Exception) {
            Log.w(TAG, "delete failed: ${file.absolutePath}", e)
            false
        }
    }
}

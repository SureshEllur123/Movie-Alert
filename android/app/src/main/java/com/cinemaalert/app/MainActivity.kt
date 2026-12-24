package com.cinemaalert.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewAssetLoader
import com.cinemaalert.app.monitoring.MonitoringSync
import com.cinemaalert.app.monitoring.NativeSettings
import com.cinemaalert.app.notifications.NotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private val scope = CoroutineScope(Dispatchers.Main)

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            Log.d(TAG, "POST_NOTIFICATIONS granted=$granted")
            notifyWebPermissionResult(granted)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Create notification channels early, before any background check.
        NotificationHelper(applicationContext)
        requestNotificationPermissionIfNeeded()

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            addJavascriptInterface(NativeBridge(), BRIDGE_NAME)
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest
                ) = assetLoader.shouldInterceptRequest(request.url)

                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest
                ): Boolean {
                    val uri = request.url
                    if (
                        uri.host != "appassets.androidplatform.net" &&
                        (uri.scheme == "http" || uri.scheme == "https")
                    ) {
                        startActivity(Intent(Intent.ACTION_VIEW, uri))
                        return true
                    }
                    return false
                }
            }
            loadUrl("https://appassets.androidplatform.net/assets/index.html")
        }
        setContentView(webView)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        // Reconcile scheduling from stored state (e.g. continuous mode after
        // reboot, where the foreground service could not start).
        scope.launch(Dispatchers.IO) {
            runCatching { MonitoringSync.reconcileFromStoredState(applicationContext, fromForeground = true) }
                .onFailure { Log.e(TAG, "Scheduling reconcile failed", it) }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun notifyWebPermissionResult(granted: Boolean) {
        if (!::webView.isInitialized) return
        webView.post {
            webView.evaluateJavascript(
                "window.dispatchEvent(new CustomEvent('cinema-native-permission'," +
                    "{detail:{granted:$granted}}))",
                null
            )
        }
    }

    override fun onDestroy() {
        if (::webView.isInitialized) webView.destroy()
        super.onDestroy()
    }

    /**
     * Bridge exposed to the web UI as `window.CinemaAlertNative`.
     * Methods run on a WebView binder thread, not the main thread.
     */
    inner class NativeBridge {

        /** Full state snapshot: {"trackers":[...],"settings":{...}} */
        @JavascriptInterface
        fun syncState(json: String) {
            try {
                val root = JSONObject(json)
                val trackers = root.optJSONArray("trackers") ?: JSONArray()
                val settings = NativeSettings.fromJson(root.optJSONObject("settings"))
                runBlocking(Dispatchers.IO) {
                    MonitoringSync.applyState(applicationContext, trackers, settings, fromForeground = true)
                }
            } catch (e: Exception) {
                Log.e(TAG, "syncState failed", e)
            }
        }

        @JavascriptInterface
        fun requestNotificationPermission(): Boolean {
            if (NotificationHelper.hasPermission(applicationContext)) return true
            runOnUiThread { requestNotificationPermissionIfNeeded() }
            return false
        }

        @JavascriptInterface
        fun hasNotificationPermission(): Boolean =
            NotificationHelper.hasPermission(applicationContext)

        @JavascriptInterface
        fun sendTestNotification(): Boolean {
            if (!NotificationHelper.hasPermission(applicationContext)) {
                runOnUiThread { requestNotificationPermissionIfNeeded() }
                return false
            }
            return NotificationHelper(applicationContext).sendTestNotification()
        }

        /** Real Android local notification for a foreground-discovered event. */
        @JavascriptInterface
        fun notify(title: String, message: String, bookingUrl: String): Boolean =
            NotificationHelper(applicationContext).sendShowReleaseAlert(
                title = title,
                body = message,
                bookingUrl = bookingUrl.takeIf { it.isNotBlank() },
                dedupeKey = "web:" + title + ":" + message.hashCode()
            )

        /** Immediate background check; pass "" for all trackers. */
        @JavascriptInterface
        fun checkNow(trackerId: String) {
            MonitoringSync.checkNow(applicationContext, trackerId.takeIf { it.isNotBlank() })
        }

        /** Native shows/notifications/logs/stats as JSON for the web UI. */
        @JavascriptInterface
        fun getNativeSnapshot(): String = try {
            runBlocking(Dispatchers.IO) { MonitoringSync.nativeSnapshotJson(applicationContext) }
        } catch (e: Exception) {
            Log.e(TAG, "getNativeSnapshot failed", e)
            "{}"
        }

        @JavascriptInterface
        fun getStatus(): String {
            val settings = NativeSettings.load(applicationContext)
            return JSONObject()
                .put("isAndroid", true)
                .put("notificationsPermissionGranted", NotificationHelper.hasPermission(applicationContext))
                .put("globalMonitoringEnabled", settings.globalMonitoringEnabled)
                .put("defaultIntervalMinutes", settings.defaultIntervalMinutes)
                .toString()
        }

        @JavascriptInterface
        fun openNotificationSettings() {
            runOnUiThread {
                val intent = Intent("android.settings.APP_NOTIFICATION_SETTINGS").apply {
                    putExtra("android.provider.extra.APP_PACKAGE", packageName)
                    data = Uri.parse("package:$packageName")
                }
                runCatching { startActivity(intent) }
            }
        }
    }

    companion object {
        private const val TAG = "MainActivity"
        const val BRIDGE_NAME = "CinemaAlertNative"
    }
}

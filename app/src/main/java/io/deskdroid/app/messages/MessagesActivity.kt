package io.deskdroid.app.messages

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.role.RoleManager
import android.content.Intent
import android.os.Bundle
import android.provider.Telephony
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast

/**
 * The phone face of DeskDroid Messages: the shared web UI that ddmsgd serves, in a WebView.
 * It is also the compose screen Android opens for sms:/smsto: links, which a default SMS
 * app must have.
 */
class MessagesActivity : Activity() {
    companion object {
        const val EXTRA_CONV = "conv"
        private const val REQ_ROLE = 1
        private const val REQ_PERMS = 2
    }

    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SmsBridge.start(this)
        val token = MessagesDaemon.start(this)
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            webViewClient = object : WebViewClient() {
                // Keep the WebView on ddmsgd; anything else opens in the browser.
                override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                    if (req.url.host == "127.0.0.1") return false
                    startActivity(Intent(Intent.ACTION_VIEW, req.url)); return true
                }
            }
            addJavascriptInterface(Bridge(), "DeskDroidMessages")
        }
        setContentView(web)
        if (token == null) {
            web.loadData("<p style='font:16px sans-serif;padding:24px'>DeskDroid Messages isn't in this build yet.</p>", "text/html", "utf-8")
            return
        }
        web.loadUrl(MessagesDaemon.URL + "#token=$token" + (convFrom(intent)?.let { "&conv=$it" } ?: ""))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        convFrom(intent)?.let { web.evaluateJavascript("window.ddOpenConv && ddOpenConv(${org.json.JSONObject.quote(it)})", null) }
    }

    /** A thread to open: from our notification, or the number in an sms:/smsto: link. */
    private fun convFrom(i: Intent?): String? {
        i ?: return null
        i.getStringExtra(EXTRA_CONV)?.let { return it }
        if (i.action != Intent.ACTION_SENDTO && i.action != Intent.ACTION_SEND && i.action != Intent.ACTION_VIEW) return null
        val number = i.data?.schemeSpecificPart?.substringBefore('?')?.takeIf { it.isNotBlank() } ?: return null
        return try { Telephony.Threads.getOrCreateThreadId(this, number).toString() } catch (e: Exception) { null }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQ_ROLE) SmsBridge.emitStatusChanged()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode == REQ_PERMS) SmsBridge.emitStatusChanged()
    }

    /** What the shared UI can ask of the phone. Every method runs on a WebView thread. */
    inner class Bridge {
        /** Ask to become the default SMS app (grants the SMS permissions with it). */
        @JavascriptInterface
        fun requestSmsRole() = runOnUiThread {
            val rm = getSystemService(RoleManager::class.java)
            if (rm.isRoleAvailable(RoleManager.ROLE_SMS) && !rm.isRoleHeld(RoleManager.ROLE_SMS)) {
                @Suppress("DEPRECATION")
                startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_SMS), REQ_ROLE)
            } else SmsBridge.emitStatusChanged()
        }

        /** SMS mode without becoming the default app: read and send, while another app stores texts. */
        @JavascriptInterface
        fun requestSmsPermissions() = runOnUiThread {
            requestPermissions(arrayOf(Manifest.permission.READ_SMS, Manifest.permission.SEND_SMS,
                Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_CONTACTS), REQ_PERMS)
        }

        @JavascriptInterface
        fun signInWithGoogle() = runOnUiThread {
            Toast.makeText(this@MessagesActivity, "Google sign-in isn't built yet. Use the QR code, or SMS mode.", Toast.LENGTH_LONG).show()
        }

        @JavascriptInterface
        fun isPhone() = true
    }
}

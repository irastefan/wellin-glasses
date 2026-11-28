package io.wellin.glasses

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import org.json.JSONArray

/**
 * Sign-in through the normal Wellin sign-in page (email + code, the site's captcha included) in a WebView.
 * Once the page has stored its access token, the app takes it, wipes the WebView's storage and cookies (so
 * the token lives only in [Session]) and closes. No backend change: the same account and token as the site.
 */
class LoginActivity : ComponentActivity() {

  companion object {
    /** The site's own localStorage key for the token (web-mui `shared/api/http.ts`, ACCESS_TOKEN_KEY). */
    private const val TOKEN_KEY = "smartFoodPlanMui.accessToken"
    private const val POLL_MS = 1_000L
  }

  private lateinit var web: WebView
  private val handler = Handler(Looper.getMainLooper())
  private var done = false
  private val siteHost: String? = Uri.parse(BuildConfig.SITE_URL).host

  private val poll =
      object : Runnable {
        override fun run() {
          if (done) return
          web.evaluateJavascript("(function(){try{return localStorage.getItem('$TOKEN_KEY')}catch(e){return null}})()") { raw ->
            val token = decodeJsString(raw)
            if (!token.isNullOrBlank()) finishWith(token) else handler.postDelayed(this, POLL_MS)
          }
        }
      }

  @SuppressLint("SetJavaScriptEnabled")
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    clearWebData()
    web = WebView(this)
    web.settings.javaScriptEnabled = true
    web.settings.domStorageEnabled = true
    web.webViewClient =
        object : WebViewClient() {
          // Stay on the Wellin site; any other page (terms, mail apps…) opens outside the app.
          override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (!request.isForMainFrame) return false
            val url = request.url
            if (isSite(url)) return false
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, url)) }
            return true
          }
        }
    setContentView(web)
    web.loadUrl(BuildConfig.SITE_URL.trimEnd('/') + "/login")
    handler.postDelayed(poll, POLL_MS)
  }

  @Deprecated("Back in the WebView first")
  override fun onBackPressed() {
    if (web.canGoBack()) web.goBack() else super.onBackPressed()
  }

  override fun onDestroy() {
    handler.removeCallbacks(poll)
    web.destroy()
    super.onDestroy()
  }

  /** The Wellin site itself (with or without www.); http only for a local site set at build time. */
  private fun isSite(url: Uri): Boolean {
    val host = url.host ?: return false
    val sameHost = host == siteHost || host == "www.$siteHost" || "www.$host" == siteHost
    val scheme = Uri.parse(BuildConfig.SITE_URL).scheme
    return sameHost && (url.scheme == "https" || url.scheme == scheme)
  }

  private fun finishWith(token: String) {
    done = true
    Session.save(this, token)
    clearWebData()
    setResult(RESULT_OK)
    finish()
  }

  private fun clearWebData() {
    WebStorage.getInstance().deleteAllData()
    CookieManager.getInstance().removeAllCookies(null)
  }

  /** evaluateJavascript hands back a JSON value: "null" or a quoted string. */
  private fun decodeJsString(raw: String?): String? {
    if (raw == null || raw == "null" || !raw.startsWith("\"")) return null
    return runCatching { JSONArray("[$raw]").getString(0) }.getOrNull()
  }
}

package io.wellin.glasses

import android.content.Context
import android.util.Log
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/**
 * The Wellin account this app is signed in to: the same accounts, tokens and backend as the main app.
 *
 * The token comes from the normal Wellin sign-in page ([LoginActivity]) and is kept in this app's private
 * preferences (no backup, see the manifest). It is never logged. On every start the app refreshes it
 * (POST /v1/auth/refresh); a 401/403 there signs the app out.
 */
object Session {
  private const val PREFS = "wellin_glasses_session"
  private const val KEY_TOKEN = "accessToken"

  @Volatile var token: String? = null
    private set

  fun load(context: Context) {
    token = prefs(context).getString(KEY_TOKEN, null)
  }

  fun save(context: Context, value: String) {
    token = value
    prefs(context).edit().putString(KEY_TOKEN, value).apply()
  }

  fun clear(context: Context) {
    token = null
    prefs(context).edit().remove(KEY_TOKEN).apply()
  }

  private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

  data class Me(val email: String, val isAdmin: Boolean)

  sealed class Check {
    data class Ok(val me: Me) : Check()
    /** The token is gone or refused: sign in again. */
    data object SignedOut : Check()
    /** No network or a server error: keep the token, try later. */
    data class Offline(val message: String) : Check()
  }

  /** Refresh the token (30 more days) and read who is signed in. Blocking: call off the main thread. */
  fun check(context: Context): Check {
    val current = token ?: return Check.SignedOut
    val refreshed = request("POST", "/v1/auth/refresh", current)
    when {
      refreshed.code == 401 || refreshed.code == 403 -> {
        clear(context)
        return Check.SignedOut
      }
      refreshed.code in 200..299 -> {
        val fresh = refreshed.json?.optString("accessToken").orEmpty()
        if (fresh.isNotEmpty()) save(context, fresh)
      }
      else -> Log.w(TAG, "refresh: ${refreshed.error ?: "HTTP ${refreshed.code}"}")
    }
    val me = request("GET", "/v1/me", token ?: return Check.SignedOut)
    return when {
      me.code == 401 || me.code == 403 -> {
        clear(context)
        Check.SignedOut
      }
      me.code in 200..299 && me.json != null ->
          Check.Ok(Me(me.json.optString("email"), me.json.optString("role") == "ADMIN" || me.json.optBoolean("isAdmin", false)))
      else -> Check.Offline(me.error ?: "HTTP ${me.code}")
    }
  }

  private class Reply(val code: Int, val json: JSONObject?, val error: String?)

  private fun request(method: String, path: String, bearer: String): Reply {
    val conn = URL(BuildConfig.API_BASE_URL.trimEnd('/') + path).openConnection() as HttpURLConnection
    return try {
      conn.requestMethod = method
      conn.connectTimeout = 10_000
      conn.readTimeout = 10_000
      conn.useCaches = false
      conn.setRequestProperty("Authorization", "Bearer $bearer")
      conn.setRequestProperty("Accept", "application/json")
      if (method == "POST") {
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write("{}".toByteArray()) }
      }
      val code = conn.responseCode
      val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }
      Reply(code, body?.let { runCatching { JSONObject(it) }.getOrNull() }, null)
    } catch (e: Exception) {
      Reply(-1, null, e.javaClass.simpleName + ": " + (e.message ?: ""))
    } finally {
      conn.disconnect()
    }
  }
}

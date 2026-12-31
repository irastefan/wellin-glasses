package io.wellin.glasses

import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.LocalTime
import org.json.JSONObject

/**
 * The Wellin agent, the same one the app's chat talks to: POST /agent/jobs with the signed-in account's
 * bearer token, then GET /agent/jobs/:id while the turn is still running. Whether a safe change is
 * applied at once or waits as a card in Wellin follows the account's own "Auto-confirm actions"
 * setting (GET /agent/settings). Blocking: call from a background thread.
 */
object AgentClient {
  private const val TIMEOUT_MS = 60_000
  private const val POLL_MS = 1_500L
  private const val POLL_LIMIT_MS = 90_000L

  /** [text]: what to show the user. [waiting]: a card waits for a tap in Wellin. */
  data class Reply(val ok: Boolean, val text: String, val waiting: Boolean = false, val conversationId: String? = null)

  fun send(baseUrl: String, token: String, message: String, conversationId: String?): Reply {
    val base = baseUrl.trimEnd('/')
    val settings = call("GET", "$base/agent/settings", token, null)
    if (settings.code == 401 || settings.code == 403) return Reply(false, "sign in again (HTTP ${settings.code})")
    val autoConfirm = settings.json?.optBoolean("autoConfirmActions", false) ?: false
    val instructions = settings.json?.optString("userInstructions").orEmpty()

    val body =
        JSONObject()
            .put("message", message)
            .put("language", "ru")
            .put(
                "context",
                JSONObject()
                    .put("mode", "global")
                    .put("source", "glasses-voice")
                    .put("reviewBeforeApply", !autoConfirm)
                    .put("localHour", LocalTime.now().hour)
                    .put("localDate", LocalDate.now().toString()),
            )
    if (instructions.isNotBlank()) body.put("userInstructions", instructions)
    if (conversationId != null) body.put("conversationId", conversationId)

    val submitted = call("POST", "$base/agent/jobs", token, body.toString())
    val first = submitted.json ?: return Reply(false, submitted.error ?: "HTTP ${submitted.code}")
    if (submitted.code !in 200..299) return Reply(false, first.optString("message", "HTTP ${submitted.code}"))
    val jobId = first.optString("jobId")
    val conversation = first.optString("conversationId").ifEmpty { conversationId }
    var state = first.optString("state")
    val result = first.optJSONObject("result")
    var text = result?.optString("answer").orEmpty().takeUnless { it == "null" }.orEmpty()
    var error = ""

    val deadline = System.currentTimeMillis() + POLL_LIMIT_MS
    while (state in setOf("queued", "running", "applying") && jobId.isNotEmpty() && System.currentTimeMillis() < deadline) {
      Thread.sleep(POLL_MS)
      val job = call("GET", "$base/agent/jobs/$jobId", token, null).json ?: continue
      state = job.optString("state", state)
      job.optString("resultSummary").takeUnless { it.isEmpty() || it == "null" }?.let { text = it }
      error = job.optString("error").takeUnless { it == "null" }.orEmpty()
    }
    return when (state) {
      "done" -> Reply(true, text.ifBlank { "done" }, conversationId = conversation)
      "needs_review" -> Reply(true, text, waiting = true, conversationId = conversation)
      "failed", "canceled" -> Reply(false, error.ifBlank { state }, conversationId = conversation)
      else -> Reply(false, "still $state after ${POLL_LIMIT_MS / 1000} s", conversationId = conversation)
    }
  }

  private class Http(val code: Int, val json: JSONObject?, val error: String?)

  private fun call(method: String, url: String, token: String, body: String?): Http {
    val conn = URL(url).openConnection() as HttpURLConnection
    return try {
      conn.requestMethod = method
      conn.connectTimeout = 15_000
      conn.readTimeout = TIMEOUT_MS
      conn.useCaches = false
      conn.setRequestProperty("Authorization", "Bearer $token")
      conn.setRequestProperty("Accept", "application/json")
      if (body != null) {
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        conn.outputStream.use { it.write(body.toByteArray()) }
      }
      val code = conn.responseCode
      val raw = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
      val json = try { JSONObject(raw) } catch (_: Exception) { null }
      Http(code, json, if (json == null) "HTTP $code ${raw.take(200)}" else null)
    } catch (e: Exception) {
      Http(0, null, e.javaClass.simpleName + ": " + (e.message ?: ""))
    } finally {
      conn.disconnect()
    }
  }
}

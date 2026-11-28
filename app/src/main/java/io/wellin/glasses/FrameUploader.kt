package io.wellin.glasses

import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import org.json.JSONObject

/**
 * GET /v1/connector/glasses/frame/request (is a photo wanted?) and
 * POST /v1/connector/glasses/frame (multipart, field "file") with the signed-in account's bearer token
 * (the same Wellin account as the main app). The answer carries the frame info and, on
 * servers that have it, `lastLookAt` (when glasses_look last read the frame).
 */
object FrameUploader {
  const val PATH = "/v1/connector/glasses/frame"

  sealed class Result {
    /** [lastLookAt]: epoch ms, or null when the server has not seen a look (or does not report it). */
    data class Ok(val lastLookAt: Long?) : Result()
    /** 401/403: the token is gone or the account may not send frames. */
    data class Unauthorized(val status: Int) : Result()
    data class Failed(val message: String) : Result()
  }

  sealed class Poll {
    data class Ok(val wanted: Boolean, val lastLookAt: Long?) : Poll()
    data class Unauthorized(val status: Int) : Poll()
    data class Failed(val message: String) : Poll()
  }

  /** GET …/frame/request: does glasses_look want a photo now? A few hundred bytes, no image. */
  fun poll(baseUrl: String, token: String, timeoutMs: Int): Poll {
    val conn = (URL(baseUrl.trimEnd('/') + PATH + "/request").openConnection() as HttpURLConnection)
    return try {
      conn.requestMethod = "GET"
      conn.connectTimeout = timeoutMs
      conn.readTimeout = timeoutMs
      conn.useCaches = false
      conn.setRequestProperty("Authorization", "Bearer $token")
      val code = conn.responseCode
      when {
        code == 401 || code == 403 -> Poll.Unauthorized(code)
        code !in 200..299 -> Poll.Failed("HTTP $code")
        else -> {
          val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
          Poll.Ok(json.optBoolean("wanted", false), parseInstant(json.optString("lastLookAt", "")))
        }
      }
    } catch (e: Exception) {
      Poll.Failed(e.javaClass.simpleName + ": " + (e.message ?: ""))
    } finally {
      conn.disconnect()
    }
  }

  fun upload(baseUrl: String, token: String, jpeg: ByteArray, timeoutMs: Int): Result {
    val boundary = "----wellin" + System.nanoTime()
    val conn = (URL(baseUrl.trimEnd('/') + PATH).openConnection() as HttpURLConnection)
    return try {
      conn.requestMethod = "POST"
      conn.connectTimeout = timeoutMs
      conn.readTimeout = timeoutMs
      conn.doOutput = true
      conn.useCaches = false
      conn.setRequestProperty("Authorization", "Bearer $token")
      conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
      val head =
          ("--$boundary\r\n" +
                  "Content-Disposition: form-data; name=\"file\"; filename=\"frame.jpg\"\r\n" +
                  "Content-Type: image/jpeg\r\n\r\n")
              .toByteArray()
      val tail = "\r\n--$boundary--\r\n".toByteArray()
      conn.setFixedLengthStreamingMode(head.size + jpeg.size + tail.size)
      conn.outputStream.use {
        it.write(head)
        it.write(jpeg)
        it.write(tail)
      }
      val code = conn.responseCode
      when {
        code == 401 || code == 403 -> Result.Unauthorized(code)
        code !in 200..299 -> {
          val body = conn.errorStream?.bufferedReader()?.use { it.readText() }?.take(300) ?: ""
          Result.Failed("HTTP $code $body")
        }
        else -> {
          val body = conn.inputStream.bufferedReader().use { it.readText() }
          Result.Ok(parseLastLook(body))
        }
      }
    } catch (e: Exception) {
      Result.Failed(e.javaClass.simpleName + ": " + (e.message ?: ""))
    } finally {
      conn.disconnect()
    }
  }

  /** DELETE /v1/connector/glasses/frame: forget the last photo. True on 2xx. */
  fun remove(baseUrl: String, token: String, timeoutMs: Int): Boolean {
    val conn = (URL(baseUrl.trimEnd('/') + PATH).openConnection() as HttpURLConnection)
    return try {
      conn.requestMethod = "DELETE"
      conn.connectTimeout = timeoutMs
      conn.readTimeout = timeoutMs
      conn.setRequestProperty("Authorization", "Bearer $token")
      conn.responseCode in 200..299
    } catch (_: Exception) {
      false
    } finally {
      conn.disconnect()
    }
  }

  private fun parseLastLook(body: String): Long? =
      try {
        parseInstant(JSONObject(body).optJSONObject("frame")?.optString("lastLookAt", ""))
      } catch (_: Exception) {
        null
      }

  private fun parseInstant(raw: String?): Long? =
      try {
        raw?.takeIf { it.isNotEmpty() && it != "null" }?.let { Instant.parse(it).toEpochMilli() }
      } catch (_: Exception) {
        null
      }
}

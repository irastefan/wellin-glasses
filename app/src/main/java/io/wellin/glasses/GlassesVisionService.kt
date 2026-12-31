package io.wellin.glasses

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.removeCamera
import android.graphics.Bitmap
import android.widget.Toast
import com.meta.wearable.dat.camera.types.PhotoData
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.StreamState
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.speech.Speech
import com.meta.wearable.dat.speech.addSpeech
import com.meta.wearable.dat.speech.removeSpeech
import com.meta.wearable.dat.speech.types.SpeechState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * "Vision is on": keeps a DAT session with the glasses open while the app is in the background or
 * the screen is locked, but films nothing until a photo is wanted:
 * - the user presses "Take photo" (in this notification or in the app), or
 * - glasses_look asks for one — the service polls GET /v1/connector/glasses/frame/request every ~2 s.
 *
 * A photo = add Camera, start the stream, Stream.capturePhoto() (the CameraAccess sample's path;
 * the standalone camera.photo is experimental), stop and remove Camera. The JPEG (long side 1280,
 * q80) goes to POST /v1/connector/glasses/frame.
 *
 * Foreground service type connectedDevice, as in the DAT sample: the phone's camera is not used.
 * Turns itself off after 15 minutes without glasses_look or a photo.
 */
class GlassesVisionService : Service() {

  companion object {
    private const val CHANNEL_ID = "glasses_vision"
    private const val NOTIFICATION_ID = 4901
    private const val ACTION_START = "io.wellin.glasses.START"
    private const val ACTION_STOP = "io.wellin.glasses.STOP"
    private const val ACTION_SHOOT = "io.wellin.glasses.SHOOT"
    private const val EXTRA_REASON = "reason"
    private const val WAKELOCK_TAG = "WellinGlasses::Vision"
    private const val WAKELOCK_CHUNK_MS = 10 * 60_000L
    const val IDLE_LIMIT_MS = 15 * 60_000L
    private const val POLL_MS = 2_000L
    private const val SESSION_RETRY_MS = 5_000L
    private const val STREAM_START_TIMEOUT_MS = 12_000L
    /** Let exposure settle after the stream starts, before the shot. */
    private const val SETTLE_MS = 600L

    fun start(context: Context) {
      context.startForegroundService(Intent(context, GlassesVisionService::class.java).setAction(ACTION_START))
    }

    /** Routed through onStartCommand so startForeground() always runs first (see the DAT sample). */
    fun stop(context: Context, reason: String = "user") {
      context.startForegroundService(
          Intent(context, GlassesVisionService::class.java).setAction(ACTION_STOP).putExtra(EXTRA_REASON, reason))
    }

    fun shoot(context: Context) {
      context.startForegroundService(Intent(context, GlassesVisionService::class.java).setAction(ACTION_SHOOT))
    }

    /** Camera preview on/off. Turning it on also turns Vision on (the preview needs the glasses session). */
    fun preview(context: Context, on: Boolean) {
      context.startForegroundService(
          Intent(context, GlassesVisionService::class.java).setAction(ACTION_PREVIEW).putExtra(EXTRA_ON, on))
    }

    /** A full-size photo from the running preview, saved to the gallery. */
    fun cameraPhoto(context: Context) {
      context.startForegroundService(Intent(context, GlassesVisionService::class.java).setAction(ACTION_CAMERA_PHOTO))
    }

    /** Start or stop recording a video of the running preview (saved to the gallery). */
    fun record(context: Context) {
      context.startForegroundService(Intent(context, GlassesVisionService::class.java).setAction(ACTION_RECORD))
    }

    /**
     * Speech test on/off: the glasses recognize speech themselves and send text. Turning it on also
     * turns Vision on (speech needs the glasses session). Ask for the DAT microphone permission first.
     */
    fun speech(context: Context, on: Boolean) {
      context.startForegroundService(
          Intent(context, GlassesVisionService::class.java).setAction(ACTION_SPEECH).putExtra(EXTRA_ON, on))
    }

    private const val ACTION_SPEECH = "io.wellin.glasses.SPEECH"
    private const val SPEECH_RESTART_MS = 1_500L
    private const val SPEECH_RESTART_TRIES = 5
    private const val SPEECH_LINES = 8
    private const val ACTION_PREVIEW = "io.wellin.glasses.PREVIEW"
    private const val ACTION_CAMERA_PHOTO = "io.wellin.glasses.CAMERA_PHOTO"
    private const val ACTION_RECORD = "io.wellin.glasses.RECORD"
    private const val EXTRA_ON = "on"
    private const val PREVIEW_FRAME_MS = 70L
    const val MAX_RECORDING_MS = 5 * 60_000L
  }

  /** The camera kept running for the preview (photos for glasses_look then come from it too). */
  private class Live(
      val latest: LatestFrame,
      val jobs: List<Job>,
      val capture: suspend () -> PhotoData?,
      val stop: () -> Unit,
  )

  /** The speech capability attached to [owner], with the jobs that read it. */
  private class Listening(val speech: Speech, val owner: DeviceSession, val jobs: List<Job>)

  private var speechWanted = false
  private var listening: Listening? = null
  private var speechAttaching = false

  private var previewWanted = false
  private var live: Live? = null
  @Volatile private var recorder: VideoRecorder? = null

  private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private var wakeLock: PowerManager.WakeLock? = null
  private var running = false
  private var session: DeviceSession? = null
  private val sessionJobs = mutableListOf<Job>()
  private val shooting = Mutex()
  private var startedAt = 0L
  private var lastLookAt = 0L
  private var lastShotAt = 0L

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    val channel =
        NotificationChannel(CHANNEL_ID, getString(R.string.glasses_channel_name), NotificationManager.IMPORTANCE_LOW)
            .apply { setShowBadge(false) }
    getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    try {
      startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
    } catch (e: Exception) {
      Log.e(TAG, "startForeground failed", e)
      GlassesState.update { it.copy(visionOn = false, lastError = "foreground: ${e.message}", stopReason = "error") }
      stopSelf()
      return START_NOT_STICKY
    }
    when (intent?.action) {
      ACTION_START -> if (!running) begin()
      ACTION_SHOOT -> if (running) takePhoto("button") else shutdown("user")
      ACTION_PREVIEW -> {
        val on = intent.getBooleanExtra(EXTRA_ON, false)
        if (on) {
          previewWanted = true
          GlassesState.update { it.copy(previewOn = true) }
          if (!running) begin() else startLive()
        } else if (running) {
          previewWanted = false
          stopLive()
        } else {
          shutdown("user")
        }
      }
      ACTION_SPEECH -> {
        val on = intent.getBooleanExtra(EXTRA_ON, false)
        if (on) {
          speechWanted = true
          if (!running) begin()
          if (running) {
            GlassesState.update { it.copy(speechOn = true, speechError = null) }
            attachSpeech()
          }
        } else if (running) {
          speechWanted = false
          detachSpeech()
        } else {
          shutdown("user")
        }
      }
      ACTION_CAMERA_PHOTO -> if (running) cameraPhoto() else shutdown("user")
      ACTION_RECORD -> if (running) toggleRecording() else shutdown("user")
      else -> shutdown(intent?.getStringExtra(EXTRA_REASON) ?: "user")
    }
    return START_NOT_STICKY
  }

  override fun onDestroy() {
    if (running) shutdown("error")
    super.onDestroy()
  }

  // MARK: - start / stop

  private fun begin() {
    if (!GlassesState.ensureInitialized(this)) {
      shutdown("error")
      return
    }
    running = true
    startedAt = System.currentTimeMillis()
    lastLookAt = 0L
    lastShotAt = 0L
    if (scope.coroutineContext[Job]?.isActive != true) scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    holdWakeLock()
    GlassesState.update {
      it.copy(visionOn = true, capturing = false, stopReason = null, lastError = null, lastLookAt = null)
    }
    Log.i(TAG, "vision on (photos on request)")
    openSession()
    scope.launch(Dispatchers.IO) { pollLoop() }
  }

  private fun shutdown(reason: String) {
    Log.i(TAG, "vision off: $reason")
    running = false
    previewWanted = false
    speechWanted = false
    closeSession()
    scope.cancel()
    releaseWakeLock()
    GlassesState.update {
      it.copy(visionOn = false, capturing = false, sessionState = null, streamState = null, previewOn = false, recordingSince = null, stopReason = reason,
          speechOn = false, speechState = null, speechPartial = null)
    }
    stopForeground(STOP_FOREGROUND_REMOVE)
    stopSelf()
  }

  // MARK: - DAT session (kept open; the camera is added only for a photo)

  private fun openSession() {
    if (!running) return
    Wearables.createSession(AutoDeviceSelector()).fold(
        onSuccess = { created ->
          session = created
          sessionJobs += scope.launch {
            created.state.collect { state ->
              Log.i(TAG, "session: $state")
              GlassesState.update { it.copy(sessionState = state.name.lowercase()) }
              if (state == DeviceSessionState.STARTED && previewWanted && session === created) startLive()
              if (state == DeviceSessionState.STARTED && speechWanted && session === created) attachSpeech()
              if (state == DeviceSessionState.STOPPED && session === created) {
                closeSession()
                retrySessionLater()
              }
            }
          }
          sessionJobs += scope.launch {
            created.errors.collect { error ->
              Log.e(TAG, "session error: ${error.description}")
              GlassesState.update { it.copy(lastError = "session: ${error.description}") }
            }
          }
          created.start()
        },
        onFailure = { error, cause ->
          Log.e(TAG, "createSession failed: ${error.description}", cause)
          GlassesState.update { it.copy(lastError = "session: ${error.description}") }
          retrySessionLater()
        },
    )
  }

  /** The glasses went away (folded, out of range): try a fresh session while vision is on. */
  private fun retrySessionLater() {
    if (!running) return
    scope.launch {
      delay(SESSION_RETRY_MS)
      if (running && session == null) openSession()
    }
  }

  private fun closeSession() {
    stopLive(keepWanted = true)
    detachSpeech(keepWanted = true)
    sessionJobs.forEach { it.cancel() }
    sessionJobs.clear()
    val s = session
    session = null
    if (s != null && s.state.value != DeviceSessionState.STOPPED) {
      try {
        s.stop()
      } catch (e: Exception) {
        Log.w(TAG, "session.stop", e)
      }
    }
  }

  // MARK: - speech test: the glasses recognize speech on the device and send text

  /**
   * Adds Speech to the session and starts it. Partial and final text, the state, the language the
   * glasses report and errors go to [GlassesState] (the Speech card) and to logcat.
   */
  private fun attachSpeech() {
    if (!running || !speechWanted || listening != null || speechAttaching) return
    val active = session ?: return
    if (active.state.value != DeviceSessionState.STARTED) return
    speechAttaching = true
    scope.launch {
      try {
        val granted =
            Wearables.checkPermissionStatus(Permission.MICROPHONE).fold(
                onSuccess = { it == PermissionStatus.Granted },
                onFailure = { error, _ ->
                  Log.e(TAG, "checkPermissionStatus(microphone) failed: ${error.description}")
                  false
                },
            )
        if (!running || !speechWanted || listening != null || session !== active) return@launch
        if (!granted) {
          speechFail("microphone permission is not granted in Meta AI")
          return@launch
        }
        Log.i(TAG, "speech: adding")
        val speech =
            active.addSpeech().fold(
                onSuccess = { it },
                onFailure = { error, cause ->
                  Log.e(TAG, "addSpeech failed: ${error.description}", cause)
                  speechFail("add: ${error.description}")
                  null
                },
            ) ?: return@launch
        val jobs = mutableListOf<Job>()
        jobs += scope.launch {
          speech.transcriptions.collect { result ->
            result ?: return@collect
            lastShotAt = System.currentTimeMillis() // someone is talking: not idle
            if (result.isFinal) {
              val percent = if (result.confidence >= 0f) " (${(result.confidence * 100).toInt()}%)" else ""
              Log.i(TAG, "speech final$percent: ${result.text}")
              GlassesState.update {
                it.copy(speechPartial = null, speechLines = (listOf(result.text + percent) + it.speechLines).take(SPEECH_LINES))
              }
            } else {
              Log.i(TAG, "speech partial: ${result.text}")
              GlassesState.update { it.copy(speechPartial = result.text) }
            }
          }
        }
        jobs += scope.launch {
          var wasStarted = false
          speech.state.collect { state ->
            Log.i(TAG, "speech: $state")
            GlassesState.update { it.copy(speechState = state.name.lowercase()) }
            if (state == SpeechState.STARTED) wasStarted = true
            // A photo (or the glasses themselves) can put the recognizer down: start it again.
            if (state == SpeechState.STOPPED && wasStarted) {
              wasStarted = false
              restartSpeech(speech)
            }
          }
        }
        jobs += scope.launch {
          speech.locale.collect { locale ->
            Log.i(TAG, "speech locale: $locale")
            GlassesState.update { it.copy(speechLocale = locale?.toString()) }
          }
        }
        jobs += scope.launch {
          speech.errors.collect { error ->
            if (error == null) return@collect
            Log.e(TAG, "speech error: ${error.description}")
            GlassesState.update { it.copy(speechError = error.description) }
          }
        }
        jobs += scope.launch {
          speech.errorDetails.collect { details -> if (details != null) Log.e(TAG, "speech error details: $details") }
        }
        listening = Listening(speech, active, jobs)
        speech.start().onFailure { error, cause ->
          Log.e(TAG, "speech.start failed: ${error.description}", cause)
          speechFail("start: ${error.description}")
        }
      } finally {
        speechAttaching = false
      }
    }
  }

  private fun restartSpeech(speech: Speech) {
    scope.launch {
      repeat(SPEECH_RESTART_TRIES) { attempt ->
        delay(SPEECH_RESTART_MS)
        shooting.withLock {} // let a photo finish first
        if (!running || !speechWanted || listening?.speech !== speech) return@launch
        if (speech.state.value != SpeechState.STOPPED) return@launch
        Log.i(TAG, "speech: stopped by itself, starting again (${attempt + 1} of $SPEECH_RESTART_TRIES)")
        speech.start()
      }
    }
  }

  private fun detachSpeech(keepWanted: Boolean = false) {
    val l = listening
    listening = null
    if (l != null) {
      l.jobs.forEach { it.cancel() }
      try {
        l.speech.stop()
        if (l.owner.state.value != DeviceSessionState.STOPPED) l.owner.removeSpeech()
      } catch (e: Exception) {
        Log.w(TAG, "speech stop/remove", e)
      }
      Log.i(TAG, "speech: removed")
    }
    GlassesState.update { it.copy(speechOn = keepWanted && speechWanted, speechState = null, speechPartial = null) }
  }

  private fun speechFail(message: String) {
    Log.e(TAG, "speech: $message")
    GlassesState.update { it.copy(speechError = message) }
  }

  // MARK: - one photo

  /** One photo, unless one is already being taken (then this request is answered by it). */
  private fun takePhoto(trigger: String) {
    if (!running) return
    if (trigger == "button") lastShotAt = System.currentTimeMillis()
    scope.launch {
      if (!shooting.tryLock()) return@launch
      GlassesState.update { it.copy(capturing = true) }
      try {
        val jpeg = capture(trigger)
        if (jpeg != null) send(jpeg)
      } finally {
        GlassesState.update { it.copy(capturing = false) }
        shooting.unlock()
      }
    }
  }

  private suspend fun capture(trigger: String): ByteArray? {
    live?.let { l ->
      val photo = l.capture()
      val jpeg = photo?.let { withContext(Dispatchers.Default) { FrameJpeg.fromPhoto(it) } }
      if (jpeg != null) return jpeg
      val fallback = l.latest.takeIfNewer(0L)?.let { withContext(Dispatchers.Default) { FrameJpeg.encode(it) } }
      if (fallback == null) fail("photo: the glasses sent no picture")
      return fallback
    }
    val active = session
    if (active == null || active.state.value != DeviceSessionState.STARTED) {
      fail("photo: the glasses are not connected (session ${active?.state?.value?.name?.lowercase() ?: "none"})")
      return null
    }
    val granted =
        Wearables.checkPermissionStatus(Permission.CAMERA).fold(
            onSuccess = { it == PermissionStatus.Granted },
            onFailure = { error, _ ->
              Log.e(TAG, "checkPermissionStatus failed: ${error.description}")
              false
            },
        )
    GlassesState.update { it.copy(cameraPermission = if (granted) "granted" else "denied") }
    if (!granted) {
      fail("photo: camera permission is not granted in Meta AI")
      return null
    }

    Log.i(TAG, "photo ($trigger): adding camera")
    val camera =
        active.addCamera(StreamConfiguration(videoQuality = VideoQuality.MEDIUM, frameRate = 15)).fold(
            onSuccess = { it },
            onFailure = { error, cause ->
              Log.e(TAG, "addCamera failed: ${error.description}", cause)
              fail("photo: ${error.description}")
              null
            },
        ) ?: return null
    val latest = LatestFrame()
    val frames = scope.launch(Dispatchers.Default) {
      camera.stream.videoStream.collect { f -> if (!f.isCompressed) latest.offer(f.buffer, f.width, f.height) }
    }
    val states = scope.launch {
      camera.stream.state.collect { s ->
        Log.i(TAG, "stream: $s")
        GlassesState.update { it.copy(streamState = s.name.lowercase()) }
      }
    }
    val errors = scope.launch {
      camera.stream.errorStream.collect { e -> Log.e(TAG, "stream error: ${e.description}") }
    }
    try {
      val started = camera.stream.start()
      started.errorOrNull()?.let { error ->
        Log.e(TAG, "stream.start failed: ${error.description}", started.exceptionOrNull())
        fail("photo: ${error.description}")
        return null
      }
      val streaming = withTimeoutOrNull(STREAM_START_TIMEOUT_MS) { camera.stream.state.first { it == StreamState.STREAMING } }
      if (streaming == null) {
        fail("photo: the glasses camera did not start in ${STREAM_START_TIMEOUT_MS / 1000} s (stream ${camera.stream.state.value.name.lowercase()})")
        return null
      }
      delay(SETTLE_MS)
      val photo =
          camera.stream.capturePhoto().fold(
              onSuccess = { it },
              onFailure = { error, cause ->
                Log.e(TAG, "capturePhoto failed: ${error.description}", cause)
                null
              },
          )
      val jpeg = photo?.let { withContext(Dispatchers.Default) { FrameJpeg.fromPhoto(it) } }
      if (jpeg != null) return jpeg
      // No photo: a video frame from the same stream is still a picture of what the user sees.
      val frame = latest.takeIfNewer(0L)
      val fallback = frame?.let { withContext(Dispatchers.Default) { FrameJpeg.encode(it) } }
      if (fallback == null) fail("photo: the glasses sent no picture")
      else Log.w(TAG, "photo ($trigger): capturePhoto gave nothing, sent a video frame instead")
      return fallback
    } finally {
      frames.cancel()
      states.cancel()
      errors.cancel()
      try {
        camera.stop()
      } catch (e: Exception) {
        Log.w(TAG, "camera.stop", e)
      }
      // Detach, or the next addCamera() fails with "a capability of this type is already active".
      active.removeCamera().onFailure { error, _ -> Log.w(TAG, "removeCamera: ${error.description}") }
      GlassesState.update { it.copy(streamState = null) }
    }
  }

  // MARK: - camera: live preview, gallery photo, video

  private suspend fun cameraGranted(): Boolean {
    val granted =
        Wearables.checkPermissionStatus(Permission.CAMERA).fold(
            onSuccess = { it == PermissionStatus.Granted },
            onFailure = { error, _ ->
              Log.e(TAG, "checkPermissionStatus failed: ${error.description}")
              false
            },
        )
    GlassesState.update { it.copy(cameraPermission = if (granted) "granted" else "denied") }
    return granted
  }

  /** Adds the camera and keeps it streaming: frames go to [GlassesPreview] and, while recording, to the video. */
  private fun startLive() {
    if (!running || !previewWanted || live != null) return
    scope.launch {
      // Wait for a one-off photo (it adds and removes the camera itself).
      shooting.withLock {
        val active = session
        if (!running || !previewWanted || live != null || active == null || active.state.value != DeviceSessionState.STARTED) return@launch
        if (!cameraGranted()) {
          fail("preview: camera permission is not granted in Meta AI")
          return@launch
        }
        Log.i(TAG, "preview: adding camera")
        val camera =
            active.addCamera(StreamConfiguration(videoQuality = VideoQuality.MEDIUM, frameRate = 15)).fold(
                onSuccess = { it },
                onFailure = { error, cause ->
                  Log.e(TAG, "addCamera failed: ${error.description}", cause)
                  fail("preview: ${error.description}")
                  null
                },
            ) ?: return@launch
        val latest = LatestFrame()
        val jobs = mutableListOf<Job>()
        jobs += scope.launch(Dispatchers.Default) {
          var shownAt = 0L
          camera.stream.videoStream.collect { f ->
            if (f.isCompressed) return@collect
            latest.offer(f.buffer, f.width, f.height)
            recorder?.let { rec -> latest.read { data, w, h -> rec.encode(data, w, h) } }
            val now = System.currentTimeMillis()
            if (now - shownAt >= PREVIEW_FRAME_MS) {
              shownAt = now
              latest.read { data, w, h -> GlassesPreview.show(data, w, h) }
            }
          }
        }
        jobs += scope.launch {
          camera.stream.state.collect { s ->
            Log.i(TAG, "preview stream: $s")
            GlassesState.update { it.copy(streamState = s.name.lowercase()) }
          }
        }
        jobs += scope.launch { camera.stream.errorStream.collect { e -> Log.e(TAG, "stream error: ${e.description}") } }
        val stop = {
          try {
            camera.stop()
          } catch (e: Exception) {
            Log.w(TAG, "camera.stop", e)
          }
          active.removeCamera().onFailure { error, _ -> Log.w(TAG, "removeCamera: ${error.description}") }
          Unit
        }
        val capture: suspend () -> PhotoData? = {
          camera.stream.capturePhoto().fold(
              onSuccess = { it },
              onFailure = { error, cause ->
                Log.e(TAG, "capturePhoto failed: ${error.description}", cause)
                null
              },
          )
        }
        live = Live(latest, jobs, capture, stop)
        val started = camera.stream.start()
        started.errorOrNull()?.let { error ->
          Log.e(TAG, "preview stream.start failed: ${error.description}", started.exceptionOrNull())
          fail("preview: ${error.description}")
          stopLive(keepWanted = true)
        }
      }
    }
  }

  private fun stopLive(keepWanted: Boolean = false) {
    finishRecording()
    val l = live
    live = null
    if (l != null) {
      l.jobs.forEach { it.cancel() }
      l.stop()
      Log.i(TAG, "preview: camera removed")
    }
    GlassesPreview.clear()
    GlassesState.update { it.copy(streamState = null, previewOn = keepWanted && previewWanted) }
  }

  /** A full-size photo from the preview → the gallery (not sent to Wellin). */
  private fun cameraPhoto() {
    val l = live ?: return
    lastShotAt = System.currentTimeMillis()
    scope.launch {
      if (!shooting.tryLock()) return@launch
      GlassesState.update { it.copy(capturing = true) }
      try {
        val photo = l.capture()
        val saved =
            withContext(Dispatchers.IO) {
              when (photo) {
                is PhotoData.Bitmap -> {
                  val out = ByteArrayOutputStream(1024 * 1024)
                  photo.bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
                  Gallery.saveImage(this@GlassesVisionService, out.toByteArray(), "image/jpeg", "jpg")
                }
                is PhotoData.HEIC -> {
                  val buf = photo.data.duplicate().apply { rewind() }
                  val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
                  Gallery.saveImage(this@GlassesVisionService, bytes, "image/heic", "heic")
                }
                null -> l.latest.takeIfNewer(0L)?.let { FrameJpeg.encode(it) }?.let { Gallery.saveImage(this@GlassesVisionService, it, "image/jpeg", "jpg") }
              }
            }
        toast(if (saved != null) R.string.camera_photo_saved else R.string.camera_save_error)
      } finally {
        GlassesState.update { it.copy(capturing = false) }
        shooting.unlock()
      }
    }
  }

  private fun toggleRecording() {
    if (recorder != null) {
      finishRecording()
      return
    }
    val l = live ?: return
    val size = l.latest.read { _, w, h -> w to h }
    if (size == null) {
      fail("video: no frames from the glasses yet")
      return
    }
    val file = File(cacheDir, "glasses-${System.currentTimeMillis()}.mp4")
    val rec =
        try {
          VideoRecorder(file, size.first, size.second, 15)
        } catch (e: Exception) {
          Log.e(TAG, "recorder failed", e)
          fail("video: ${e.message}")
          file.delete()
          return
        }
    recorder = rec
    lastShotAt = System.currentTimeMillis()
    GlassesState.update { it.copy(recordingSince = System.currentTimeMillis()) }
    Log.i(TAG, "video: recording ${size.first}x${size.second}")
    scope.launch {
      delay(MAX_RECORDING_MS)
      if (recorder === rec) finishRecording()
    }
  }

  private fun finishRecording() {
    val rec = recorder ?: return
    recorder = null
    GlassesState.update { it.copy(recordingSince = null) }
    // Not on the service scope: shutdown cancels it, and the file must still be saved.
    kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
      val ok = runCatching { rec.finish() }.getOrDefault(false)
      val saved = if (ok) Gallery.saveVideo(this@GlassesVisionService, rec.file) else null
      rec.file.delete()
      Log.i(TAG, "video: ${if (saved != null) "saved" else "not saved"}")
      withContext(Dispatchers.Main) { toast(if (saved != null) R.string.camera_video_saved else R.string.camera_save_error) }
    }
  }

  private fun toast(res: Int) = Toast.makeText(applicationContext, res, Toast.LENGTH_SHORT).show()

  private suspend fun send(jpeg: ByteArray) {
    val base = GlassesConfig.apiBaseUrl
    val token = GlassesConfig.accessToken ?: return
    when (val result = withContext(Dispatchers.IO) { FrameUploader.upload(base, token, jpeg, timeoutMs = 15_000) }) {
      is FrameUploader.Result.Ok -> {
        val now = System.currentTimeMillis()
        result.lastLookAt?.let { lastLookAt = maxOf(lastLookAt, it) }
        Log.i(TAG, "photo sent (${jpeg.size / 1024} KB)")
        GlassesState.update { it.copy(lastFrameSentAt = now, lastPhoto = jpeg, lastLookAt = result.lastLookAt ?: it.lastLookAt, lastError = null) }
      }
      is FrameUploader.Result.Unauthorized -> {
        Log.e(TAG, "upload refused: HTTP ${result.status}")
        // 401: the token is gone, so the screen offers "Sign in" again. 403 (not an admin) keeps the session.
        if (result.status == 401) Session.clear(this)
        GlassesState.update { it.copy(lastError = "upload: HTTP ${result.status}") }
        shutdown("auth")
      }
      is FrameUploader.Result.Failed -> fail("upload: ${result.message}")
    }
  }

  private fun fail(message: String) {
    Log.e(TAG, message)
    GlassesState.update { it.copy(lastError = message) }
  }

  // MARK: - polling for glasses_look requests, and the idle timer

  private suspend fun pollLoop() {
    while (scope.isActive && running) {
      val tick = System.currentTimeMillis()
      holdWakeLock()
      val base = GlassesConfig.apiBaseUrl
      val token = GlassesConfig.accessToken
      if (token != null) {
        when (val r = FrameUploader.poll(base, token, timeoutMs = 8_000)) {
          is FrameUploader.Poll.Ok -> {
            r.lastLookAt?.let { look ->
              if (look > lastLookAt) {
                lastLookAt = look
                GlassesState.update { it.copy(lastLookAt = look) }
              }
            }
            if (r.wanted) withContext(Dispatchers.Main) { takePhoto("look") }
          }
          is FrameUploader.Poll.Unauthorized -> {
            Log.e(TAG, "poll refused: HTTP ${r.status}")
            if (r.status == 401) Session.clear(this@GlassesVisionService)
            withContext(Dispatchers.Main) {
              GlassesState.update { it.copy(lastError = "server: HTTP ${r.status}") }
              shutdown("auth")
            }
            return
          }
          is FrameUploader.Poll.Failed -> Log.w(TAG, "poll failed: ${r.message}")
        }
      }
      if (live != null) lastShotAt = System.currentTimeMillis() // the preview is in use
      val idleSince = maxOf(startedAt, lastLookAt, lastShotAt)
      if (System.currentTimeMillis() - idleSince > IDLE_LIMIT_MS) {
        withContext(Dispatchers.Main) { shutdown("idle") }
        return
      }
      delay((POLL_MS - (System.currentTimeMillis() - tick)).coerceAtLeast(200))
    }
  }

  // MARK: - notification and wake lock

  private fun notification(): Notification {
    val open =
        PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    val shoot =
        PendingIntent.getService(
            this, 2, Intent(this, GlassesVisionService::class.java).setAction(ACTION_SHOOT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    val stop =
        PendingIntent.getService(
            this, 1, Intent(this, GlassesVisionService::class.java).setAction(ACTION_STOP).putExtra(EXTRA_REASON, "user"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    return NotificationCompat.Builder(this, CHANNEL_ID)
        .setContentTitle(getString(R.string.glasses_notification_title))
        .setContentText(getString(R.string.glasses_notification_text))
        .setSmallIcon(R.drawable.ic_stat_glasses)
        .setOngoing(true)
        .setContentIntent(open)
        .addAction(0, getString(R.string.glasses_notification_shoot), shoot)
        .addAction(0, getString(R.string.glasses_notification_stop), stop)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .build()
  }

  private fun holdWakeLock() {
    val lock =
        wakeLock
            ?: (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG)
                .also {
                  it.setReferenceCounted(false)
                  wakeLock = it
                }
    // Renewed on every poll; the timeout only matters if the service is killed without onDestroy.
    lock.acquire(WAKELOCK_CHUNK_MS)
  }

  private fun releaseWakeLock() {
    wakeLock?.let { if (it.isHeld) it.release() }
    wakeLock = null
  }
}

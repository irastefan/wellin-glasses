package io.wellin.glasses

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import java.io.OutputStream
import kotlin.math.abs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** What the "Speech test (phone)" card shows. */
data class PhoneSpeechStatus(
    val on: Boolean = false,
    /** Name of the microphone in use (the glasses over Bluetooth), null when none was found. */
    val mic: String? = null,
    /** True: the app records the glasses' microphone and hands the audio to the recognizer. */
    val feed: Boolean = true,
    /** Loudness of what the microphone hears, 0..100. */
    val level: Int = 0,
    val partial: String? = null,
    /** The last finished phrases, newest first. */
    val lines: List<String> = emptyList(),
    val error: String? = null,
)

/**
 * Speech test on the phone: the glasses are the Bluetooth headset microphone, and Android's speech
 * recognizer turns the audio into text (the glasses' own recognizer only does English).
 *
 * Two ways to give the recognizer the glasses' microphone:
 * - feed (Android 13+): the app records the Bluetooth microphone itself and hands the audio over;
 * - direct: the Bluetooth microphone is made the phone's call microphone and the recognizer listens
 *   by itself.
 *
 * A test: it runs only while the screen is open. Call everything from the main thread.
 */
object PhoneSpeech {
  const val LANGUAGE = "ru-RU"
  private const val RATE = 16_000
  private const val LINES = 8
  private const val RESTART_MS = 400L
  private const val ERROR_RESTART_MS = 1_500L

  private val _status = MutableStateFlow(PhoneSpeechStatus(feed = Build.VERSION.SDK_INT >= 33))
  val status: StateFlow<PhoneSpeechStatus> = _status.asStateFlow()

  val canFeed: Boolean get() = Build.VERSION.SDK_INT >= 33

  private val main = Handler(Looper.getMainLooper())
  private var app: Context? = null
  private var recognizer: SpeechRecognizer? = null
  private var record: AudioRecord? = null
  private var reader: Thread? = null
  @Volatile private var pipeOut: OutputStream? = null
  private var pipeIn: ParcelFileDescriptor? = null
  @Volatile private var running = false

  /** Switch between feed and direct; restarts the test when it is on. */
  fun setFeed(context: Context, feed: Boolean) {
    val wasOn = running
    if (wasOn) stop()
    _status.update { it.copy(feed = feed && canFeed) }
    if (wasOn) start(context)
  }

  /** Needs RECORD_AUDIO and BLUETOOTH_CONNECT granted. */
  fun start(context: Context) {
    if (running) return
    val ctx = context.applicationContext
    app = ctx
    _status.update { it.copy(error = null, partial = null, level = 0) }
    if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
      fail("no speech recognition service on this phone")
      return
    }
    val audio = ctx.getSystemService(AudioManager::class.java)
    val device = routeToHeadset(audio)
    if (device == null) {
      fail("no Bluetooth headset microphone found: are the glasses connected to the phone?")
      return
    }
    running = true
    _status.update { it.copy(on = true, mic = device.productName?.toString()) }
    Log.i(TAG, "phone speech: on, mic=${device.productName} type=${device.type} feed=${_status.value.feed}")
    if (_status.value.feed && !startRecording(device)) {
      Log.w(TAG, "phone speech: recording failed, the recognizer listens by itself")
      _status.update { it.copy(feed = false) }
    }
    recognizer = SpeechRecognizer.createSpeechRecognizer(ctx).apply { setRecognitionListener(listener) }
    listen()
  }

  fun stop() {
    val wasRunning = running
    running = false
    main.removeCallbacksAndMessages(null)
    try { recognizer?.destroy() } catch (e: Exception) { Log.w(TAG, "phone speech: destroy", e) }
    recognizer = null
    try { record?.stop() } catch (_: Exception) {}
    reader?.join(500)
    reader = null
    try { record?.release() } catch (_: Exception) {}
    record = null
    closePipe()
    app?.getSystemService(AudioManager::class.java)?.let { audio ->
      try {
        if (Build.VERSION.SDK_INT >= 31) {
          audio.clearCommunicationDevice()
        } else {
          @Suppress("DEPRECATION") audio.stopBluetoothSco()
          @Suppress("DEPRECATION") run { audio.isBluetoothScoOn = false }
        }
        audio.mode = AudioManager.MODE_NORMAL
      } catch (e: Exception) {
        Log.w(TAG, "phone speech: audio reset", e)
      }
    }
    if (wasRunning) Log.i(TAG, "phone speech: off")
    _status.update { it.copy(on = false, partial = null, level = 0) }
  }

  /** Makes the Bluetooth headset (the glasses) the phone's call microphone; null when there is none. */
  private fun routeToHeadset(audio: AudioManager): AudioDeviceInfo? {
    try {
      audio.mode = AudioManager.MODE_IN_COMMUNICATION
      if (Build.VERSION.SDK_INT >= 31) {
        val device =
            audio.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                ?: audio.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
        if (device == null) {
          audio.mode = AudioManager.MODE_NORMAL
          return null
        }
        if (!audio.setCommunicationDevice(device)) Log.w(TAG, "phone speech: setCommunicationDevice refused")
        return device
      }
      val device =
          audio.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
      if (device == null) {
        audio.mode = AudioManager.MODE_NORMAL
        return null
      }
      @Suppress("DEPRECATION")
      run {
        audio.startBluetoothSco()
        audio.isBluetoothScoOn = true
      }
      return device
    } catch (e: Exception) {
      Log.e(TAG, "phone speech: routing failed", e)
      return null
    }
  }

  @SuppressLint("MissingPermission")
  private fun startRecording(device: AudioDeviceInfo): Boolean {
    try {
      val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
      if (min <= 0) return false
      val rec =
          AudioRecord(
              MediaRecorder.AudioSource.VOICE_COMMUNICATION,
              RATE,
              AudioFormat.CHANNEL_IN_MONO,
              AudioFormat.ENCODING_PCM_16BIT,
              maxOf(min, RATE), // at least half a second
          )
      if (rec.state != AudioRecord.STATE_INITIALIZED) {
        rec.release()
        return false
      }
      rec.setPreferredDevice(device)
      rec.startRecording()
      record = rec
      reader =
          Thread({
                val buffer = ByteArray(3_200) // 100 ms
                var shownAt = 0L
                while (running) {
                  val n = rec.read(buffer, 0, buffer.size)
                  if (n <= 0) break
                  try {
                    pipeOut?.write(buffer, 0, n)
                  } catch (_: Exception) {
                    // The recognizer closed its end: the next listen() opens a new pipe.
                  }
                  val now = System.currentTimeMillis()
                  if (now - shownAt >= 200) {
                    shownAt = now
                    val level = loudness(buffer, n)
                    _status.update { it.copy(level = level) }
                  }
                }
              }, "phone-speech-mic")
              .also { it.start() }
      return true
    } catch (e: Exception) {
      Log.e(TAG, "phone speech: AudioRecord failed", e)
      return false
    }
  }

  /** Peak of 16-bit samples as 0..100. */
  private fun loudness(buffer: ByteArray, n: Int): Int {
    var peak = 0
    var i = 0
    while (i + 1 < n) {
      val sample = abs(((buffer[i + 1].toInt() shl 8) or (buffer[i].toInt() and 0xFF)).toShort().toInt())
      if (sample > peak) peak = sample
      i += 2
    }
    return (peak * 100 / 32_768).coerceIn(0, 100)
  }

  private fun closePipe() {
    try { pipeOut?.close() } catch (_: Exception) {}
    pipeOut = null
    try { pipeIn?.close() } catch (_: Exception) {}
    pipeIn = null
  }

  /** One phrase; [listener] calls it again after every result or error while the test is on. */
  private fun listen() {
    if (!running) return
    val ctx = app ?: return
    val intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, LANGUAGE)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
    if (_status.value.feed && Build.VERSION.SDK_INT >= 33) {
      try {
        closePipe()
        val pipe = ParcelFileDescriptor.createPipe()
        pipeIn = pipe[0]
        pipeOut = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
        intent
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, RATE)
      } catch (e: Exception) {
        Log.e(TAG, "phone speech: pipe failed", e)
      }
    }
    try {
      recognizer?.startListening(intent)
    } catch (e: Exception) {
      Log.e(TAG, "phone speech: startListening failed", e)
      fail("start: ${e.message}")
    }
  }

  private fun again(delayMs: Long) {
    if (running) main.postDelayed({ listen() }, delayMs)
  }

  private fun fail(message: String) {
    Log.e(TAG, "phone speech: $message")
    _status.update { it.copy(error = message) }
  }

  private val listener =
      object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
          Log.i(TAG, "phone speech: ready")
        }

        override fun onBeginningOfSpeech() {}

        override fun onRmsChanged(rmsdB: Float) {
          // Direct mode has no recording of its own: show the recognizer's level (about -2..10 dB).
          if (record == null) _status.update { it.copy(level = ((rmsdB + 2f) * 100f / 12f).toInt().coerceIn(0, 100)) }
        }

        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {}

        override fun onError(error: Int) {
          val quiet = error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
          Log.w(TAG, "phone speech: error ${errorName(error)}")
          if (quiet) {
            _status.update { it.copy(partial = null) }
            again(RESTART_MS)
            return
          }
          _status.update { it.copy(partial = null, error = errorName(error)) }
          val fatal =
              error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ||
                  error == 12 || // ERROR_LANGUAGE_NOT_SUPPORTED
                  error == 13 // ERROR_LANGUAGE_UNAVAILABLE
          if (fatal) stop() else again(ERROR_RESTART_MS)
        }

        override fun onResults(results: Bundle?) {
          val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
          val score = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)?.firstOrNull()
          val percent = if (score != null && score >= 0f) " (${(score * 100).toInt()}%)" else ""
          Log.i(TAG, "phone speech final$percent: $text")
          _status.update {
            it.copy(
                partial = null,
                error = null,
                lines = if (text.isBlank()) it.lines else (listOf(text + percent) + it.lines).take(LINES),
            )
          }
          again(RESTART_MS)
        }

        override fun onPartialResults(partialResults: Bundle?) {
          val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
          if (!text.isNullOrBlank()) _status.update { it.copy(partial = text) }
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
      }

  private fun errorName(code: Int): String =
      when (code) {
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "network timeout"
        SpeechRecognizer.ERROR_NETWORK -> "network"
        SpeechRecognizer.ERROR_AUDIO -> "audio"
        SpeechRecognizer.ERROR_SERVER -> "server"
        SpeechRecognizer.ERROR_CLIENT -> "client"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "no speech"
        SpeechRecognizer.ERROR_NO_MATCH -> "no match"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "recognizer busy"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "no microphone permission"
        10 -> "too many requests"
        11 -> "server disconnected"
        12 -> "language not supported"
        13 -> "language unavailable (download Russian for offline speech)"
        14 -> "cannot check support"
        15 -> "cannot listen to download events"
        else -> "error $code"
      }
}

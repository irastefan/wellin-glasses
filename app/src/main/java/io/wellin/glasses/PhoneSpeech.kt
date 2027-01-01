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

/** One heard phrase and, when it was sent, what the Wellin agent answered. */
data class PhoneSpeechLine(val id: Long, val text: String, val reply: String? = null)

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
    val lines: List<PhoneSpeechLine> = emptyList(),
    /** Which finished phrases go to the Wellin agent. */
    val agentMode: PhoneSpeech.AgentMode = PhoneSpeech.AgentMode.OFF,
    /** "Привет, Клод" opens the phone's voice assistant. */
    val wake: Boolean = false,
    val method: AssistantLauncher.Method = AssistantLauncher.Method.SHOW_ASSIST,
    /** Listening is put down while the assistant (or another app) uses the microphone. */
    val paused: Boolean = false,
    /** What the last try to open the assistant did. */
    val launchResult: String? = null,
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
 * [VoiceService] keeps it going with the phone locked. Call everything from the main thread.
 */
object PhoneSpeech {
  /** OFF: nothing is sent. WORD: only phrases that start with "Велин". ALL: every phrase. */
  enum class AgentMode { OFF, WORD, ALL }

  const val LANGUAGE = "ru-RU"
  /** "Велин, …" (however the recognizer spells it): the rest of the phrase goes to the agent. */
  private val AGENT_WORD = Regex("^\\s*([вб][еэ]лл?[иеэы]н[а-яё]*|wh?[ae]l+[ie]n[a-z]*|well\\s+in)[\\s,.!:—-]*", RegexOption.IGNORE_CASE)
  /** "Привет, Клод" / "Эй, Клод" / "Окей, Клод". */
  private val WAKE_PHRASE =
      Regex("(?<![а-яёa-z])(привет|эй|хей|окей|ок|hey|hi|ok)[\\s,.!]*(кло[дт][а-яё]*|клауд[а-яё]*|claude)", RegexOption.IGNORE_CASE)
  private const val WAKE_AGAIN_MS = 8_000L
  private const val PAUSE_FIRST_CHECK_MS = 10_000L
  private const val PAUSE_CHECK_MS = 3_000L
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
  /** Phrases go to the agent one at a time, in the order they were said. */
  private val agentQueue = java.util.concurrent.Executors.newSingleThreadExecutor()
  @Volatile private var conversationId: String? = null
  private var nextLineId = 0L

  fun nextAgentMode() {
    conversationId = null
    _status.update { it.copy(agentMode = AgentMode.values().let { all -> all[(it.agentMode.ordinal + 1) % all.size] }) }
  }

  fun setWake(on: Boolean) = _status.update { it.copy(wake = on) }

  fun nextMethod() {
    val all = AssistantLauncher.Method.values()
    _status.update { it.copy(method = all[(it.method.ordinal + 1) % all.size]) }
  }

  /**
   * Opens the assistant the chosen way. While it talks, this test lets go of the microphone and comes
   * back when no app is recording any more.
   */
  fun launchAssistant(context: Context) {
    val ctx = context.applicationContext
    val wasListening = running && !paused
    if (wasListening) pause()
    val result = AssistantLauncher.launch(ctx, _status.value.method)
    _status.update { it.copy(launchResult = "${it.method.label}: $result") }
    if (wasListening) main.postDelayed({ resumeWhenMicFree(0) }, PAUSE_FIRST_CHECK_MS)
  }

  @Volatile private var paused = false
  private var lastWakeAt = 0L

  /** A late answer to the last try (the system's reply to "show the assistant"). */
  fun noteLaunch(result: String) = _status.update { it.copy(launchResult = "${it.method.label}: $result") }

  private fun pause() {
    paused = true
    main.removeCallbacksAndMessages(null)
    releaseCapture()
    Log.i(TAG, "phone speech: paused for the assistant")
    _status.update { it.copy(paused = true, partial = null, level = 0) }
  }

  private fun resumeWhenMicFree(quietChecks: Int) {
    if (!running || !paused) return
    val ctx = app ?: return
    val busy =
        try {
          ctx.getSystemService(AudioManager::class.java).activeRecordingConfigurations.isNotEmpty()
        } catch (_: Exception) {
          false
        }
    if (busy || quietChecks < 1) {
      main.postDelayed({ resumeWhenMicFree(if (busy) 0 else quietChecks + 1) }, PAUSE_CHECK_MS)
      return
    }
    paused = false
    Log.i(TAG, "phone speech: microphone is free, listening again")
    _status.update { it.copy(paused = false) }
    if (!beginCapture(ctx)) stop()
  }

  /** A finished (or half-said) phrase: is it the wake phrase? Opens the assistant at most once per few seconds. */
  private fun wakeIfAsked(text: String): Boolean {
    if (!_status.value.wake || !WAKE_PHRASE.containsMatchIn(text)) return false
    val now = System.currentTimeMillis()
    if (now - lastWakeAt < WAKE_AGAIN_MS) return true
    lastWakeAt = now
    app?.let { launchAssistant(it) }
    return true
  }

  /**
   * What to send to the agent for this phrase under the current mode, or null. [heard] is every way
   * the recognizer could read the phrase, best first: "Велин" is not a word it knows, so the best
   * reading often has "Белин" or worse, and a later one may have it right.
   */
  private fun forAgent(heard: List<String>): String? =
      when (_status.value.agentMode) {
        AgentMode.OFF -> null
        AgentMode.ALL -> heard.firstOrNull()
        AgentMode.WORD ->
            heard.firstNotNullOfOrNull { text ->
              AGENT_WORD.find(text)?.let { text.substring(it.range.last + 1).trim() }?.takeIf { it.isNotEmpty() }
            }
      }

  private fun sendToAgent(lineId: Long, phrase: String) {
    setReply(lineId, "…")
    agentQueue.execute {
      val token = GlassesConfig.accessToken
      val reply =
          if (token == null) AgentClient.Reply(false, "sign in first")
          else
              try {
                AgentClient.send(GlassesConfig.apiBaseUrl, token, phrase, conversationId)
              } catch (e: Exception) {
                AgentClient.Reply(false, e.javaClass.simpleName + ": " + (e.message ?: ""))
              }
      if (reply.conversationId != null) conversationId = reply.conversationId
      Log.i(TAG, "phone speech → agent: ok=${reply.ok} waiting=${reply.waiting} ${reply.text.take(120)}")
      setReply(
          lineId,
          when {
            !reply.ok -> "✗ ${reply.text}"
            reply.waiting -> "⏸ " + reply.text.ifBlank { "" }
            else -> "✓ ${reply.text}"
          })
    }
  }

  private fun setReply(lineId: Long, reply: String) {
    _status.update { s -> s.copy(lines = s.lines.map { if (it.id == lineId) it.copy(reply = reply) else it }) }
  }
  @Volatile private var running = false

  /** Switch between feed and direct; restarts the test when it is on. */
  fun setFeed(context: Context, feed: Boolean) {
    val listening = running && !paused
    if (listening) {
      main.removeCallbacksAndMessages(null)
      releaseCapture()
    }
    _status.update { it.copy(feed = feed && canFeed, partial = null, level = 0) }
    if (listening && !beginCapture(context.applicationContext)) stop()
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
    paused = false
    running = true
    if (!beginCapture(ctx)) {
      running = false
      return
    }
    _status.update { it.copy(on = true, paused = false) }
  }

  /** Routes the glasses' microphone, starts recording (feed) and the recognizer. False: no headset. */
  private fun beginCapture(ctx: Context): Boolean {
    val audio = ctx.getSystemService(AudioManager::class.java)
    val device = routeToHeadset(audio)
    if (device == null) {
      fail("no Bluetooth headset microphone found: are the glasses connected to the phone?")
      return false
    }
    _status.update { it.copy(mic = device.productName?.toString()) }
    Log.i(TAG, "phone speech: on, mic=${device.productName} type=${device.type} feed=${_status.value.feed}")
    if (_status.value.feed && !startRecording(device)) {
      Log.w(TAG, "phone speech: recording failed, the recognizer listens by itself")
      _status.update { it.copy(feed = false) }
    }
    recognizer = SpeechRecognizer.createSpeechRecognizer(ctx).apply { setRecognitionListener(listener) }
    listen()
    return true
  }

  fun stop() {
    val wasRunning = running
    running = false
    paused = false
    main.removeCallbacksAndMessages(null)
    releaseCapture()
    if (wasRunning) Log.i(TAG, "phone speech: off")
    _status.update { it.copy(on = false, paused = false, partial = null, level = 0) }
  }

  /** Lets go of the recognizer, the recording and the Bluetooth microphone. */
  private fun releaseCapture() {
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
                while (running && !paused) {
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
    if (!running || paused) return
    val ctx = app ?: return
    val intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, LANGUAGE)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
    // Words the recognizer should expect (Android 13+; a service may ignore it).
    if (Build.VERSION.SDK_INT >= 33) {
      intent.putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, arrayListOf("Велин", "Клод"))
    }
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
    if (running && !paused) main.postDelayed({ listen() }, delayMs)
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
          val heard = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty().filter { it.isNotBlank() }
          val text = heard.firstOrNull().orEmpty()
          val score = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)?.firstOrNull()
          val percent = if (score != null && score >= 0f) " (${(score * 100).toInt()}%)" else ""
          Log.i(TAG, "phone speech final$percent: $text" + if (heard.size > 1) " | also: " + heard.drop(1).joinToString(" | ") else "")
          val id = nextLineId++
          _status.update {
            it.copy(
                partial = null,
                error = null,
                lines = if (text.isBlank()) it.lines else (listOf(PhoneSpeechLine(id, text + percent)) + it.lines).take(LINES),
            )
          }
          if (text.isNotBlank() && heard.none { wakeIfAsked(it) }) forAgent(heard)?.let { sendToAgent(id, it) }
          again(RESTART_MS)
        }

        override fun onPartialResults(partialResults: Bundle?) {
          val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
          if (text.isNullOrBlank()) return
          _status.update { it.copy(partial = text) }
          wakeIfAsked(text)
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

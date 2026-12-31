package io.wellin.glasses

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.types.PermissionStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.meta.wearable.dat.core.types.Permission as DatPermission

/**
 * The one screen: the Wellin account, "Connect glasses", the Vision switch, "Take photo", and a test
 * photo from the gallery. Everything goes to the same backend as the main app
 * (POST /v1/connector/glasses/frame), and the connector's glasses_look shows it to Claude / ChatGPT.
 */
class MainActivity : ComponentActivity() {

  private lateinit var account: TextView
  private lateinit var signIn: Button
  private lateinit var signOut: Button
  private lateinit var adminNote: TextView
  private lateinit var state: TypeLine
  private lateinit var glasses: GlassesView
  private lateinit var photoFrame: HudFrame
  /** lastFrameSentAt already flashed on the glasses (-1 = first render, no flash). */
  private var flashedFrameAt: Long? = -1L
  private lateinit var times: TextView
  private lateinit var photo: ImageView
  private var shownPhoto: ByteArray? = null
  private lateinit var stopped: TextView
  private lateinit var error: TextView
  private lateinit var connect: Button
  private lateinit var vision: Switch
  private lateinit var shoot: Button
  private lateinit var upload: Button
  private lateinit var previewFrame: HudFrame
  private lateinit var previewImage: ImageView
  private lateinit var previewWait: TextView
  private lateinit var previewToggle: Button
  private lateinit var cameraShot: Button
  private lateinit var recordButton: Button
  private lateinit var remove: Button
  private lateinit var speechToggle: Button
  private lateinit var speechStatus: TextView
  private lateinit var speechPartial: TextView
  private lateinit var speechLog: TextView
  private lateinit var speechError: TextView
  private lateinit var phoneToggle: Button
  private lateinit var phoneMode: Button
  private lateinit var phoneAgent: Button
  private lateinit var assistantWake: Button
  private lateinit var assistantMethod: Button
  private lateinit var assistantOverlay: Button
  private lateinit var assistantInfo: TextView
  private val assistantName: String by lazy { AssistantLauncher.assistantPackage(this) ?: "?" }
  private lateinit var phoneStatus: TextView
  private lateinit var phonePartial: TextView
  private lateinit var phoneLog: TextView
  private lateinit var phoneError: TextView
  /** The DAT microphone-permission check or screen is running. */
  private var micInFlight = false

  private var me: Session.Me? = null
  /** Connect was pressed and is waiting for Meta AI registration. */
  private var connecting = false
  /** The DAT camera-permission check or screen is running: never start a second one. */
  private var permissionInFlight = false
  private var updatingSwitch = false

  private val login = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { checkSession() }

  private val androidPermissions =
      registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted[Manifest.permission.BLUETOOTH_CONNECT] == false) {
          connecting = false
          toast(R.string.connect_error)
        } else {
          continueConnect()
        }
      }

  private val cameraPermission =
      registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val ok =
            Wearables.RequestPermissionContract().parseResult(result.resultCode, result.data).fold(
                onSuccess = { it == PermissionStatus.Granted },
                onFailure = { e, _ ->
                  GlassesState.update { it.copy(lastError = "camera permission: ${e.description}") }
                  false
                },
            )
        GlassesState.update { it.copy(cameraPermission = if (ok) "granted" else "denied") }
        connecting = false
        permissionInFlight = false
        render(GlassesState.status.value)
      }

  private val phoneMicPermission =
      registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted.values.all { it }) VoiceService.start(this) else toast(R.string.phone_speech_denied)
      }

  private val micPermission =
      registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val ok =
            Wearables.RequestPermissionContract().parseResult(result.resultCode, result.data).fold(
                onSuccess = { it == PermissionStatus.Granted },
                onFailure = { e, _ ->
                  GlassesState.update { it.copy(speechError = "microphone permission: ${e.description}") }
                  false
                },
            )
        micInFlight = false
        if (ok) GlassesVisionService.speech(this, true) else toast(R.string.speech_mic_denied)
      }

  private val pickPhoto =
      registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
          val ok =
              withContext(Dispatchers.IO) {
                val token = Session.token ?: return@withContext false
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@withContext false
                val jpeg = runCatching { FrameJpeg.fromImageBytes(bytes) }.getOrNull() ?: return@withContext false
                val sent = FrameUploader.upload(BuildConfig.API_BASE_URL, token, jpeg, timeoutMs = 20_000) is FrameUploader.Result.Ok
                if (sent) GlassesState.update { it.copy(lastFrameSentAt = System.currentTimeMillis(), lastPhoto = jpeg) }
                sent
              }
          toast(if (ok) R.string.test_uploaded else R.string.test_upload_error)
        }
      }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    Session.load(this)
    setContentView(buildLayout())
    if (hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) GlassesState.ensureInitialized(this)
    handleMetaIntent(intent)

    lifecycleScope.launch {
      repeatOnLifecycle(Lifecycle.State.STARTED) {
        launch { GlassesState.status.collect { s -> render(s); maybeContinueAfterRegistration(s) } }
        launch { GlassesPreview.frame.collect { bmp -> showPreview(bmp) } }
        launch { PhoneSpeech.status.collect { renderPhoneSpeech(it) } }
        // "5 s ago" and the recording time keep counting.
        launch { while (true) { delay(1_000); render(GlassesState.status.value) } }
      }
    }
    checkSession()
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    // Meta AI comes back here (wellinglasses://…) after registration / a permission request.
    handleMetaIntent(intent)
  }

  // MARK: - account

  private fun checkSession() {
    lifecycleScope.launch {
      val result = withContext(Dispatchers.IO) { Session.check(this@MainActivity) }
      me =
          when (result) {
            is Session.Check.Ok -> result.me
            is Session.Check.SignedOut -> null
            is Session.Check.Offline -> me
          }
      if (result is Session.Check.Offline) Log.w(TAG, "session check: ${result.message}")
      render(GlassesState.status.value)
    }
  }

  private fun signOut() {
    if (GlassesState.status.value.visionOn) GlassesVisionService.stop(this, "user")
    Session.clear(this)
    me = null
    render(GlassesState.status.value)
  }

  // MARK: - connect: Android permissions → DAT init → Meta AI registration → DAT camera permission

  private fun connect() {
    connecting = true
    val missing = mutableListOf<String>()
    if (!hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) missing += Manifest.permission.BLUETOOTH_CONNECT
    if (Build.VERSION.SDK_INT >= 33 && !hasPermission(Manifest.permission.POST_NOTIFICATIONS)) missing += Manifest.permission.POST_NOTIFICATIONS
    if (missing.isNotEmpty()) androidPermissions.launch(missing.toTypedArray()) else continueConnect()
  }

  private fun continueConnect() {
    if (!GlassesState.ensureInitialized(this)) {
      connecting = false
      toast(R.string.connect_error)
      return
    }
    if (!GlassesState.isRegistered) {
      Log.i(TAG, "starting Meta AI registration")
      Wearables.startRegistration(this)
      return // continues in maybeContinueAfterRegistration
    }
    requestCameraPermission()
  }

  /** After a restart the DAT camera permission is "unknown": read it quietly so "Connect glasses" hides itself. */
  private var permissionChecked = false

  private fun maybeContinueAfterRegistration(s: GlassesStatus) {
    if (!connecting && !permissionChecked && s.registration == "registered" && s.cameraPermission == "unknown") {
      permissionChecked = true
      lifecycleScope.launch {
        val granted = Wearables.checkPermissionStatus(DatPermission.CAMERA).fold(onSuccess = { it == PermissionStatus.Granted }, onFailure = { _, _ -> false })
        if (granted) GlassesState.update { it.copy(cameraPermission = "granted") }
      }
    }
    if (connecting && s.registration == "registered" && s.cameraPermission != "granted") {
      connecting = false
      requestCameraPermission()
    }
  }

  private fun requestCameraPermission() {
    if (permissionInFlight) return
    permissionInFlight = true
    connecting = false
    lifecycleScope.launch {
      val granted =
          Wearables.checkPermissionStatus(DatPermission.CAMERA).fold(
              onSuccess = { it == PermissionStatus.Granted },
              onFailure = { e, _ ->
                Log.e(TAG, "checkPermissionStatus failed: ${e.description}")
                false
              },
          )
      if (granted) {
        permissionInFlight = false
        GlassesState.update { it.copy(cameraPermission = "granted") }
        return@launch
      }
      Log.i(TAG, "asking Meta AI for the camera permission")
      cameraPermission.launch(Wearables.RequestPermissionContract().createIntent(this@MainActivity, DatPermission.CAMERA))
    }
  }

  private fun handleMetaIntent(intent: Intent?) {
    if (intent == null || !GlassesState.status.value.initialized) return
    Wearables.handleIntent(intent) { request ->
      request.continueRegistration(this).onFailure { e, _ -> Log.e(TAG, "continueRegistration failed: ${e.description}") }
    }
  }

  // MARK: - vision

  private fun setVision(on: Boolean) {
    if (!on) {
      GlassesVisionService.stop(this, "user")
      return
    }
    if (Session.token == null) {
      toast(R.string.start_error)
      render(GlassesState.status.value)
      return
    }
    GlassesVisionService.start(this)
  }

  // MARK: - camera

  private fun setPreview(on: Boolean) {
    if (on && Session.token == null) {
      toast(R.string.start_error)
      return
    }
    GlassesVisionService.preview(this, on)
  }

  private fun showPreview(bmp: android.graphics.Bitmap?) {
    if (!::previewImage.isInitialized) return
    previewImage.setImageBitmap(bmp)
    previewImage.visibility = if (bmp == null) View.GONE else View.VISIBLE
  }

  // MARK: - speech test on the phone (the glasses are the Bluetooth microphone)

  private fun setPhoneSpeech(on: Boolean) {
    if (!on) {
      VoiceService.stop(this)
      return
    }
    val needed =
        buildList {
          add(Manifest.permission.RECORD_AUDIO)
          if (Build.VERSION.SDK_INT >= 31) add(Manifest.permission.BLUETOOTH_CONNECT)
        }.filterNot { hasPermission(it) }
    if (needed.isEmpty()) VoiceService.start(this) else phoneMicPermission.launch(needed.toTypedArray())
  }

  private fun renderPhoneSpeech(p: PhoneSpeechStatus) {
    phoneToggle.text = (if (p.on) "■  " else "▶  ") + getString(if (p.on) R.string.speech_stop else R.string.speech_start)
    phoneMode.text = getString(if (p.feed) R.string.phone_speech_mode_feed else R.string.phone_speech_mode_direct)
    phoneMode.visibility = if (PhoneSpeech.canFeed) View.VISIBLE else View.GONE
    phoneStatus.visibility = if (p.on && !p.paused) View.VISIBLE else View.GONE
    phoneStatus.text =
        getString(R.string.phone_speech_mic, p.mic ?: "?") + " · " +
            getString(R.string.speech_language, PhoneSpeech.LANGUAGE) + "\n" +
            getString(R.string.phone_speech_level, "█".repeat(p.level / 10).padEnd(10, '░'))
    phonePartial.text = p.partial?.let { "… $it" }.orEmpty()
    phonePartial.visibility = if (p.on && !p.partial.isNullOrEmpty()) View.VISIBLE else View.GONE
    phoneAgent.text =
        getString(
            when (p.agentMode) {
              PhoneSpeech.AgentMode.OFF -> R.string.phone_speech_agent_off
              PhoneSpeech.AgentMode.WORD -> R.string.phone_speech_agent_word
              PhoneSpeech.AgentMode.ALL -> R.string.phone_speech_agent_on
            })
    assistantWake.text = getString(if (p.wake) R.string.assistant_wake_on else R.string.assistant_wake_off)
    assistantMethod.text = getString(R.string.assistant_method, p.method.label)
    assistantOverlay.visibility = if (android.provider.Settings.canDrawOverlays(this)) View.GONE else View.VISIBLE
    assistantInfo.text =
        getString(R.string.assistant_app, assistantName) +
            (if (p.paused) "\n" + getString(R.string.assistant_paused) else "") +
            (p.launchResult?.let { "\n$it" } ?: "")
    phoneLog.text =
        if (p.lines.isEmpty()) getString(R.string.speech_empty)
        else
            p.lines.joinToString("\n") { line ->
              val reply =
                  when {
                    line.reply == null -> ""
                    line.reply.startsWith("⏸") -> "\n   " + line.reply.trim() + " " + getString(R.string.phone_speech_agent_waiting)
                    else -> "\n   " + line.reply
                  }
              "> ${line.text}$reply"
            }
    phoneLog.visibility = if (p.on || p.lines.isNotEmpty()) View.VISIBLE else View.GONE
    phoneError.text = p.error.orEmpty()
    phoneError.visibility = if (p.error.isNullOrEmpty()) View.GONE else View.VISIBLE
  }

  // MARK: - speech test

  /** On: the DAT microphone permission (asked in Meta AI, only from this tap), then the service listens. */
  private fun setSpeech(on: Boolean) {
    if (!on) {
      GlassesVisionService.speech(this, false)
      return
    }
    if (micInFlight) return
    if (!GlassesState.ensureInitialized(this)) {
      toast(R.string.connect_error)
      return
    }
    micInFlight = true
    lifecycleScope.launch {
      val granted =
          Wearables.checkPermissionStatus(DatPermission.MICROPHONE).fold(
              onSuccess = { it == PermissionStatus.Granted },
              onFailure = { e, _ ->
                Log.e(TAG, "checkPermissionStatus(microphone) failed: ${e.description}")
                false
              },
          )
      if (granted) {
        micInFlight = false
        GlassesVisionService.speech(this@MainActivity, true)
        return@launch
      }
      Log.i(TAG, "asking Meta AI for the microphone permission")
      micPermission.launch(Wearables.RequestPermissionContract().createIntent(this@MainActivity, DatPermission.MICROPHONE))
    }
  }

  // MARK: - screen

  private fun render(s: GlassesStatus) {
    if (!::state.isInitialized) return
    val signedIn = Session.token != null
    account.text =
        when {
          !signedIn -> getString(R.string.account_signed_out)
          me != null -> getString(R.string.account_signed_in, me!!.email)
          else -> getString(R.string.account_checking)
        }
    signIn.visibility = if (signedIn) View.GONE else View.VISIBLE
    signOut.visibility = if (signedIn) View.VISIBLE else View.GONE
    adminNote.visibility = if (me != null && !me!!.isAdmin) View.VISIBLE else View.GONE

    val registered = s.registration == "registered"
    val ready = signedIn && registered && s.cameraPermission != "denied"
    state.type(
        getString(
            when {
              s.visionOn && s.capturing -> R.string.state_capturing
              s.visionOn && s.sessionState == "started" -> R.string.state_ready
              s.visionOn -> R.string.state_starting
              !registered -> R.string.state_not_registered
              s.glassesConnected -> R.string.state_connected
              else -> R.string.state_not_connected
            }))
    glasses.mode =
        when {
          !signedIn || !registered -> GlassesView.Mode.OFFLINE
          s.capturing -> GlassesView.Mode.SNAP
          s.visionOn && s.sessionState == "started" -> GlassesView.Mode.SCAN
          s.visionOn -> GlassesView.Mode.BOOT
          s.glassesConnected -> GlassesView.Mode.LINKED
          else -> GlassesView.Mode.SLEEP
        }
    if (flashedFrameAt != -1L && s.lastFrameSentAt != null && s.lastFrameSentAt != flashedFrameAt) glasses.flash()
    flashedFrameAt = s.lastFrameSentAt
    val now = System.currentTimeMillis()
    times.text =
        getString(R.string.last_frame, ago(s.lastFrameSentAt, now)) +
            (s.lastLookAt?.let { " · " + getString(R.string.last_look, ago(it, now)) } ?: "")
    // The last photo, decoded only when it changes.
    if (s.lastPhoto !== shownPhoto) {
      shownPhoto = s.lastPhoto
      val bitmap = s.lastPhoto?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
      photo.setImageBitmap(bitmap)
      photoFrame.visibility = if (bitmap == null) View.GONE else View.VISIBLE
      if (bitmap != null) photoFrame.reveal()
    }
    val stopText =
        if (!s.visionOn && s.stopReason != null && s.stopReason != "user")
            getString(
                when (s.stopReason) {
                  "idle" -> R.string.stopped_idle
                  "auth" -> R.string.stopped_auth
                  else -> R.string.stopped_error
                })
        else ""
    stopped.text = stopText
    stopped.visibility = if (stopText.isEmpty()) View.GONE else View.VISIBLE
    error.text = s.lastError.orEmpty()
    error.visibility = if (s.lastError.isNullOrEmpty()) View.GONE else View.VISIBLE

    connect.visibility = if (!registered || s.cameraPermission != "granted") View.VISIBLE else View.GONE
    updatingSwitch = true
    vision.isChecked = s.visionOn
    vision.isEnabled = ready || s.visionOn
    updatingSwitch = false
    shoot.visibility = if (s.visionOn) View.VISIBLE else View.GONE
    shoot.isEnabled = s.visionOn && s.sessionState == "started" && !s.capturing
    upload.isEnabled = signedIn

    val streaming = s.previewOn && s.streamState == "streaming"
    previewFrame.visibility = if (s.previewOn) View.VISIBLE else View.GONE
    previewWait.visibility = if (s.previewOn && GlassesPreview.frame.value == null) View.VISIBLE else View.GONE
    previewWait.text = getString(if (s.sessionState == "started") R.string.camera_preview_starting else R.string.state_starting)
    previewToggle.text = (if (s.previewOn) "■  " else "▶  ") + getString(if (s.previewOn) R.string.camera_preview_stop else R.string.camera_preview_start)
    previewToggle.isEnabled = s.previewOn || ready
    cameraShot.visibility = if (s.previewOn) View.VISIBLE else View.GONE
    cameraShot.isEnabled = streaming && !s.capturing
    recordButton.visibility = if (s.previewOn) View.VISIBLE else View.GONE
    recordButton.isEnabled = streaming
    val rec = s.recordingSince
    recordButton.text =
        if (rec != null) {
          val sec = ((now - rec) / 1000).coerceAtLeast(0)
          "■  " + getString(R.string.camera_record_stop, String.format(java.util.Locale.US, "%02d:%02d", sec / 60, sec % 60))
        } else "●  " + getString(R.string.camera_record_start)
    remove.isEnabled = signedIn

    speechToggle.text = (if (s.speechOn) "■  " else "▶  ") + getString(if (s.speechOn) R.string.speech_stop else R.string.speech_start)
    speechToggle.isEnabled = s.speechOn || registered
    speechStatus.visibility = if (s.speechOn) View.VISIBLE else View.GONE
    speechStatus.text =
        getString(
            when {
              s.sessionState != "started" -> R.string.state_starting
              s.speechState == "started" -> R.string.speech_listening
              else -> R.string.speech_starting
            }) + " · " + getString(R.string.speech_language, s.speechLocale ?: "?")
    speechPartial.text = s.speechPartial?.let { "… $it" }.orEmpty()
    speechPartial.visibility = if (s.speechOn && !s.speechPartial.isNullOrEmpty()) View.VISIBLE else View.GONE
    speechLog.text = if (s.speechLines.isEmpty()) getString(R.string.speech_empty) else s.speechLines.joinToString("\n") { "> $it" }
    speechLog.visibility = if (s.speechOn || s.speechLines.isNotEmpty()) View.VISIBLE else View.GONE
    speechError.text = s.speechError.orEmpty()
    speechError.visibility = if (s.speechError.isNullOrEmpty()) View.GONE else View.VISIBLE
  }

  private fun ago(at: Long?, now: Long): String {
    if (at == null) return getString(R.string.never)
    val sec = ((now - at) / 1000).coerceAtLeast(0)
    return if (sec < 60) getString(R.string.seconds_ago, sec.toInt()) else getString(R.string.minutes_ago, (sec / 60).toInt())
  }

  // Wellin's dark palette (smart-food-plan shared/theme/tokens.ts), terminal style.
  private object Ui {
    const val BG = 0xFF0D1117.toInt()
    const val CARD = 0xF011161D.toInt()
    const val LINE = 0x17FFFFFF
    const val TEXT = 0xFFE8EEF5.toInt()
    const val MUTED = 0xFF8A97A8.toInt()
    const val FAINT = 0xFF5D6B7D.toInt()
    const val GREEN = 0xFF12B483.toInt()
    const val GREEN_BRIGHT = 0xFF3DDC97.toInt()
    const val GREEN_DEEP = 0xFF0E8F6A.toInt()
    const val GREEN_INK = 0xFF063B2E.toInt()
    const val ROSE = 0xFFC98AA4.toInt()
    const val AMBER = 0xFFE3B341.toInt()
    val MONO: Typeface = Typeface.MONOSPACE
    val MONO_BOLD: Typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
  }

  private fun buildLayout(): View {
    window.statusBarColor = Ui.BG
    window.navigationBarColor = Ui.BG
    val root = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(16), dp(16), dp(16), dp(28))
    }

    fun rounded(fill: Int, radius: Int, stroke: Int? = null) =
        GradientDrawable().apply {
          setColor(fill)
          cornerRadius = dp(radius).toFloat()
          stroke?.let { setStroke(dp(1), it) }
        }
    fun lp(top: Int = 0) =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) }
    fun LinearLayout.text(size: Float, color: Int = Ui.TEXT, bold: Boolean = false, top: Int = 0, mono: Boolean = true) =
        TextView(this@MainActivity).apply {
          textSize = size
          setTextColor(color)
          setLineSpacing(0f, 1.2f)
          typeface = if (mono) (if (bold) Ui.MONO_BOLD else Ui.MONO) else Typeface.DEFAULT
        }.also { addView(it, lp(top)) }
    /** A terminal window: a title bar with three dots and a file name, then the body. */
    fun card(file: String): LinearLayout {
      val frame = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(Ui.CARD, 18, Ui.LINE)
        clipToOutline = true
      }
      LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(0x0DFFFFFF)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        for (c in intArrayOf(Ui.ROSE, Ui.AMBER, Ui.GREEN)) {
          addView(View(this@MainActivity).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(c) } },
              LinearLayout.LayoutParams(dp(9), dp(9)).apply { marginEnd = dp(6) })
        }
        addView(TextView(this@MainActivity).apply {
          text = file
          textSize = 11f
          typeface = Ui.MONO
          setTextColor(Ui.FAINT)
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
      }.also { frame.addView(it, lp()) }
      val body = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(14), dp(18), dp(18))
      }
      frame.addView(body, lp())
      root.addView(frame, lp(top = 14))
      return body
    }
    /** Filled green with a green glow (main action) or outlined (secondary); [danger] = rose. */
    fun LinearLayout.button(label: Int, filled: Boolean = false, danger: Boolean = false, onClick: () -> Unit) =
        Button(this@MainActivity).apply {
          text = (if (filled) "▶  " else "›  ") + getString(label)
          isAllCaps = false
          textSize = 14f
          typeface = Ui.MONO_BOLD
          stateListAnimator = null
          minHeight = dp(50)
          setTextColor(
              ColorStateList(
                  arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                  intArrayOf(Ui.FAINT, if (filled) Ui.GREEN_INK else if (danger) Ui.ROSE else Ui.GREEN_BRIGHT)))
          val shape =
              if (filled) rounded(Ui.GREEN, 12)
              else rounded(Color.TRANSPARENT, 12, if (danger) 0x55C98AA4 else 0x663DDC97)
          background = RippleDrawable(ColorStateList.valueOf(0x553DDC97), shape, rounded(Color.WHITE, 12))
          if (filled) {
            elevation = dp(8).toFloat()
            outlineSpotShadowColor = Ui.GREEN_BRIGHT
            outlineAmbientShadowColor = Ui.GREEN_BRIGHT
          }
          setOnClickListener { onClick() }
        }.also { addView(it, lp(top = 12)) }

    // Hero: a terminal prompt, the animated glasses, the name with a little glitch.
    LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      background =
          GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xFF0B3A2D.toInt(), 0xFF08221B.toInt(), 0xFF0D1117.toInt())).apply {
            cornerRadius = dp(22).toFloat()
            setStroke(dp(1), 0x553DDC97)
          }
      setPadding(dp(18), dp(16), dp(18), dp(20))
      TypeLine(this@MainActivity, prefix = "").apply {
        textSize = 12f
        typeface = Ui.MONO
        setTextColor(Ui.GREEN)
        type("wellin@glasses:~$ ./vision --look")
      }.also { addView(it, lp()) }
      glasses = GlassesView(this@MainActivity).also {
        addView(it, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(180)).apply { topMargin = dp(6) })
      }
      val title = text(26f, color = Color.WHITE, bold = true).apply {
        setText(R.string.app_name)
        gravity = Gravity.CENTER_HORIZONTAL
        setShadowLayer(dp(10).toFloat(), 0f, 0f, 0xAA3DDC97.toInt())
      }
      glitch(title)
      text(11f, color = Ui.GREEN_BRIGHT, top = 2).apply {
        setText(R.string.brand_eyebrow)
        gravity = Gravity.CENTER_HORIZONTAL
        letterSpacing = 0.3f
      }
      text(12.5f, color = 0xB3E8FFF5.toInt(), top = 14).apply { text = "/* " + getString(R.string.intro) + " */" }
    }.also { root.addView(it, lp()) }

    // Account
    card("account.kt").apply {
      text(12f, color = Ui.MUTED, bold = true).apply { text = "// " + getString(R.string.account_title) }
      account = text(15f, top = 6)
      adminNote = text(13f, color = Ui.ROSE, top = 8).apply { setText(R.string.admin_only) }
      signIn = button(R.string.sign_in, filled = true) { login.launch(Intent(this@MainActivity, LoginActivity::class.java)) }
      signOut = button(R.string.sign_out, danger = true) { signOut() }
    }

    // Vision
    card("vision.kt").apply {
      text(17f, color = Ui.GREEN_BRIGHT, bold = true).setText(R.string.vision_title)
      text(12.5f, color = Ui.MUTED, top = 6).apply { text = "// " + getString(R.string.vision_hint) }
      state = TypeLine(this@MainActivity).apply {
        textSize = 14.5f
        typeface = Ui.MONO_BOLD
        setTextColor(Ui.GREEN_BRIGHT)
        setLineSpacing(0f, 1.2f)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = rounded(0xFF0A0F14.toInt(), 10, 0x333DDC97)
      }.also { addView(it, lp(top = 14)) }
      times = text(12f, color = Ui.MUTED, top = 8)
      vision = Switch(this@MainActivity).apply {
        setText(R.string.vision_switch)
        textSize = 16f
        typeface = Ui.MONO_BOLD
        setTextColor(Ui.TEXT)
        thumbTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(Ui.GREEN_BRIGHT, Ui.MUTED))
        trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(Ui.GREEN_DEEP, Ui.FAINT))
        setPadding(dp(16), dp(10), dp(12), dp(10))
        background = rounded(0x0AFFFFFF, 12, Ui.LINE)
        setOnCheckedChangeListener { _, on -> if (!updatingSwitch) setVision(on) }
      }.also { addView(it, lp(top = 14)) }
      shoot = button(R.string.shoot, filled = true) { GlassesVisionService.shoot(this@MainActivity) }
      connect = button(R.string.connect) { connect() }
      photoFrame = HudFrame(this@MainActivity).apply { visibility = View.GONE }.also { addView(it, lp(top = 14)) }
      photo = ImageView(this@MainActivity).apply {
        adjustViewBounds = true
        scaleType = ImageView.ScaleType.FIT_CENTER
        contentDescription = getString(R.string.last_photo_description)
        clipToOutline = true
        background = rounded(Ui.BG, 14)
      }.also { photoFrame.addView(it, android.widget.FrameLayout.LayoutParams(android.widget.FrameLayout.LayoutParams.MATCH_PARENT, android.widget.FrameLayout.LayoutParams.WRAP_CONTENT)) }
      stopped = text(13f, color = Ui.ROSE, top = 10)
      error = text(11.5f, color = Ui.FAINT, top = 6)
    }

    // Camera: live preview, photo and video to the gallery (as in Meta's CameraAccess sample)
    card("camera.kt").apply {
      text(17f, color = Ui.GREEN_BRIGHT, bold = true).setText(R.string.camera_title)
      text(12.5f, color = Ui.MUTED, top = 6).apply { text = "// " + getString(R.string.camera_hint) }
      previewFrame = HudFrame(this@MainActivity).apply { visibility = View.GONE }.also { addView(it, lp(top = 14)) }
      val previewBox = FrameLayout(this@MainActivity).apply {
        minimumHeight = dp(200)
        background = rounded(0xFF05080B.toInt(), 14)
        clipToOutline = true
      }
      previewFrame.addView(previewBox, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
      previewImage = ImageView(this@MainActivity).apply {
        adjustViewBounds = true
        scaleType = ImageView.ScaleType.FIT_CENTER
        contentDescription = getString(R.string.camera_preview_description)
        visibility = View.GONE
      }.also { previewBox.addView(it, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT)) }
      previewWait = TextView(this@MainActivity).apply {
        textSize = 12.5f
        typeface = Ui.MONO
        setTextColor(Ui.GREEN_BRIGHT)
        gravity = Gravity.CENTER
      }.also { previewBox.addView(it, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(200))) }
      previewToggle = button(R.string.camera_preview_start, filled = true) { setPreview(!GlassesState.status.value.previewOn) }
      cameraShot = button(R.string.camera_photo) { GlassesVisionService.cameraPhoto(this@MainActivity) }
      recordButton = button(R.string.camera_record_start, danger = true) { GlassesVisionService.record(this@MainActivity) }
    }

    // Speech test: what the glasses' own speech recognition hears, as text
    card("speech.kt").apply {
      text(17f, color = Ui.GREEN_BRIGHT, bold = true).setText(R.string.speech_title)
      text(12.5f, color = Ui.MUTED, top = 6).apply { text = "// " + getString(R.string.speech_hint) }
      speechToggle = button(R.string.speech_start, filled = true) { setSpeech(!GlassesState.status.value.speechOn) }
      speechStatus = text(12f, color = Ui.MUTED, top = 12)
      speechPartial = text(14f, color = Ui.AMBER, top = 10)
      speechLog = text(14.5f, color = Ui.TEXT, top = 10).apply {
        setTextIsSelectable(true)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = rounded(0xFF0A0F14.toInt(), 10, 0x333DDC97)
      }
      speechError = text(11.5f, color = Ui.ROSE, top = 6)
    }

    // Speech test on the phone: the glasses' microphone over Bluetooth, Android's recognizer (Russian)
    card("phone_speech.kt").apply {
      text(17f, color = Ui.GREEN_BRIGHT, bold = true).setText(R.string.phone_speech_title)
      text(12.5f, color = Ui.MUTED, top = 6).apply { text = "// " + getString(R.string.phone_speech_hint) }
      phoneToggle = button(R.string.speech_start, filled = true) { setPhoneSpeech(!PhoneSpeech.status.value.on) }
      phoneMode = button(R.string.phone_speech_mode_feed, filled = false) {
        PhoneSpeech.setFeed(this@MainActivity, !PhoneSpeech.status.value.feed)
      }
      phoneAgent = button(R.string.phone_speech_agent_off, filled = false) {
        PhoneSpeech.nextAgentMode()
      }
      phoneStatus = text(12f, color = Ui.MUTED, top = 12)
      phonePartial = text(14f, color = Ui.AMBER, top = 10)
      phoneLog = text(14.5f, color = Ui.TEXT, top = 10).apply {
        setTextIsSelectable(true)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = rounded(0xFF0A0F14.toInt(), 10, 0x333DDC97)
      }
      phoneError = text(11.5f, color = Ui.ROSE, top = 6)
    }

    // Assistant test: "Привет, Клод" (or a button) opens the phone's voice assistant, six ways to try
    card("assistant.kt").apply {
      text(17f, color = Ui.GREEN_BRIGHT, bold = true).setText(R.string.assistant_title)
      text(12.5f, color = Ui.MUTED, top = 6).apply { text = "// " + getString(R.string.assistant_hint) }
      assistantMethod = button(R.string.assistant_title, filled = false) { PhoneSpeech.nextMethod() }
      button(R.string.assistant_launch, filled = true) { PhoneSpeech.launchAssistant(this@MainActivity) }
      assistantWake = button(R.string.assistant_wake_off, filled = false) { PhoneSpeech.setWake(!PhoneSpeech.status.value.wake) }
      assistantOverlay = button(R.string.assistant_overlay, filled = false) {
        startActivity(
            Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:$packageName")))
      }
      assistantInfo = text(12f, color = Ui.MUTED, top = 12)
    }

    // Test photo
    card("test_photo.kt").apply {
      text(17f, color = Ui.GREEN_BRIGHT, bold = true).setText(R.string.test_title)
      text(12.5f, color = Ui.MUTED, top = 6).apply { text = "// " + getString(R.string.test_hint) }
      upload = button(R.string.test_upload) { pickPhoto.launch("image/*") }
      remove = button(R.string.test_remove, danger = true) {
        lifecycleScope.launch {
          val token = Session.token ?: return@launch
          val ok = withContext(Dispatchers.IO) { FrameUploader.remove(BuildConfig.API_BASE_URL, token, timeoutMs = 10_000) }
          if (ok) GlassesState.update { it.copy(lastPhoto = null, lastFrameSentAt = null) }
          toast(if (ok) R.string.test_removed else R.string.generic_error)
        }
      }
    }

    root.text(11f, color = Ui.FAINT, top = 18).apply {
      text = getString(R.string.version, BuildConfig.VERSION_NAME) + " · exit 0"
      gravity = Gravity.CENTER_HORIZONTAL
    }

    // Each block slides in, one after another.
    for (i in 0 until root.childCount) {
      root.getChildAt(i).apply {
        alpha = 0f
        translationY = dp(28).toFloat()
        animate().alpha(1f).translationY(0f).setStartDelay(90L * i).setDuration(520).setInterpolator(DecelerateInterpolator(2f)).start()
      }
    }

    val scroll = ScrollView(this).apply {
      fitsSystemWindows = true
      isVerticalScrollBarEnabled = false
      addView(root)
    }
    return FrameLayout(this).apply {
      setBackgroundColor(Ui.BG)
      addView(CodeRainView(this@MainActivity), FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
      addView(scroll, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }
  }

  /** Every few seconds the title jitters with a rose/green split, like a glitch on a CRT. */
  private fun glitch(title: TextView) {
    val glow = 0xAA3DDC97.toInt()
    val step =
        object : Runnable {
          var n = 0
          override fun run() {
            if (n < 6) {
              val odd = n % 2 == 0
              title.translationX = if (odd) dp(2).toFloat() else -dp(1).toFloat()
              title.setShadowLayer(1f, if (odd) -dp(3).toFloat() else dp(2).toFloat(), 0f, if (odd) Ui.ROSE else Ui.GREEN_BRIGHT)
              n++
              title.postDelayed(this, 55)
            } else {
              n = 0
              title.translationX = 0f
              title.setShadowLayer(dp(10).toFloat(), 0f, 0f, glow)
              title.postDelayed(this, 4200L + (0..2500).random())
            }
          }
        }
    title.postDelayed(step, 2200)
  }

  private fun hasPermission(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

  private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

  private fun toast(res: Int) = Toast.makeText(this, res, Toast.LENGTH_LONG).show()
}

package io.wellin.glasses

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Button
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
  private lateinit var state: TextView
  private lateinit var times: TextView
  private lateinit var photo: ImageView
  private var shownPhoto: ByteArray? = null
  private lateinit var stopped: TextView
  private lateinit var error: TextView
  private lateinit var connect: Button
  private lateinit var vision: Switch
  private lateinit var shoot: Button
  private lateinit var upload: Button
  private lateinit var remove: Button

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
        // "5 s ago" keeps counting.
        launch { while (true) { delay(5_000); render(GlassesState.status.value) } }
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
    state.text =
        getString(
            when {
              s.visionOn && s.capturing -> R.string.state_capturing
              s.visionOn && s.sessionState == "started" -> R.string.state_ready
              s.visionOn -> R.string.state_starting
              !registered -> R.string.state_not_registered
              s.glassesConnected -> R.string.state_connected
              else -> R.string.state_not_connected
            })
    val now = System.currentTimeMillis()
    times.text =
        getString(R.string.last_frame, ago(s.lastFrameSentAt, now)) +
            (s.lastLookAt?.let { " · " + getString(R.string.last_look, ago(it, now)) } ?: "")
    // The last photo, decoded only when it changes.
    if (s.lastPhoto !== shownPhoto) {
      shownPhoto = s.lastPhoto
      val bitmap = s.lastPhoto?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
      photo.setImageBitmap(bitmap)
      photo.visibility = if (bitmap == null) View.GONE else View.VISIBLE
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
    remove.isEnabled = signedIn
  }

  private fun ago(at: Long?, now: Long): String {
    if (at == null) return getString(R.string.never)
    val sec = ((now - at) / 1000).coerceAtLeast(0)
    return if (sec < 60) getString(R.string.seconds_ago, sec.toInt()) else getString(R.string.minutes_ago, (sec / 60).toInt())
  }

  // Wellin's dark palette (smart-food-plan shared/theme/tokens.ts).
  private object Ui {
    const val BG = 0xFF0D1117.toInt()
    const val CARD = 0xFF11161D.toInt()
    const val LINE = 0x17FFFFFF
    const val TEXT = 0xFFE8EEF5.toInt()
    const val MUTED = 0xFF8A97A8.toInt()
    const val FAINT = 0xFF5D6B7D.toInt()
    const val GREEN = 0xFF12B483.toInt()
    const val GREEN_BRIGHT = 0xFF3DDC97.toInt()
    const val GREEN_DEEP = 0xFF0E8F6A.toInt()
    const val GREEN_INK = 0xFF063B2E.toInt()
    const val ROSE = 0xFFC98AA4.toInt()
  }

  private fun buildLayout(): View {
    window.statusBarColor = Ui.GREEN_INK
    window.navigationBarColor = Ui.BG
    val root = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setBackgroundColor(Ui.BG)
      setPadding(dp(16), dp(16), dp(16), dp(24))
    }

    fun rounded(fill: Int, radius: Int, stroke: Int? = null) =
        GradientDrawable().apply {
          setColor(fill)
          cornerRadius = dp(radius).toFloat()
          stroke?.let { setStroke(dp(1), it) }
        }
    fun lp(top: Int = 0) =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) }
    fun LinearLayout.text(size: Float, color: Int = Ui.TEXT, bold: Boolean = false, top: Int = 0) =
        TextView(this@MainActivity).apply {
          textSize = size
          setTextColor(color)
          setLineSpacing(0f, 1.15f)
          if (bold) setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL), Typeface.BOLD)
        }.also { addView(it, lp(top)) }
    fun card(): LinearLayout =
        LinearLayout(this).apply {
          orientation = LinearLayout.VERTICAL
          background = rounded(Ui.CARD, 20, Ui.LINE)
          setPadding(dp(18), dp(18), dp(18), dp(18))
        }.also { root.addView(it, lp(top = 14)) }
    /** Filled green (main action) or outlined (secondary); [danger] = rose text. */
    fun LinearLayout.button(label: Int, filled: Boolean = false, danger: Boolean = false, onClick: () -> Unit) =
        Button(this@MainActivity).apply {
          setText(label)
          isAllCaps = false
          textSize = 15f
          stateListAnimator = null
          minHeight = dp(50)
          setTextColor(
              ColorStateList(
                  arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                  intArrayOf(Ui.FAINT, if (filled) Ui.GREEN_INK else if (danger) Ui.ROSE else Ui.GREEN_BRIGHT)))
          background =
              if (filled) rounded(Ui.GREEN, 14)
              else rounded(Color.TRANSPARENT, 14, if (danger) 0x55C98AA4 else 0x663DDC97)
          setOnClickListener { onClick() }
        }.also { addView(it, lp(top = 12)) }

    // Header: the Wellin green gradient.
    LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      background =
          GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(Ui.GREEN_DEEP, Ui.GREEN_INK)).apply {
            cornerRadius = dp(24).toFloat()
          }
      setPadding(dp(20), dp(22), dp(20), dp(22))
      text(13f, color = 0xCCE8FFF5.toInt(), bold = true).setText(R.string.brand_eyebrow)
      text(26f, color = Color.WHITE, bold = true, top = 4).setText(R.string.app_name)
      text(14f, color = 0xD9E8FFF5.toInt(), top = 10).setText(R.string.intro)
    }.also { root.addView(it, lp()) }

    // Account
    card().apply {
      text(12f, color = Ui.MUTED, bold = true).setText(R.string.account_title)
      account = text(16f, top = 6)
      adminNote = text(13f, color = Ui.ROSE, top = 8).apply { setText(R.string.admin_only) }
      signIn = button(R.string.sign_in, filled = true) { login.launch(Intent(this@MainActivity, LoginActivity::class.java)) }
      signOut = button(R.string.sign_out, danger = true) { signOut() }
    }

    // Vision
    card().apply {
      text(18f, bold = true).setText(R.string.vision_title)
      text(13f, color = Ui.MUTED, top = 6).setText(R.string.vision_hint)
      state = text(15f, color = Ui.GREEN_BRIGHT, bold = true, top = 14)
      times = text(13f, color = Ui.MUTED, top = 4)
      vision = Switch(this@MainActivity).apply {
        setText(R.string.vision_switch)
        textSize = 17f
        setTextColor(Ui.TEXT)
        thumbTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(Ui.GREEN_BRIGHT, Ui.MUTED))
        trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(Ui.GREEN_DEEP, Ui.FAINT))
        setPadding(dp(16), dp(10), dp(12), dp(10))
        background = rounded(0x0AFFFFFF, 14)
        setOnCheckedChangeListener { _, on -> if (!updatingSwitch) setVision(on) }
      }.also { addView(it, lp(top = 14)) }
      shoot = button(R.string.shoot, filled = true) { GlassesVisionService.shoot(this@MainActivity) }
      connect = button(R.string.connect) { connect() }
      photo = ImageView(this@MainActivity).apply {
        adjustViewBounds = true
        scaleType = ImageView.ScaleType.FIT_CENTER
        contentDescription = getString(R.string.last_photo_description)
        clipToOutline = true
        background = rounded(Ui.BG, 16)
        visibility = View.GONE
      }.also { addView(it, lp(top = 14)) }
      stopped = text(13f, color = Ui.ROSE, top = 10)
      error = text(12f, color = Ui.FAINT, top = 6)
    }

    // Test photo
    card().apply {
      text(18f, bold = true).setText(R.string.test_title)
      text(13f, color = Ui.MUTED, top = 6).setText(R.string.test_hint)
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
      text = getString(R.string.version, BuildConfig.VERSION_NAME)
      gravity = android.view.Gravity.CENTER_HORIZONTAL
    }

    return ScrollView(this).apply {
      setBackgroundColor(Ui.BG)
      fitsSystemWindows = true
      isVerticalScrollBarEnabled = false
      addView(root)
    }
  }

  private fun hasPermission(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

  private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

  private fun toast(res: Int) = Toast.makeText(this, res, Toast.LENGTH_LONG).show()
}

package io.wellin.glasses

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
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

  private fun maybeContinueAfterRegistration(s: GlassesStatus) {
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

  private fun buildLayout(): View {
    val pad = dp(20)
    val root = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(pad, pad, pad, pad)
    }
    fun text(size: Float = 15f, bold: Boolean = false) =
        TextView(this).apply {
          textSize = size
          if (bold) setTypeface(typeface, Typeface.BOLD)
          setPadding(0, dp(4), 0, dp(4))
        }.also { root.addView(it) }
    fun button(label: Int, onClick: () -> Unit) =
        Button(this).apply {
          setText(label)
          setOnClickListener { onClick() }
        }.also { root.addView(it) }
    fun gap() = root.addView(View(this), LinearLayout.LayoutParams(1, dp(16)))

    text(22f, bold = true).setText(R.string.app_name)
    text(13f).setText(R.string.intro)
    gap()
    account = text()
    signIn = button(R.string.sign_in) { login.launch(Intent(this, LoginActivity::class.java)) }
    signOut = button(R.string.sign_out) { signOut() }
    adminNote = text(13f).apply { setText(R.string.admin_only) }
    gap()
    text(17f, bold = true).setText(R.string.vision_title)
    text(13f).setText(R.string.vision_hint)
    connect = button(R.string.connect) { connect() }
    vision = Switch(this).apply {
      setText(R.string.vision_switch)
      textSize = 16f
      setPadding(0, dp(8), 0, dp(8))
      setOnCheckedChangeListener { _, on -> if (!updatingSwitch) setVision(on) }
    }.also { root.addView(it) }
    shoot = button(R.string.shoot) { GlassesVisionService.shoot(this) }
    state = text()
    times = text(13f)
    photo = ImageView(this).apply {
      adjustViewBounds = true
      scaleType = ImageView.ScaleType.FIT_CENTER
      contentDescription = getString(R.string.last_photo_description)
      visibility = View.GONE
    }.also { root.addView(it, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8); bottomMargin = dp(8) }) }
    stopped = text(13f)
    error = text(12f)
    gap()
    text(17f, bold = true).setText(R.string.test_title)
    text(13f).setText(R.string.test_hint)
    upload = button(R.string.test_upload) { pickPhoto.launch("image/*") }
    remove = button(R.string.test_remove) {
      lifecycleScope.launch {
        val token = Session.token ?: return@launch
        val ok = withContext(Dispatchers.IO) { FrameUploader.remove(BuildConfig.API_BASE_URL, token, timeoutMs = 10_000) }
        if (ok) GlassesState.update { it.copy(lastPhoto = null, lastFrameSentAt = null) }
        toast(if (ok) R.string.test_removed else R.string.generic_error)
      }
    }
    gap()
    text(11f).text = getString(R.string.version, BuildConfig.VERSION_NAME)

    return ScrollView(this).apply {
      fitsSystemWindows = true
      addView(root)
    }
  }

  private fun hasPermission(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

  private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

  private fun toast(res: Int) = Toast.makeText(this, res, Toast.LENGTH_LONG).show()
}

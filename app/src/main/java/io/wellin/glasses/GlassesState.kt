package io.wellin.glasses

import android.content.Context
import android.util.Log
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.types.RegistrationState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Log tag for everything Wellin does with the glasses: `adb logcat -s WellinGlasses`. */
const val TAG = "WellinGlasses"

/** What the screen shows. One copy for the app process, shared by [MainActivity] and the service. */
data class GlassesStatus(
    val initialized: Boolean = false,
    /** RegistrationState name, lower case: unavailable / available / registering / registered / unregistering. */
    val registration: String = "unknown",
    /** granted / denied / unknown — the DAT camera permission (asked in Meta AI). */
    val cameraPermission: String = "unknown",
    /** The DAT device selector has an active device (glasses linked and reachable). */
    val glassesConnected: Boolean = false,
    val visionOn: Boolean = false,
    /** A photo is being taken right now. */
    val capturing: Boolean = false,
    val sessionState: String? = null,
    /** The camera preview is wanted (it runs while the glasses are connected). */
    val previewOn: Boolean = false,
    /** A video is being recorded since this time (null: not recording). */
    val recordingSince: Long? = null,
    val streamState: String? = null,
    val lastFrameSentAt: Long? = null,
    /** The last photo sent (JPEG), shown on the screen. Memory only: gone when the app process ends. */
    val lastPhoto: ByteArray? = null,
    val lastLookAt: Long? = null,
    val lastError: String? = null,
    /** Why vision last stopped: user / idle / auth / error. */
    val stopReason: String? = null,
    /** The speech test is wanted (it listens while the glasses are connected). */
    val speechOn: Boolean = false,
    /** SpeechState name, lower case: starting / started / stopping / stopped. */
    val speechState: String? = null,
    /** The language the glasses say they recognize (e.g. en_US); null until they answer. */
    val speechLocale: String? = null,
    /** What is being said right now (not final yet). */
    val speechPartial: String? = null,
    /** The last finished phrases, newest first. Memory only. */
    val speechLines: List<String> = emptyList(),
    val speechError: String? = null,
)

/** Where the service sends photos and with which token: the signed-in [Session] (kept in private prefs). */
object GlassesConfig {
  val apiBaseUrl: String get() = BuildConfig.API_BASE_URL
  val accessToken: String? get() = Session.token
}

object GlassesState {
  private val _status = MutableStateFlow(GlassesStatus())
  val status: StateFlow<GlassesStatus> = _status.asStateFlow()

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val selector by lazy { AutoDeviceSelector() }
  @Volatile private var monitoring = false

  fun update(block: (GlassesStatus) -> GlassesStatus) = _status.update(block)

  /**
   * Initialize DAT once (it needs BLUETOOTH_CONNECT granted first) and start mirroring registration
   * and device presence into [status].
   */
  @Synchronized
  fun ensureInitialized(context: Context): Boolean {
    if (_status.value.initialized) return true
    var ok = false
    Wearables.initialize(context.applicationContext).fold(
        onSuccess = { ok = true },
        onFailure = { error, cause ->
          Log.e(TAG, "Wearables.initialize failed: ${error.description}", cause)
          update { it.copy(lastError = "initialize: ${error.description}") }
        },
    )
    if (!ok) return false
    update { it.copy(initialized = true) }
    startMonitoring()
    return true
  }

  private fun startMonitoring() {
    if (monitoring) return
    monitoring = true
    scope.launch {
      Wearables.registrationState.collect { state ->
        Log.i(TAG, "registration: $state")
        update { it.copy(registration = state.name.lowercase()) }
      }
    }
    scope.launch {
      Wearables.registrationErrorStream.collect { error ->
        Log.e(TAG, "registration error: ${error.description}")
        update { it.copy(lastError = "registration: ${error.description}") }
      }
    }
    scope.launch {
      selector.activeDeviceFlow().collect { device ->
        Log.i(TAG, "active device: ${device != null}")
        update { it.copy(glassesConnected = device != null) }
      }
    }
  }

  val isRegistered: Boolean
    get() = _status.value.registration == RegistrationState.REGISTERED.name.lowercase()
}

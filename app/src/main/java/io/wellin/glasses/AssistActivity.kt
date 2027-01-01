package io.wellin.glasses

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Asks the system to show the phone's assistant the way the side button or a long press on Home
 * does ([Activity.showAssist]): the assistant's own voice window, not just its app. Only an activity
 * on the screen may ask, so this see-through one opens, asks and closes.
 */
class AssistActivity : Activity() {
  companion object {
    /** What the last ask returned: true when the system took it. */
    @Volatile var lastResult: Boolean? = null
  }

  private var asked = false

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    if (android.os.Build.VERSION.SDK_INT >= 27) {
      setShowWhenLocked(true)
      setTurnScreenOn(true)
    }
  }

  override fun onResume() {
    super.onResume()
    if (asked) return
    asked = true
    val shown =
        try {
          showAssist(Bundle())
        } catch (e: Exception) {
          Log.e(TAG, "showAssist failed", e)
          false
        }
    lastResult = shown
    Log.i(TAG, "assistant: showAssist returned $shown")
    PhoneSpeech.noteLaunch(if (shown) "the system showed the assistant" else "the system refused")
    Handler(Looper.getMainLooper()).postDelayed({ finish() }, 800)
  }
}

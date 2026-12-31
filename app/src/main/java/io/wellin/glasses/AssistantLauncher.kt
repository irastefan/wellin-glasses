package io.wellin.glasses

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent

/**
 * Ways to open the phone's voice assistant (the one set in Settings → Digital assistant app, e.g.
 * Claude) from this app, the way the side button does. Which one works depends on the phone and on
 * the assistant app, so the card lets each be tried.
 */
object AssistantLauncher {
  enum class Method(val label: String) {
    SHOW_ASSIST("7 · system assist, like the side button"),
    VOICE_COMMAND("1 · VOICE_COMMAND"),
    ASSIST("2 · ASSIST"),
    VOICE_ASSIST("3 · VOICE_ASSIST"),
    HANDS_FREE("4 · VOICE_SEARCH_HANDS_FREE"),
    APP("5 · open the assistant app"),
    HEADSET_KEY("6 · headset button, long press"),
  }

  /** Package of the assistant set on the phone, or null when the phone will not say. */
  fun assistantPackage(context: Context): String? {
    for (key in listOf("assistant", "voice_interaction_service")) {
      try {
        val value = Settings.Secure.getString(context.contentResolver, key)
        val pkg = value?.let { ComponentName.unflattenFromString(it)?.packageName }
        if (!pkg.isNullOrEmpty()) return pkg
      } catch (e: Exception) {
        Log.w(TAG, "assistant: cannot read $key: ${e.javaClass.simpleName}")
      }
    }
    return try {
      context.packageManager.resolveActivity(Intent(Intent.ACTION_ASSIST), 0)?.activityInfo?.packageName
    } catch (_: Exception) {
      null
    }
  }

  /** Tries one way; the text says what happened (who took the intent, or the error). */
  fun launch(context: Context, method: Method): String {
    val pkg = assistantPackage(context)
    val result =
        try {
          when (method) {
            Method.SHOW_ASSIST -> {
              context.startActivity(Intent(context, AssistActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
              "asked the system…"
            }
            Method.VOICE_COMMAND -> start(context, Intent(Intent.ACTION_VOICE_COMMAND), pkg)
            Method.ASSIST -> start(context, Intent(Intent.ACTION_ASSIST), pkg)
            Method.VOICE_ASSIST -> start(context, Intent("android.intent.action.VOICE_ASSIST"), pkg)
            Method.HANDS_FREE ->
                start(
                    context,
                    Intent("android.speech.action.VOICE_SEARCH_HANDS_FREE").putExtra("android.speech.extras.EXTRA_SECURE", true),
                    pkg)
            Method.APP -> {
              val open = pkg?.let { context.packageManager.getLaunchIntentForPackage(it) }
              if (open == null) "no assistant app found" else start(context, open, null)
            }
            Method.HEADSET_KEY -> headsetLongPress(context)
          }
        } catch (e: Exception) {
          "${e.javaClass.simpleName}: ${e.message}"
        }
    Log.i(TAG, "assistant launch ${method.label} (assistant=$pkg): $result")
    return result
  }

  /** First aimed at the assistant's own package, then left to the system to choose. */
  private fun start(context: Context, intent: Intent, pkg: String?): String {
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val pm = context.packageManager
    if (pkg != null) {
      val aimed = Intent(intent).setPackage(pkg)
      if (aimed.resolveActivity(pm) != null) {
        context.startActivity(aimed)
        return "sent to $pkg"
      }
    }
    val handler = intent.resolveActivity(pm) ?: return "nobody on this phone handles it"
    context.startActivity(intent)
    return "sent to ${handler.packageName}" + if (pkg != null && handler.packageName != pkg) " (not the assistant $pkg)" else ""
  }

  /** What a wired or Bluetooth headset does on a long press: the system itself opens voice input. */
  private fun headsetLongPress(context: Context): String {
    val audio = context.getSystemService(AudioManager::class.java)
    val now = SystemClock.uptimeMillis()
    val key = KeyEvent.KEYCODE_HEADSETHOOK
    audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, key, 0))
    audio.dispatchMediaKeyEvent(
        KeyEvent(now, now + 600, KeyEvent.ACTION_DOWN, key, 1, 0, 0, 0, KeyEvent.FLAG_LONG_PRESS))
    audio.dispatchMediaKeyEvent(KeyEvent(now, now + 700, KeyEvent.ACTION_UP, key, 0))
    return "long press sent to the system"
  }
}

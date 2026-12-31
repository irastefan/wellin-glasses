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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * Keeps [PhoneSpeech] listening with the phone locked and in a pocket: a foreground service of the
 * microphone kind, with a notification and a wake lock. It must be started while the app is on the
 * screen (Android does not let a background app open the microphone).
 */
class VoiceService : Service() {
  companion object {
    private const val CHANNEL_ID = "glasses_voice"
    private const val NOTIFICATION_ID = 43
    private const val ACTION_START = "io.wellin.glasses.VOICE_START"
    private const val ACTION_STOP = "io.wellin.glasses.VOICE_STOP"

    fun start(context: Context) {
      context.startForegroundService(Intent(context, VoiceService::class.java).setAction(ACTION_START))
    }

    fun stop(context: Context) {
      PhoneSpeech.stop()
      context.stopService(Intent(context, VoiceService::class.java))
    }
  }

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private var wakeLock: PowerManager.WakeLock? = null

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    getSystemService(NotificationManager::class.java)
        .createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.voice_channel_name), NotificationManager.IMPORTANCE_LOW))
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    if (intent?.action == ACTION_STOP) {
      PhoneSpeech.stop()
      stopSelf()
      return START_NOT_STICKY
    }
    try {
      startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
    } catch (e: Exception) {
      Log.e(TAG, "voice service: startForeground failed", e)
      PhoneSpeech.stop()
      stopSelf()
      return START_NOT_STICKY
    }
    PhoneSpeech.start(this)
    if (!PhoneSpeech.status.value.on) {
      stopSelf()
      return START_NOT_STICKY
    }
    if (wakeLock == null) {
      wakeLock =
          getSystemService(PowerManager::class.java)
              .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wellin:voice")
              .apply { acquire(4 * 60 * 60 * 1000L) }
      // The service ends when listening ends (the Stop button, a fatal recognizer error).
      scope.launch { PhoneSpeech.status.drop(1).collect { if (!it.on) stopSelf() } }
    }
    return START_NOT_STICKY
  }

  override fun onDestroy() {
    PhoneSpeech.stop()
    scope.cancel()
    wakeLock?.let { if (it.isHeld) it.release() }
    wakeLock = null
    super.onDestroy()
  }

  private fun notification(): Notification {
    val open =
        PendingIntent.getActivity(
            this, 10, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    val stop =
        PendingIntent.getService(
            this, 11, Intent(this, VoiceService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    return NotificationCompat.Builder(this, CHANNEL_ID)
        .setContentTitle(getString(R.string.voice_notification_title))
        .setContentText(getString(R.string.voice_notification_text))
        .setSmallIcon(R.drawable.ic_stat_glasses)
        .setOngoing(true)
        .setContentIntent(open)
        .addAction(0, getString(R.string.glasses_notification_stop), stop)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .build()
  }
}

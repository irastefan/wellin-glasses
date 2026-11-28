package io.wellin.glasses

import android.app.Application

/** Loads the stored session once per process, so the service has the token even before the screen opens. */
class GlassesApp : Application() {
  override fun onCreate() {
    super.onCreate()
    Session.load(this)
  }
}

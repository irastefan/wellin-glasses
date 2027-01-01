# Wellin Glasses

A small test Android app: Ray-Ban Meta glasses take a photo for your [Wellin](https://wellin.io) account,
and Claude or ChatGPT sees it through the Wellin connector tool `glasses_look`.

It was split out of the main Wellin app (`smart-food-plan/web-mui`, card W-105) so the main app carries
no Meta SDK, Bluetooth or foreground-service permissions. It uses the **same backend, the same account
and the same connector** as the main app; nothing in the backend is specific to this app.

## How it works

- **Sign-in**: the normal Wellin sign-in page (email + code) in a WebView. When the page stores its
  access token, the app keeps it in private preferences and wipes the WebView storage. On every start it
  refreshes the token (`POST /v1/auth/refresh`) and reads `/v1/me`. "Sign out" forgets it.
- **Connect glasses**: Android Bluetooth / notification permissions → Meta Wearables DAT init → Meta AI
  registration (returns via `wellinglasses://`) → the DAT camera permission (asked in Meta AI).
- **Vision**: a `connectedDevice` foreground service keeps a DAT session open but films nothing. A photo
  is taken when you press "Take photo" (in the app or the notification) or when `glasses_look` asks for
  one: the service polls `GET /v1/connector/glasses/frame/request` every ~2 s. The photo (JPEG, long side
  1280, q80) goes to `POST /v1/connector/glasses/frame`. It turns itself off after 15 minutes without a
  look or a photo.
- **Speech test** (experimental): "Start listening" asks Meta AI for the DAT microphone permission, adds
  the DAT Speech capability to the same session and shows what the glasses' on-device recognition sends:
  the reported language, partial text and final phrases (also in logcat). Nothing goes to the backend.
  The phone's microphone is not used. Speech has to be enabled for the app in Wearables Developer Center.
- **Speech test (phone, Russian)**: the glasses' own recognizer only does English, so this one uses the
  glasses as the Bluetooth headset microphone and Android's speech recognizer (`ru-RU`). Shows the
  microphone in use, its level, partial text and final phrases. "Source" switches between the app recording
  the Bluetooth microphone and handing the audio to the recognizer (Android 13+), and the recognizer
  listening by itself. `VoiceService` (a foreground service of the microphone kind) keeps it going with the
  phone locked. Needs `RECORD_AUDIO`.
  "Send to the Wellin agent" (off / after the word «Велин» / every phrase) posts the phrase to the app's own agent
  (`POST /agent/jobs`, `context.source = glasses-voice`) and shows its answer under the phrase. Whether a
  change is applied at once or waits as a card in Wellin follows the account's "Auto-confirm actions".
- **Assistant launch test**: opens the phone's digital assistant (e.g. Claude) the way the side button
  does, seven ways (`Activity.showAssist` from a see-through activity, which is what the side button does; `VOICE_COMMAND`, `ASSIST`, `VOICE_ASSIST`, `VOICE_SEARCH_HANDS_FREE`, the assistant's
  launcher, a headset long press). A button tries the chosen way; with the phrase on, saying
  «Привет, Клод» into the glasses does. Listening lets go of the microphone and returns when no app is
  recording. Opening from the background needs "Display over other apps".
- **Last photo**: the screen shows the last photo sent (kept in memory only).
- **Test photo**: send a gallery photo as if the glasses took it; "Delete" calls
  `DELETE /v1/connector/glasses/frame`.

The glasses endpoints are **admins only** for now (`AdminGuard` in foodieai), like `glasses_look`.
Backend and connector docs: `wellin-docs/ai-architecture/connector.md` → "Glasses vision".

## Code

`app/src/main/java/io/wellin/glasses/`

| File | What |
| --- | --- |
| `MainActivity.kt` | The one screen: account, Connect, Vision switch, Take photo, test photo |
| `LoginActivity.kt` | Wellin sign-in in a WebView, takes the token |
| `Session.kt` | Token storage, refresh, `/v1/me` |
| `GlassesState.kt` | DAT init, registration and device state (`StateFlow`) |
| `GlassesVisionService.kt` | The foreground service: session, polling, one photo on request |
| `FrameUploader.kt` / `FrameJpeg.kt` | HTTP calls; photo → upright JPEG |

Logs: `adb logcat -s WellinGlasses`.

## Build

CI (`.github/workflows/android.yml`) builds every push; `main` publishes
`https://github.com/irastefan/wellin-glasses/releases/download/latest/wellin-glasses.apk`.
Signing needs the `ANDROID_KEYSTORE_*` secrets (see the workflow); give this app its own key.

Locally: JDK 21 + Android SDK 36, then `./gradlew assembleDebug` (or `assembleRelease`, what CI publishes). Optional `local.properties`:

```
mwdat_application_id=0      # Meta Developer Mode: 0 / 0
mwdat_client_token=0
api_base_url=https://api.wellin.io
site_url=https://wellin.io
```

Meta Developer Mode must be on in the Meta AI app for the `0 / 0` ids.

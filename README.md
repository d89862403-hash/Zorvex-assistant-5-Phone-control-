# ZORVEX Android AI Assistant (`com.zorvex.assistant`)

ZORVEX is a personal AI voice assistant for Android featuring **Gemini Live Mode** (`gemini-3.8-live`) for continuous, low-latency, bidirectional native audio conversation, built with **Kotlin**, **Android SDK (API 26–35)**, **AudioRecord + AudioTrack PCM streaming**, and a secure **WebSocket backend proxy**.

---

## Gemini Live Mode Architecture

### 1. Conversation Flow (No Repeated Tap-to-Talk)
1. User taps the main AI Orb once to start Live Mode (`CONNECTING`).
2. `GeminiLiveWebSocketClient.kt` connects over `wss://` to `/live` on the secure ZORVEX backend (`server.ts`), which opens `ai.live.connect({ model: "gemini-3.8-live", responseModalities: [Modality.AUDIO] })`.
3. ZORVEX greets the user automatically (`SPEAKING`).
4. `LiveAudioEngine.kt` keeps `AudioRecord` (`16kHz` PCM, `VOICE_COMMUNICATION`, hardware `AcousticEchoCanceler` + `NoiseSuppressor`) open continuously (`LISTENING`) without re-prompting for microphone permission.
5. Gemini Live streams `24kHz` PCM audio chunks into `AudioTrack` (`MODE_STREAM`).
6. User can interrupt ZORVEX mid-sentence at any time — `interrupted` flushes `AudioTrack` immediately (`INTERRUPTED` → `LISTENING`) and resumes listening.
7. User taps **End Conversation** to close the WebSocket, abandon `AudioFocus`, and immediately stop & release `AudioRecord` so Android's microphone indicator turns off.

### 2. AI Orb States
- `STANDBY`: Soft purple floating glow
- `CONNECTING`: Blue rotating animation
- `LISTENING`: Cyan pulsing animation (mic RMS reactive)
- `THINKING`: Purple rotating animation
- `SPEAKING`: Audio-reactive glowing animation driven by live `24kHz` PCM amplitude
- `INTERRUPTED`: Immediate interruption flash returning to `LISTENING`
- `ERROR`: Red warning glow with explicit connection error message (never faked)

---

## Android Project Structure (`com.zorvex.assistant`)

```text
android-app/
├── build.gradle.kts
├── settings.gradle.kts
├── gradle.properties
└── app/
    ├── build.gradle.kts
    ├── proguard-rules.pro
    └── src/main/
        ├── AndroidManifest.xml
        ├── assets/www/index.html                # Preserved ZORVEX UI wired to ZorvexAndroid
        ├── java/com/zorvex/assistant/
        │   ├── MainActivity.kt                  # Edge-to-edge WebView + SplashScreen + on-demand permissions + onResume sync
        │   ├── ai/
        │   │   ├── GeminiLiveWebSocketClient.kt # Persistent /live WebSocket + reconnect + tools
        │   │   └── GeminiBackendClient.kt       # Secure HTTPS /api/gemini/chat fallback
        │   ├── bridge/ZorvexNativeBridge.kt     # @JavascriptInterface bridge + Permission Dashboard
        │   ├── commands/LocalCommandRouter.kt   # English + Hindi + Hinglish local commands
        │   ├── device/DeviceControlManager.kt   # CameraManager, BatteryManager, AudioManager, PackageManager, AlarmClock, RoleManager
        │   ├── security/SecureConfigStore.kt    # EncryptedSharedPreferences (AES256-GCM)
        │   ├── service/
        │   │   ├── FloatingOrbService.kt        # Draggable TYPE_APPLICATION_OVERLAY orb
        │   │   ├── ZorvexForegroundService.kt   # Foreground assistant + WakeWord service
        │   │   ├── ZorvexNotificationListenerService.kt
        │   │   └── ZorvexAssistService.kt       # VoiceInteractionService (Default Assistant)
        │   └── voice/
        │       ├── LiveAudioEngine.kt           # 16kHz AudioRecord + 24kHz AudioTrack + AEC/NS + Talk-Over gate
        │       ├── WakeWordEngine.kt            # Battery-conscious interactive-only VAD + SpeechRecognizer hotword
        │       ├── SpeechEngineManager.kt       # Android SpeechRecognizer + TTS helper
        │       └── SensorInterruptManager.kt    # TYPE_PROXIMITY wave-to-interrupt
        └── res/...
```

---

## Security & OS Restrictions
- **True BYOK (Bring Your Own Key)**: No Gemini API key is ever hardcoded in HTML, Kotlin code, build config, GitHub, or the backend server. On first launch, each user enters and validates their own personal Gemini API key, stored exclusively on-device in **Android Keystore-backed `EncryptedSharedPreferences` (`AES256_GCM`)**. Every request uses only the active user's own key and quota.
- **Wake Word (Screen Off)**: Android restricts third-party always-on DSP hotword detection (`CAPTURE_AUDIO_HOTWORD`) without privileged OEM permissions; foreground energy-gated listening while screen is interactive (with a clear foreground microphone indicator) and Default Assistant (`ACTION_ASSIST`) triggers are supported instead.
- **On-Demand Permissions**: Dangerous & special permissions are requested only when the corresponding feature is enabled, and live status (`GRANTED` / `NOT_GRANTED` / `NOT_APPLICABLE`) auto-refreshes when returning from Android Settings.
- **Tasks With Your OK**: WhatsApp drafts, phone dialer launches, and ticket searches require explicit user approval.

---

## Build APK on GitHub (No PC / Android Studio Needed)

This ZIP is ready for GitHub Actions and includes `.github/workflows/build-apk.yml` at the ZIP root.

1. Download `zorvex-android-github.zip` and extract it (make sure hidden files/folders like `.github/` are visible in your file manager).
2. Push or upload the extracted files & folders to your GitHub repository (even if placed inside a subfolder, the workflow auto-detects `settings.gradle.kts`).
3. Open the **Actions** tab on GitHub — **Build ZORVEX Debug APK** runs automatically on push (or click **Run workflow**).
4. Once finished, download **ZORVEX-debug-apk** from **Artifacts**, extract `app-debug.apk`, and install it on your Android phone.

---

## Local Build & Installation Instructions

> **Note**: This web sandbox runs Node.js without Java JDK or Android SDK installed, so `.apk` compilation runs on GitHub Actions or locally with JDK 17 + Android SDK 35.

1. Standalone APKs default to `ZORVEX_BACKEND_URL = "direct"`, connecting over TLS directly to Google's official Gemini REST & Live APIs using each user's Keystore BYOK key (no external server needed). To route through a custom `server.ts` proxy instead, set `ZORVEX_BACKEND_URL` in `app/build.gradle.kts` or in **Settings → Secure Gemini Backend**.
2. **Debug APK**:
   ```bash
   gradle assembleDebug
   ```
   Output: `app/build/outputs/apk/debug/app-debug.apk`
3. **Release APK**:
   Configure `signingConfigs` in `app/build.gradle.kts`, then run:
   ```bash
   gradle assembleRelease
   ```
4. **Install on Android Phone**:
   ```bash
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

# AR Laser-Tag: Architecture & Optimisation Guide

Targets: API 29 / 30 / 36 · Helio G85 (2×A75 + 6×A55, Mali-G52 MC2) · 4 GB → 8 GB RAM

## 0. Three decisions that shape everything

1. **CameraX, not ARCore, owns the camera.** ARCore takes exclusive control of the camera session,
   so `CameraControl.enableTorch`, a separate analysis stream and a custom exposure policy are all unavailable.
   Most G85-class phones are not ARCore-certified anyway. Your "AR" is the camera feed plus a HUD,
   and the IMU heading provides the world-relative part. If you later need world anchors, that is a
   separate ARCore build flavour, not something to mix in.
2. **The camera decides hits. GPS only advises.** Phone GPS is 3–8 m outdoors and worse near buildings, so it cannot
   resolve who you shot. Use fused position for the mini-map, team awareness and *vetoing impossible claims*
   (`PlayerLocationTracker.relativeBearingDeg`). Use the camera for the hit itself, then have the victim's
   device (or a server) confirm the claim. Never trust the shooter alone.
3. **"Infrared" tracking needs hardware you probably don't have.** Phone back cameras carry an IR-cut filter. Realistic
   dark-play markers are *visible-spectrum* bright LEDs (headlamp, chest LED), retro-reflective patches lit by your own torch pulse,
   or IR LEDs only on devices whose front/selfie sensor passes near-IR. `LowLightHitDetector` tracks bright blobs, which
   works for all of these. To distinguish friend from foe in the dark, give each team a blink pattern or colour
   (a good next step).

## 1. Thread model

```mermaid
flowchart LR
  subgraph UI["Main / UI thread"]
    PV["PreviewView (SurfaceView)"]
    HUD["GameHudOverlay (Canvas, vsync only while animating)"]
    GS["GameState reducer: health, ammo, cooldown, win/lose"]
  end

  subgraph CAMTHR["CameraX internal threads"]
    HAL["Camera HAL → Preview surface (zero CPU copies)"]
    IA["ImageAnalysis 320×240–640×480 YUV (KEEP_ONLY_LATEST)"]
  end

  subgraph CV["cv-analyzer thread (priority DISPLAY)"]
    COPY["Copy Y plane → reused ByteArray, close ImageProxy"]
    LUMA["Avg-luma sample + hysteresis"]
    DET["LowLightHitDetector.process()"]
    POSE["BodyDetector (TFLite/MediaPipe, every N frames)"]
    BLOB["Stretch+gamma → bright-blob tracker"]
  end

  subgraph GEO["geo-sensors HandlerThread"]
    FLP["FusedLocationProvider (HIGH_ACCURACY, 1 Hz)"]
    IMU["GAME_ROTATION_VECTOR + ROTATION_VECTOR @ 50 Hz"]
    KF["Kalman (ENU) + complementary heading"]
  end

  subgraph NET["Dispatchers.IO (coroutines)"]
    WS["WebSocket / UDP: pose @ 5 Hz, hit claims, hit confirmations"]
  end

  HAL --> PV
  HAL --> IA --> COPY --> LUMA --> DET
  DET --> POSE
  DET --> BLOB
  GS -- "fire(): testHit()" --> DET
  DET -- "HitResult (reused)" --> GS
  GS -- "Channel(DROP_OLDEST)" --> WS
  WS -- "damage events" --> GS
  GS --> HUD
  FLP --> KF
  IMU --> KF
  KF -- "readPose() zero-alloc" --> GS
  LUMA -- "lowLight flag" --> DET
  GS -- "pulseTorch()" --> HAL
```

Rules:
- Nothing from the analyzer or geo threads touches views. They publish through volatile fields or a channel; the main thread reads once per frame.
- If the pose model takes longer than a frame budget, move `BodyDetector.detect` onto its own single-thread executor with a one-slot mailbox. Keep the blob path on the analyzer thread, since it costs ~1 ms.
- The game loop is the main thread's vsync (`postInvalidateOnAnimation`), so there is no separate timer thread to fight the renderer.

## 2. `app/build.gradle.kts`

```kotlin
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.lasertag"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.example.lasertag"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
        // Do NOT restrict to arm64: many Helio G85 phones (Go editions, budget SKUs) ship 32-bit userspace.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    androidResources { noCompress += listOf("tflite", "task") }   // mmap models straight from the APK
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    val camerax = "1.4.2"                     // bump to the latest stable 1.4.x/1.5.x
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    // NOT camera-extensions / camera-video / camera-mlkit-vision: each adds MBs and threads you don't use.

    implementation("com.google.android.gms:play-services-location:21.3.0")

    // Pose model. Pick ONE (both pull TFLite/LiteRT natives):
    implementation("com.google.mediapipe:tasks-vision:0.10.14")   // bundle pose_landmarker_lite.task (~6 MB)
    // or: implementation("com.google.ai.edge.litert:litert:1.0.1") + your own BlazePose Lite .tflite

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-ktx:1.9.3")          // OnBackPressedCallback, edge-to-edge
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // No Compose, no Glide/Coil, no Gson, no OpenCV: each costs RAM/startup and the HUD needs none of them.
}
```

## 3. Manifest & permissions

```xml
<uses-feature android:name="android.hardware.camera" android:required="true" />
<uses-feature android:name="android.hardware.camera.flash" android:required="false" />
<uses-feature android:name="android.hardware.sensor.gyroscope" android:required="false" />
<uses-feature android:name="android.hardware.wifi.rtt" android:required="false" />

<uses-permission android:name="android.permission.CAMERA" />
<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
<uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" />
<uses-permission android:name="android.permission.VIBRATE" />               <!-- normal: auto-granted -->
<!-- Torch needs no permission of its own: it rides on the CAMERA grant. -->

<!-- Only if you run a foreground location service (match continues with screen off / app backgrounded) -->
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_LOCATION" />  <!-- API 34+ -->
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />            <!-- API 33+ -->

<!-- Optional proximity sources -->
<uses-permission android:name="android.permission.NEARBY_WIFI_DEVICES" />           <!-- API 33+ for RTT -->
<uses-permission android:name="android.permission.BLUETOOTH_SCAN" />                <!-- API 31+ -->
<uses-permission android:name="android.permission.BLUETOOTH" android:maxSdkVersion="30" />
<uses-permission android:name="android.permission.BLUETOOTH_ADMIN" android:maxSdkVersion="30" />

<application android:enableOnBackInvokedCallback="true" ...>
    <activity android:name=".MatchActivity"
        android:screenOrientation="portrait"   <!-- heading remap in PlayerLocationTracker assumes upright portrait -->
        android:exported="true" />
    <service android:name=".MatchLocationService"
        android:foregroundServiceType="location" android:exported="false" />
</application>
```

Per-API behaviour:

| | API 29 | API 30 | API 36 |
|---|---|---|---|
| Location | Foreground-only is enough; `ACCESS_BACKGROUND_LOCATION` is **not needed** if the match runs in the foreground or a `location`-type foreground service started while visible | One-time grants and auto-reset of unused permissions: re-check on every `onStart`, never cache "granted" | Same, plus approximate/precise toggle: if the user grants only approximate, show a "precise location required" screen |
| Foreground service | Declare `foregroundServiceType="location"` | Same | Needs `FOREGROUND_SERVICE_LOCATION`; start it from a visible activity |
| Camera | Runtime grant | Runtime grant; background access blocked (fine) | Same; camera indicator/privacy toggles can revoke at any time, so handle `CameraState.Error` |
| UI | Normal window | Normal window | **Edge-to-edge enforced** (opt-out removed); `GameHudOverlay` already applies system-bar + cutout insets. Predictive back on by default |

Permission flow (ask contextually when "Join match" is tapped; camera first, then location):

```kotlin
private val askPerms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
    val cam = r[Manifest.permission.CAMERA] == true
    val loc = r[Manifest.permission.ACCESS_FINE_LOCATION] == true
    when {
        !cam -> showRationale(camera = true)             // game unplayable
        !loc -> startCameraOnlyPractice()                // degrade: no mini-map, no GPS plausibility checks
        else -> startMatch()
    }
}
// before launch: shouldShowRequestPermissionRationale() -> explain; if permanently denied -> open app settings.

// Predictive back (API 33+ animations, works down to 29 via AndroidX): pause instead of killing the match.
onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
    override fun handleOnBackPressed() { showPauseMenu() }   // set isEnabled = false to allow exit
})

// Edge-to-edge for every API 29–36
enableEdgeToEdge()                          // androidx.activity
```

## 4. Wiring (MatchActivity sketch)

```kotlin
val tier = QualityTier.detect(this)
val detector = LowLightHitDetector(bodyDetector = poseAdapter)       // poseAdapter: BodyDetector, or null
val cam = GameCameraManager(this, tier)
val geo = PlayerLocationTracker(this)
val hit = HitResult()

hud.shakeTarget = previewView
hud.particleLimit = tier.maxParticles
hud.onRematch = { hud.reset(); startMatch() }

cam.start(this, previewView, { luma, w, h, dark, _, _ -> detector.process(luma, w, h, dark) }) { hasTorch ->
    torchButton.isVisible = hasTorch
}
torchButton.setOnClickListener { cam.toggleTorch() }

fun fire() {                                   // UI thread, rate-limited by weapon cooldown
    hud.onShotFired()
    if (cam.lowLight) cam.pulseTorch()         // muzzle flash that also lights the target
    // detector.testHit() reads state written by the CV thread: pass through a small @Volatile snapshot
    // or run it on the CV executor and post the result back.
    if (detector.testHit(hit)) {
        // sanity check vs GPS, then send a claim over the network; apply damage only on confirmation
        hud.onHitDealt(damage = 25, kill = false)
    }
}
```

## 5. Helio G85 / Mali-G52 optimisation notes

**Know the silicon.** G85 has *no APU*, so NNAPI mostly falls back to CPU or GPU drivers of mixed quality. Benchmark three paths on
real devices and ship the winner per model: XNNPACK CPU with 2–3 threads (pins to the A75s, usually best for a Lite pose
model), the GPU delegate (OpenCL; the 2-core G52 is weak and shares bandwidth with your preview), and NNAPI (often slowest on this chip).
Never use more than 3 inference threads: you need a big core free for the UI thread and camera pipeline.

**Memory budget (4 GB devices report ~3.7 GB; Android keeps ~1.5 GB for itself):**

| Item | Budget |
|---|---|
| Java heap target (stay well under `memoryClass`, typically 192–256 MB) | < 90 MB steady state |
| Pose model + interpreter + delegate | ~25 MB |
| Preview surface buffers (3× 960×720 or 1280×960 YUV) | ~10 MB, managed by the camera stack |
| CV buffers: `small` + `enhanced` + `visited` + `stack` (320×240) | ~0.5 MB, allocated once |
| HUD: paints, particles, popups | < 100 KB, allocated once |
| Bitmaps | none in the hot path (one 320×240 ARGB for the pose adapter, ~300 KB) |

Use `QualityTier.detect()`: LOW (≤4 GB or `isLowRamDevice`) → 15 Hz analysis, pose every 3rd frame (≈5 Hz), 32 particles, 960×720 preview.
HIGH (≥8 GB) → 30 Hz analysis, pose every 2nd frame, 128 particles, 1280×960 preview. Also respond to `onTrimMemory(TRIM_MEMORY_RUNNING_LOW)` by dropping to LOW at runtime.

**GC avoidance checklist**
- Everything in the per-frame path is preallocated: `lumaBuf`, `Target` pools, `HitResult`, `Pose`, HUD arrays, `CharArray` damage text (no `String.format`, no `toString()` in `onDraw`).
- No lambdas capturing state, boxing (`Float?`, `List<Float>`), `for (x in list)` over collections, or `Pair` in hot code. Use indexed loops over arrays.
- Hit claims and network messages (≤ a few per second) may allocate; per-frame work may not.
- Verify with the Android Studio allocation profiler during a 60 s match: the allocation count in `onDraw` / `analyze` should be 0.
- Release builds with R8 full mode; avoid reflection-heavy JSON.

**Thermal throttling prevention**
- `GameCameraManager` listens to `PowerManager.addThermalStatusListener`: MODERATE → analysis interval ×1.5, torch pulses disabled; SEVERE+ → ×2.5. Also lower HUD particles and pose frequency at the same thresholds.
- The torch LED and 60 FPS camera are the heat sources besides inference. Keep the pulse ≤ 70 ms and ≥ 350 ms apart; allow continuous torch only when the user turns it on.
- Don't run analysis at 30 Hz "because you can": the hit-confirmation window (2 frames) is the real latency budget. At 15 Hz that's ~130 ms, fine for laser tag.
- Lower `CONTROL_AE_TARGET_FPS_RANGE` (already 15–30) lets dark scenes use longer exposures and lowers ISP load.
- On API 31+, add an ADPF `PerformanceHintManager` session for the CV thread and report real work durations; the OS then places it on the big cores and manages boost without you holding wake locks. `getThermalHeadroom()` (API 30+) lets you back off *before* the status flips to MODERATE.
- Keep the screen at a fixed brightness; the display is a major heat contributor. Offer a "battery saver" toggle that drops to LOW tier.

**Rendering on Mali-G52**
- One View, one full-screen gradient, no `saveLayer`, no blur, no `clipPath`. The `RadialGradient` is built once, and the vignette fades by changing paint alpha only.
- Camera shake uses `View.translationX/Y` + scale on the PreviewView (a compositor transform, not a re-render).
- `PreviewView.ImplementationMode.PERFORMANCE` selects SurfaceView, so camera frames bypass the app's GPU pass entirely. COMPATIBLE (TextureView) costs a full-screen texture sample per frame, and you can't afford that on a 2-core GPU.
- If you outgrow Canvas for particles, use a single GLES 3.0 `GLSurfaceView` with one instanced draw call, but measure first: ≤128 circles in Canvas is usually < 1 ms on this GPU.

**Detection cost model (320×240, A75)**: downsample ≈ 0.3 ms · stats+LUT ≈ 0.4 ms · blob fill ≈ 0.5 ms · pose Lite ≈ 15–35 ms (hence every 2nd–3rd frame, off the UI thread).

## 6. Known limits / next steps

- `LowLightHitDetector` uses a global percentile stretch + gamma rather than tiled CLAHE (OpenCV is ~20 MB). If dark-scene pose detection is
  weak, add a native 8×8-tile CLAHE (a few hundred lines of C++ via JNI, NEON-friendly) behind the same `enhanced` buffer.
- Blobs have no identity tracking across frames. Add nearest-neighbour matching plus blink-code decoding to give each player a team/ID.
- Wi-Fi RTT is rare on this chip class; treat it and BLE as optional hints into `applyProximityHint`.
- Accuracy under heavy shake: weight hit confirmation on gyro magnitude (skip `testHit` frames when angular rate is high).

# Light War — Build & Play Guide

## Build the APK
- **Option A — Android Studio:** Open this folder, wait for Gradle sync, then `Build > Build APK(s)`.
  Output: `app/build/outputs/apk/debug/app-debug.apk`
- **Option B — GitHub Actions (no local setup):** Push this folder to GitHub, open **Actions > Build APK > Run workflow**, and download the `light-war-debug-apk` artifact.

## Multiplayer Linking (Bluetooth + Player Photos, No Bot)
1. Install on each phone (Android 10–16 with Google Play services). Grant **Camera**, **Location**, and **Nearby / Bluetooth**.
2. Turn ON **Bluetooth** and **Location** (Wi-Fi ON is optional and boosts speed; no internet or router required).
3. Enter your **name**, pick a **neon color**, and tap **SNAP PHOTO** (tap **FLIP** to switch between selfie and back camera).
4. Tap **LINK** on every phone. Players automatically connect via Bluetooth/Nearby and exchange their photos & color signatures.
5. **Recommended for best hit accuracy:** Point your back camera at each opponent and tap **SCAN** on their card in the lobby. Your phone learns their exact photo & outfit colors under your room's lighting.
6. *(Optional)* Stand together facing the same direction and tap **SYNC** so the indoor direction arrows (`◀ ▲ ▶`) stay accurate. Long-press **SYNC** to recenter heading without resetting position.
7. Tap **START** — all linked phones start together with a synced **3 - 2 - 1 - GO!** countdown.

## Tips for Indoor / Dim Play
- Tap **⚡** in the top bar for continuous torch, or leave it off for automatic short muzzle-flash pulses in dark rooms.
- Tap the glowing **FIRE** button (or tap anywhere on the open camera view) to shoot.
- Tap **SFX / MUTE** in the top bar to toggle sound effects.
- Tap **INDOOR / OUTDOOR** between matches to switch between step/gyro indoor tracking and GPS outdoor tracking.

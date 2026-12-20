# Build the APK
Option A - Android Studio: File > Open this folder, let it sync, Build > Build APK(s).
  Output: app/build/outputs/apk/debug/app-debug.apk
Option B - GitHub (no local setup): push this folder to a repo, Actions > "Build APK" > Run workflow,
  download the "laser-tag-debug-apk" artifact. Debug APK is auto-signed; allow "install unknown apps".

# Indoor multiplayer (default mode, works with GPS off)
1. Install on every phone (Android 10+, Google Play services). Grant Camera, Location, Nearby/Bluetooth.
2. Turn ON Wi-Fi, Bluetooth and Location (no internet or router needed).
3. Everyone taps FIND until the lobby line lists the other phones.
4. Everyone stands TOGETHER at one spot, facing the SAME direction (e.g. towards the far wall), and taps SYNC.
   That spot becomes (0,0) and that direction becomes 0 degrees on every phone.
5. Everyone taps START and spreads out. Walk normally (steps are counted); aim the centre crosshair at another
   player's marker (headlamp / torch / bright phone screen) and tap FIRE. The victim's phone confirms the hit.
6. Position error grows ~7% of distance walked. If hits start missing, regroup at the sync spot and SYNC again.
Tap INDOOR/OUTDOOR to switch to GPS mode for outdoor play. No peers => START runs solo practice with a bot.

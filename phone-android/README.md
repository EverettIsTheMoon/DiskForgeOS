# DiscForge Remote (Android 8.0+)

## Install
Copy `DiscForge-Remote.apk` (in this folder) to your phone and open it. Allow
installing from that source when asked. If an older build is installed and Android
reports a conflict, uninstall the old one first (different signing key).

## Use
1. **PC tab:** enter the PC address and pairing token, then Connect.
2. **New album tab:** add details, cover and tracks, then Save album to DiscForge.
3. **Saved tab:** Burn, view the log, or Delete. To edit a saved album, use the web page.

## Build it yourself
JDK 17 and Android SDK platform 35, then `./build.sh` (AGP 8.8.2, Gradle 8.10.2).

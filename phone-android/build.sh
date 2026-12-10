#!/bin/sh
set -eu
cd "$(dirname "$0")"
export ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$ANDROID_HOME" ]; then echo "Set ANDROID_HOME to your Android SDK directory." >&2; exit 1; fi
# Match the version line itself: Java can print other notices first.
JAVA_MAJOR=$(java -version 2>&1 | awk -F '"' '/ version /{print $2; exit}' | cut -d. -f1)
if [ "${JAVA_MAJOR:-0}" -lt 17 ] || [ "$JAVA_MAJOR" -gt 23 ]; then echo "Use JDK 17 (17 to 23 work). Current Java: ${JAVA_MAJOR:-none}" >&2; exit 1; fi
VERSION=8.10.2
TOOLS="$HOME/.cache/discforge-tools"
GRADLE="$TOOLS/gradle-$VERSION/bin/gradle"
if [ ! -x "$GRADLE" ]; then mkdir -p "$TOOLS"; curl -fL "https://services.gradle.org/distributions/gradle-$VERSION-bin.zip" -o "$TOOLS/gradle.zip"; unzip -q -o "$TOOLS/gradle.zip" -d "$TOOLS"; rm "$TOOLS/gradle.zip"; fi
"$GRADLE" --no-daemon clean assembleDebug
echo "APK: app/build/outputs/apk/debug/app-debug.apk"

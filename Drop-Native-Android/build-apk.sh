#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
command -v java >/dev/null || { echo 'Java/JDK 17 is required.' >&2; exit 1; }
command -v gradle >/dev/null || { echo 'Gradle 9.3.1 is required. Open this project in Android Studio or install Gradle and add it to PATH.' >&2; exit 2; }
gradle --no-daemon --stacktrace :app:assembleDebug
cp app/build/outputs/apk/debug/app-debug.apk Drop-debug.apk
printf 'APK created: %s/Drop-debug.apk\n' "$PWD"

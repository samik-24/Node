@echo off
setlocal
cd /d "%~dp0"
echo =============================================
echo Drop - native Android APK build
echo =============================================
where java >nul 2>nul
if errorlevel 1 (
  echo ERROR: Java is not installed or not on PATH. Install JDK 17.
  exit /b 1
)
java -version
where gradle >nul 2>nul
if errorlevel 1 (
  echo.
  echo Gradle is not installed/on PATH.
  echo Recommended: open this folder in Android Studio, install Gradle 9.3.1 and Android SDK Platform 37,
  echo then run the Gradle task :app:assembleDebug.
  echo Or install Gradle 9.3.1, add its bin folder to PATH, then rerun this script.
  exit /b 2
)
if not defined ANDROID_HOME if not defined ANDROID_SDK_ROOT (
  echo WARNING: ANDROID_HOME/ANDROID_SDK_ROOT is not set. Gradle may not find the Android SDK.
)
gradle --no-daemon --stacktrace :app:assembleDebug
if errorlevel 1 (
  echo.
  echo BUILD FAILED. Read the Gradle error above and confirm SDK Platform 37 and Build Tools 36.0.0 are installed.
  exit /b 3
)
if not exist "app\build\outputs\apk\debug\app-debug.apk" (
  echo ERROR: Gradle exited without an APK at the expected path.
  exit /b 4
)
copy /Y "app\build\outputs\apk\debug\app-debug.apk" "Drop-debug.apk" >nul
echo.
echo SUCCESS: %CD%\Drop-debug.apk
echo This is a debug-signed APK for testing, not a Play Store release.
endlocal

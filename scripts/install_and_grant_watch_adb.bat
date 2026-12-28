@echo off
setlocal
set PKG=com.wakesync.watch
set APK_PATH=%~1
if "%APK_PATH%"=="" set APK_PATH=watch\build\outputs\apk\release\WakeSync-Watch-v1.0.1-release.apk

echo ==^> Checking ADB devices...
adb devices -l

if exist "%APK_PATH%" (
  echo ==^> Installing %APK_PATH%
  adb install -r -g "%APK_PATH%" || adb install -r "%APK_PATH%"
)

adb shell dumpsys deviceidle whitelist +%PKG%
adb shell appops set %PKG% RUN_IN_BACKGROUND allow
adb shell appops set %PKG% RUN_ANY_IN_BACKGROUND allow
adb shell appops set %PKG% SYSTEM_ALERT_WINDOW allow
adb shell appops set %PKG% WAKE_LOCK allow
adb shell appops set %PKG% WRITE_SETTINGS allow
adb shell cmd notification allow_listener %PKG%/%PKG%.service.WatchKeepAliveListenerService
adb shell cmd activity set-standby-bucket %PKG% active
adb shell am start -n %PKG%/.MainActivity
echo Done. Please ensure Accessibility service %PKG%/%PKG%.service.WatchClockDismissAccessibilityService is enabled if not already set.
endlocal

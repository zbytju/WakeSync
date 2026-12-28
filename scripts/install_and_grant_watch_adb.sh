#!/usr/bin/env bash
set -euo pipefail

PKG="com.wakesync.watch"
APK_PATH="${1:-watch/build/outputs/apk/release/WakeSync-Watch-v1.0.1-release.apk}"
ADB_BIN="${ADB_BIN:-adb}"
SERIAL_ARG=()

if [ -n "${ADB_SERIAL:-}" ]; then
  SERIAL_ARG=(-s "$ADB_SERIAL")
fi

if ! command -v "$ADB_BIN" >/dev/null 2>&1; then
  if [ -x "$HOME/Library/Android/sdk/platform-tools/adb" ]; then
    ADB_BIN="$HOME/Library/Android/sdk/platform-tools/adb"
  fi
fi

echo "==> 检查已连接的手表 ADB 设备..."
"$ADB_BIN" devices -l

if [ -f "$APK_PATH" ]; then
  echo "==> 安装手表端 APK: $APK_PATH"
  "$ADB_BIN" "${SERIAL_ARG[@]}" install -r -g "$APK_PATH" || "$ADB_BIN" "${SERIAL_ARG[@]}" install -r "$APK_PATH"
else
  echo "!! 未找到 APK ($APK_PATH)，跳过安装，直接执行权限放行..."
fi

echo "==> 1/7 加入系统 Doze 省电白名单..."
"$ADB_BIN" "${SERIAL_ARG[@]}" shell dumpsys deviceidle whitelist +"$PKG"

echo "==> 2/7 放行后台唤醒、锁屏悬浮窗与睡眠模式兼容权限 (appops)..."
"$ADB_BIN" "${SERIAL_ARG[@]}" shell appops set "$PKG" RUN_IN_BACKGROUND allow || true
"$ADB_BIN" "${SERIAL_ARG[@]}" shell appops set "$PKG" RUN_ANY_IN_BACKGROUND allow || true
"$ADB_BIN" "${SERIAL_ARG[@]}" shell appops set "$PKG" SYSTEM_ALERT_WINDOW allow || true
"$ADB_BIN" "${SERIAL_ARG[@]}" shell appops set "$PKG" WAKE_LOCK allow || true
"$ADB_BIN" "${SERIAL_ARG[@]}" shell appops set "$PKG" WRITE_SETTINGS allow || true

echo "==> 3/7 授权零耗电系统级防强杀绑定 (NotificationListenerService)..."
"$ADB_BIN" "${SERIAL_ARG[@]}" shell cmd notification disallow_listener "$PKG/$PKG.service.WatchKeepAliveListenerService" 2>/dev/null || true
"$ADB_BIN" "${SERIAL_ARG[@]}" shell cmd notification allow_listener "$PKG/$PKG.service.WatchKeepAliveListenerService" 2>/dev/null || true

echo "==> 4/7 授权息屏/睡眠模式唤醒自动收尾无障碍（仅限定系统时钟包，零待机耗电）..."
A11Y_SVC="$PKG/$PKG.service.WatchClockDismissAccessibilityService"
CUR_A11Y="$("$ADB_BIN" "${SERIAL_ARG[@]}" shell settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r')"
if [ -z "$CUR_A11Y" ] || [ "$CUR_A11Y" = "null" ]; then
  "$ADB_BIN" "${SERIAL_ARG[@]}" shell settings put secure enabled_accessibility_services "$A11Y_SVC"
elif ! echo "$CUR_A11Y" | grep -q "$A11Y_SVC"; then
  "$ADB_BIN" "${SERIAL_ARG[@]}" shell settings put secure enabled_accessibility_services "$CUR_A11Y:$A11Y_SVC"
fi
"$ADB_BIN" "${SERIAL_ARG[@]}" shell settings put secure accessibility_enabled 1

echo "==> 5/7 设置待机分组为 active..."
"$ADB_BIN" "${SERIAL_ARG[@]}" shell cmd activity set-standby-bucket "$PKG" active 2>/dev/null || \
  "$ADB_BIN" "${SERIAL_ARG[@]}" shell am set-standby-bucket "$PKG" active 2>/dev/null || true

echo "==> 6/7 兼容 Android 12+ 蓝牙与通知运行时权限..."
"$ADB_BIN" "${SERIAL_ARG[@]}" shell pm grant "$PKG" android.permission.BLUETOOTH_CONNECT 2>/dev/null || true
"$ADB_BIN" "${SERIAL_ARG[@]}" shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true

echo "==> 7/7 验证授权状态..."
"$ADB_BIN" "${SERIAL_ARG[@]}" shell dumpsys deviceidle whitelist | grep "$PKG" || true
"$ADB_BIN" "${SERIAL_ARG[@]}" shell settings get secure enabled_notification_listeners || true
"$ADB_BIN" "${SERIAL_ARG[@]}" shell settings get secure enabled_accessibility_services || true

echo "==> 启动 腕醒 (WakeSync Watch)..."
"$ADB_BIN" "${SERIAL_ARG[@]}" shell am start -n "$PKG/.MainActivity"
echo "完成！手表端已进入零耗电待机与蓝牙接收模式。"

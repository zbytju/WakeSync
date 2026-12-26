# 腕醒 WakeSync — 手机 ↔ 手表静音闹钟同步伴侣

> **双端协同（Android 手机端 + 圆屏 Android 手表端） · 极致省电 · 纯震动无声起床**

专为跨品牌 Android 手机与双芯 Android 智能手表打造的离线闹钟同步工具：自动扫描手机闹钟并复用现有经典蓝牙链路同步到手表，到点（或提前 1~5 分钟）在手腕以**纯震动无声**方式唤醒你，兼顾双芯手表息屏深睡与睡眠模式穿透。

## 核心特性

1. **双保险混合架构**
   - **提前预同步**：手机闹钟变更时事件驱动扫描（优先通过 Shizuku 读取完整闹钟列表，兼容 Android 10–17 新旧 `dumpsys alarm` 格式；未启动时自动无感降级到免权限 `AlarmManager.getNextAlarmClock()`），复用现有经典蓝牙 BR/EDR 链路短传到手表并写入本地兜底定时。
   - **到点实时联动**：到点时手机端内核精确唤醒同步发起实时蓝牙唤醒并开启短时双向联动窗口——手机关闹钟手表立即停止，手表右滑关闭也可联动为手机原定闹钟自动静音/关闭（或在提前震醒时选择「留手机兜底」）。
2. **双芯手表极致省电**
   - 待机期间 **0 前台服务、0 WakeLock、0 轮询、0 BLE 扫描**；通过零隐私空壳 `NotificationListenerService` 维持系统级防强杀绑定并阻塞监听经典蓝牙 RFCOMM 短连接。
   - 摘表跳过采用到点按需单次读取 `TYPE_LOW_LATENCY_OFFBODY_DETECT`（≤450ms），平时零传感器耗电；针对息屏态限制本地定时注册的手表系统，零耗电监听 `ACTION_SCREEN_ON` 在抬腕亮屏时自动补挂本地兜底定时。
3. **纯震动无声起床 & 睡眠模式穿透**
   - 息屏/睡眠模式下唤醒前先暂静 `STREAM_ALARM`（确保 0 发声），借用系统 `AlarmClock.ACTION_SET_TIMER`（1 秒免界面计时器）将双芯手表从低功耗协处理器（MCU）合法切回主核并点亮屏幕；
   - 根据系统睡眠模式限制自动选择「无障碍秒关 1 秒计时器交由腕醒圆屏接管」或「保留系统时钟白名单纯震动穿透并在用户关闭/手机联动停止时自动收尾」双路径，绝不哑火。
   - 圆屏采用**右滑关闭防睡迷糊误触** + **贪睡** + **提前唤醒「留手机兜底」** + **超时自动止震保护电量**。
4. **手机端后台保活自检**
   - 同步页内置实时「后台保活自检」卡片，可视化检测 Doze 电池优化白名单、精确闹钟权限、通知监听系统级防杀锚点与系统待机分组，支持一键直达电池优化与系统应用启动管理。

## 下载与安装

在 [GitHub Releases](https://github.com/zbytju/WakeSync/releases) 下载对应安装包：
- **手机端**：`WakeSync-Phone-v1.0.0-release.apk`（直接安装，按页面「后台保活自检」引导放行即可；可选配合 Shizuku 扫描更完整的闹钟列表）。
- **手表端**：`WakeSync-Watch-v1.0.0-release.apk`（**手表端无需安装 Shizuku**，连接手表 ADB 后运行仓库内一键放行脚本即可）。

```bash
# 手表端一键安装与权限放行（macOS / Linux）
bash scripts/install_and_grant_watch_adb.sh WakeSync-Watch-v1.0.0-release.apk

# 自行编译全部模块并运行单元测试
./gradlew :shared:test :watch:assembleRelease :phone:assembleRelease
```

## 开源协议

本项目基于 [MIT License](LICENSE) 开源，所有同步与联动完全基于本机与点对点经典蓝牙离线运行，无云端账号与遥测上报。

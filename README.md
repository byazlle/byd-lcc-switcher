# LCC 开关切换（车机端 APK）

安装在车机上的单应用，用于一键安装旧版设置以打开“车道巡航辅助”，用完一键恢复系统原版设置。

## 功能

1. **① 连接本机 ADB**：应用内置 ADB 协议客户端，直接连接车机本机 adbd（127.0.0.1:5555）。首次连接时车机屏幕会弹出「允许 USB 调试吗？」，点【允许】即完成授权（勾选“一律允许”则以后不再询问）。
2. **② 安装旧版设置**：经 ADB shell 权限把内置的 `CarSetting_old.apk`（57 MB，版本 30503058）推到 `/data/local/tmp/carsetting_old.apk` 并 `pm install -r` 覆盖安装。ADB 不可用时自动退化为系统安装器（需手动点“更新”）。
3. **③ 打开设置**：直接拉起 `com.byd.carsettings/.MainActivity`，进入 驾驶辅助 打开【车道巡航辅助】。
4. **④ 恢复原版设置**：`pm uninstall com.byd.carsettings` 卸载更新、回退到系统原版（版本 10701206），并清理临时安装包。ADB 不可用时退化为系统卸载界面。

## 原理

新版设置的 LCC 开关走 NOA 档位信号 `ADAS_ASSIST_DRIVE_MODE_STATUS_SET`，老车型无 NOA 会被 MCU 弹回；旧版设置走 `ADAS_LKC_SWITCH_SET` 信号，可直接打开。详见 `分析报告_车道巡航辅助.md`。

## 构建

GitHub Actions 自动构建：`app/src/main/assets/CarSetting_old.apk` 从 release 资产 `v1/CarSetting_old.apk` 拉取后 `gradle assembleDebug`。

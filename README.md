# LCC 开关切换（车机端 APK）

全新包名 `com.byazlle.lccswitch`、全新签名（`keystore/lccswitch.p12`，独立自签名证书），与车机任何已有应用无冲突，安装时不会显示“更新”。旧版设置 `CarSetting_old.apk`（57 MB，版本 30503058）仅作为内置文件放在 assets 中。

## 功能

1. **① 安装旧版设置**：应用内置 ADB 协议客户端自动连接本机 adbd（127.0.0.1:5555），首次在车机屏幕点【允许】授权；随后把内置的 `CarSetting_old.apk` 推到 `/data/local/tmp/carsetting_old.apk` 并 `pm install -r` 覆盖安装。ADB 不可用时自动退化为系统安装器（需手动点“更新”）。
2. **② 打开设置**：直接拉起 `com.byd.carsettings/.MainActivity`，进入 驾驶辅助 打开【车道巡航辅助】。
3. **③ 恢复原版设置**：`pm uninstall com.byd.carsettings` 卸载更新、回退到系统原版（版本 10701206），并清理临时安装包。ADB 不可用时退化为系统卸载界面。

## 原理

新版设置的 LCC 开关走 NOA 档位信号 `ADAS_ASSIST_DRIVE_MODE_STATUS_SET`，老车型无 NOA 会被 MCU 弹回；旧版设置走 `ADAS_LKC_SWITCH_SET` 信号，可直接打开。详见 `分析报告_车道巡航辅助.md`。

## 构建

GitHub Actions 自动构建：拉取 release 资产 `v1/CarSetting_old.apk` 到 assets，`gradle assembleRelease`，使用 `app/keystore/lccswitch.p12` 签名。

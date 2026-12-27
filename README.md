# UnfoldBattery | 还我电量百分比

[![Release](https://img.shields.io/github/v/release/Hakuin123/UnfoldBattery?style=for-the-badge)](https://github.com/Hakuin123/UnfoldBattery/releases)
[![License: MITNC-1.0](https://img.shields.io/badge/License-MITNC--1.0-orange.svg?style=for-the-badge)](https://github.com/the-shop/mitnc/blob/v1.0/LICENSE)
[![Android](https://img.shields.io/badge/Android-API%2035%2B-3DDC84?style=for-the-badge&logo=android&logoColor=white)](https://developer.android.com)
[![libxposed](https://img.shields.io/badge/libxposed-API%20102-blue?style=for-the-badge)](https://github.com/libxposed/api)

一个轻量的 Xposed 模块，用于修复 ColorOS 16 在存在流体云时，下拉通知中心或控制中心后状态栏电量百分比被折叠的问题。

## 环境要求

- 系统：ColorOS 16
- 框架：支持 `libxposed` API 102 的 Xposed 框架（如 LSPosed）
- 作用域：`com.android.systemui`（模块已声明 `staticScope=true`）

## 使用方法

1. 安装模块 APK
2. 在 Xposed 管理器中启用本模块，确认作用域包含系统界面（`com.android.systemui`）
3. 重启设备或重启 SystemUI

## 实现原理

在 ColorOS 16 的 SystemUI 中，`BatteryViewModel` 构造时将同一个 `MutableStateFlow` 引用同时传入了 `homeInteractor` 与 `qsInteractor`。由于 `ForceShowStyleInteractor` 在面板展开期间会丢弃恢复值，桌面流体云触发的 `forceShowStyle = 1` 状态会跨页面锁死到控制中心与通知中心。

本模块在 `BatteryViewModel` 构造期间拦截 `ForceShowStyleInteractor` 的初始化，为 `qsInteractor` 分配一个独立的、初始值为 `0` 的 `MutableStateFlow`。这样既保留了桌面端的流体云避让效果，也消除了下拉面板中的状态锁死。

## 从源码构建

项目无界面与额外依赖，可直接使用 Gradle 构建 Release 包：

```bash
# Linux / macOS
./gradlew assembleRelease

# Windows
.\gradlew.bat assembleRelease
```

构建产物位于 `app/build/outputs/apk/release/`

## 报告问题

[在 GitHub 上报告问题](https://github.com/Hakuin123/UnfoldBattery/issues)

## License

[MIT + NO CLAUDE License (MITNC-1.0)](./LICENSE.txt)

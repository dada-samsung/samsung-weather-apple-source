# Samsung Weather — Apple Source (三星天气苹果源模块)

[![Build APK](https://github.com/dada-samsung/samsung-weather-apple-source/actions/workflows/build.yml/badge.svg)](https://github.com/dada-samsung/samsung-weather-apple-source/actions/workflows/build.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)
[![Release](https://img.shields.io/github/v/release/dada-samsung/samsung-weather-apple-source?include_prereleases)](https://github.com/dada-samsung/samsung-weather-apple-source/releases)

把 Apple Weather 数据注入三星自带天气（`com.sec.android.daemonapp`）的 LSPosed 模块。
保留三星原生 UI，换掉数据源：当前温度、逐小时、逐日走苹果源；详情走国际版原生页，无新闻流/广告。

> 个人项目，实测机型 Galaxy Z Fold8（国行，Android 17 / One UI 9.0，daemonapp 1.7.30.70）。
> 其他机型/版本未验证，hook 点可能失效。欢迎提 Issue 一起找 bug。

## 功能

- 当前定位城市温度/体感/逐小时/逐日注入苹果源数据，主页、小组件、锁屏共用三星数据库
- 切国际数据源（TWC），详情页原生瓷砖，无「大家都在看」新闻流，底部显示「三星天气」
- 15 日预报、紫外线/湿度/风/气压/能见度/露点/空气质量等子板块各有独立详情页
- 官方预警保留（三星 `Weather.alerts`），点开看全文（需自行补县级代码映射，见下）
- 保存城市用 Open-Meteo 真数据填充，不串当前城市温度
- 已更新时间跟随快照刷新；15 分钟自动拉新，全自动零手动

## 原理

1. **Hello Weather 中转**：Hello Weather 免费版合法拿到 Apple Weather 数据。
   模块 hook 其预报构造器，把快照写到它自己的 `files/forecast.json`。
   不提取、不冒用任何第三方密钥，不直调 WeatherKit。
2. **root 文件桥**（`root-bridge/apple-weather-bridge.sh`）：开机守护进程监听快照，
   复制到三星天气与模块的 filesDir；数据超 15 分钟时在不可见虚拟屏
   （`root-bridge/VDisp.java`）拉起 Hello 拉新，不弹窗、不抢前台。
3. **三星侧注入**：LSPosed hook daemonapp 数据层，把苹果快照映射进
   Weather/Condition 实体；异常时回退三星原源，不崩天气。

## 安装（风险自担）

前置：已 root（KernelSU/Magisk）+ LSPosed，装有 Hello Weather 免费版并打开过一次刷出数据。

1. 安装模块 APK（Actions artifact 或本地 `./build.sh` 编译），LSPosed 里启用，
   作用域勾选三星天气（daemonapp）与 Hello Weather，重启。
2. 把 `root-bridge/apple-weather-bridge.sh` 放到 `/data/adb/service.d/` 并加执行权限；
   `VDisp.java` 编译成 dex 放 `/data/adb/apple-weather-vdisp.dex`。
3. 打开三星天气下拉刷新，温度应与 iPhone 天气基本一致。

## 风险与限制

- **改系统天气数据层**：三星升级可能让 hook 失效，极端情况天气打不开；
  卸载模块 + 删守护脚本即可完全恢复，不改系统文件。
- 依赖 Hello Weather 免费版持续可用；它停服/改版，苹果源即停更。
- 预警全文抓取未内置县级代码映射（`SamsungHook.fetchAlertFull` 里 TODO），
  未补时只显示预警摘要。
- 保存城市逐小时/逐日为 Open-Meteo 数据，非苹果源。
- 仅供学习研究；天气数据版权归各数据源方。

## 编译

```sh
export ANDROID_HOME=$HOME/Android/Sdk   # 需 platforms;android-35, build-tools;36.0.0, JDK 17
./build.sh                              # 产物 build/samsung-weather-apple-source.apk（debug 签名）
```

GitHub Actions 每次 push 自动云端编译，APK 在运行的 Artifacts 里下载。

## 反馈

提 Issue 请用模板附机型/版本/步骤/截图。贡献见 [CONTRIBUTING.md](CONTRIBUTING.md)，更新见 [CHANGELOG.md](CHANGELOG.md)。

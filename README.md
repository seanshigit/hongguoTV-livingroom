<div align="center">

# 🍅 红果 TV · 客厅大屏高可用版（HongguoTV Livingroom）

**更新最快、持续维护、高可用的红果短剧 / 红果漫剧 Android TV 原生客户端**

*纯 Kotlin 原生 View + AndroidX Media3（ExoPlayer） · 零服务端直连 · 多季自动合集 · 实时滚动弹幕 · 国内高速自动更新*

[![Latest Release](https://img.shields.io/github/v/release/seanshigit/hongguoTV-livingroom?label=%E6%9C%80%E6%96%B0%E7%89%88%E6%9C%AC&color=e53935&style=flat-square)](https://github.com/seanshigit/hongguoTV-livingroom/releases/latest)
[![Android 8.0+](https://img.shields.io/badge/Android%20TV-8.0%2B%20(API%2026)-3DDC84?style=flat-square&logo=android&logoColor=white)](https://github.com/seanshigit/hongguoTV-livingroom/releases/latest)
[![Kotlin + Media3](https://img.shields.io/badge/Stack-Kotlin%20%2B%20Media3-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](kotlin-tv/README.md)
[![国内高速更新源](https://img.shields.io/badge/%E5%9B%BD%E5%86%85%E9%AB%98%E9%80%9F%E9%95%9C%E5%83%8F-pluscq.com-FF6F00?style=flat-square)](https://pluscq.com/hongguotv-update/update.json)
[![License: GPL-3.0](https://img.shields.io/badge/License-GPL--3.0--only-blue?style=flat-square)](kotlin-tv/LICENSE)
[![Stars](https://img.shields.io/github/stars/seanshigit/hongguoTV-livingroom?style=flat-square&color=f59e0b)](https://github.com/seanshigit/hongguoTV-livingroom/stargazers)

**[⬇️ 国内高速直链下载（火山引擎节点）](https://pluscq.com/hongguotv-update/releases/tv-v0.14.29-local/hongguotv-0.14.29-local-android8.apk)** · **[📦 GitHub Releases 全部版本](https://github.com/seanshigit/hongguoTV-livingroom/releases)** · **[📱 独立 iPhone 原生版](ios-native/README.md)** · **[🔄 自动更新说明](kotlin-tv/AUTO_UPDATES.md)**

</div>

---

## ✨ 为什么选择本版红果 TV？

市面上很多红果短剧 TV 客户端接口一变动就失效、或者必须自建 Node/Docker 后端。**`hongguoTV-livingroom`** 专为客厅电视与电视盒子打造，主打 **高频跟进修复、全原生直连、高可用播放与国内高速自动更新**：

| 核心特性 | 详细说明 |
| :--- | :--- |
| ⚡ **极速跟进 · 高可用播放** | 紧跟上游接口变化，第一时间适配官网详情拦截回退完整目录、搜索 HTTP 403/444 恢复、V5 签名取流、ByteVC2 兼容编码协商与 MP4 分段解密，短剧与漫剧即点即播。 |
| 🚀 **国内高速三路自动更新** | 内置 **GitHub Releases + 国内火山引擎高速节点（`pluscq.com`）+ KVM 备用源** 三路自动切换。前台静默检测、SHA-256 与同签名校验，电视端一键覆盖升级，无损保留收藏与进度。 |
| 📚 **多季系列自动合集 & 追更** | 找到第 1 季即可自动聚合该系列第 1 季～最新季（含待上线季），严格过滤无关「同 IP」翻拍；支持详情页一键切季、播放栏快速换季、播完自动连播下一季；收藏后自动追踪新季上线与各季新增集数。 |
| 💬 **原生实时滚动弹幕** | 默认开启红果时间轴弹幕，采用防重叠多轨道排程与 5 秒内重复弹幕合并（`×N`）；播放控制栏一键开关，支持自定义显示区域、字号、不透明度、滚动速度与弹幕密度。 |
| 📺 **零服务端 · 客厅全原生** | 无需部署电脑/NAS/Docker 服务，安装 APK 联网即看。纯 Kotlin 原生 View + Media3 官方下一集预加载，完美适配电视遥控器方向键、确定键与返回键，兼容 Android 8.0 及以上设备。 |
| ☁️ **红果账号扫码云同步** | 在「设置」中用红果短剧手机 App 扫码登录，支持观看历史、断点进度与官方收藏夹双向同步，同时保留游客本机记录与局域网手机备份/恢复能力。 |

---

## 🖼️ 实机界面预览

| 题材频道首页（大屏海报墙） | 单频道沉浸浏览 |
| :---: | :---: |
| ![红果TV题材频道首页](docs/screenshots/home.png) | ![红果TV单频道海报墙](docs/screenshots/channel.png) |

| 完整分页搜索（支持手机扫码输入） | 大字号长辈友好界面 |
| :---: | :---: |
| ![红果TV完整分页搜索](docs/screenshots/search.png) | ![红果TV大字号模式](docs/screenshots/home-large-text.png) |

---

## 🚀 快速安装与升级

> 当前源码版本：**`0.14.29-local`**（`versionCode 44`），默认包名 `com.hongguotv.nativeapp`，最低支持 **Android 8.0（API 26）**。

### 方式一：电视 / 盒子直接安装（推荐）
1. 下载最新安装包 APK：
   - **国内高速下载**：[hongguotv-0.14.29-local-android8.apk（火山引擎国内节点）](https://pluscq.com/hongguotv-update/releases/tv-v0.14.29-local/hongguotv-0.14.29-local-android8.apk)
   - **GitHub 官方下载**：[Releases 最新版本页面](https://github.com/seanshigit/hongguoTV-livingroom/releases/latest)
2. 通过 U 盘、电视文件管理器或局域网推送工具安装到电视/盒子/投影仪。
3. 首次安装后，后续新版会自动在后台检测下载（也可在 **「设置 → 版本与更新」** 手动检查），确认覆盖安装即可保留全部收藏与观看记录。

### 方式二：通过 ADB 一键推送安装
```sh
adb connect <电视局域网IP>:5555
adb install -r hongguotv-0.14.29-local-android8.apk
```

### 双渠道说明（原版 vs 独立修复版）
- **原版通道（推荐，默认）**：包名 `com.hongguotv.nativeapp`，从 [GitHub 最新清单](https://github.com/seanshigit/hongguoTV-livingroom/releases/latest/download/update.json) 及 [国内镜像清单](https://pluscq.com/hongguotv-update/update.json) 自动更新。
- **独立修复版通道**：使用 `-Phongguotv.sideBySide=true` 构建，包名 `com.hongguotv.nativeapp.playbackfix`，可与原版共存，使用 [独立更新清单](https://raw.githubusercontent.com/seanshigit/hongguoTV-livingroom/updates/playbackfix.json)。跨包名迁移可通过 **「设置 → 手机备份与恢复」** 一键导出导入，详见 [迁移步骤](kotlin-tv/MIGRATION_TO_PLAYBACKFIX.md) 与 [自动更新文档](kotlin-tv/AUTO_UPDATES.md)。

---

## 🎮 遥控器操作指南

| 场景 | 按键 | 功能说明 |
| :--- | :--- | :--- |
| **首页 / 片库** | 方向键 `↑ ↓ ← →` | 左侧切换题材频道，右侧浏览海报墙；各频道独立记忆焦点与滚动位置 |
| **详情页** | 方向键 / `确认` | 浏览「系列合集」一键切季、选集分组、收藏追更、展开完整简介 |
| **播放中** | `确认` | 暂停 / 继续播放 |
| **播放中** | `←` / `→` | 快退 / 快进（长按加速） |
| **播放中** | `↓` | 呼出快速选集面板 |
| **播放中** | `↑` / `菜单` | 呼出播放控制栏：**弹幕开/关、换季、倍速、清晰度、画面模式、定时停止、弹幕设置** |
| **播放中** | `返回` | 收起控制栏 / 退出播放返回详情页 |

---

## 📱 完整功能一览

- **题材频道与热门排行**：覆盖短剧与漫剧双频道，含热门、漫剧排行榜、续播（接着看）、收藏有更新与稍后看；单频道海报墙智能适配大屏尺寸。
- **多季合集与智能追更**：自动聚合《公路求生榜一》《觉醒伪神》等数十季长连载系列，按第 1 季～第 N 季排序；后台巡检同步全季最新集数与新季上线。
- **全能搜索与手机扫码输词**：全量跨页去重检索，App 搜索受限时自动切换公开片库补充；支持手机扫码局域网输入搜索词，告别电视遥控器打字烦恼。
- **Media3 原生解码与预加载**：MP4 分段读取与解密、临时网络波动自动重试、临近片尾预加载下一集开头 3 秒样本，换集秒播；支持倍速（0.5x–2.0x）、清晰度切换（360P–1080P）、画面比例（完整/铺满/拉伸）与定时停止。
- **实时弹幕系统**：默认开启红果真实时间轴弹幕，支持播放栏秒级开关与区域、字号、透明度、速度、密度、合并重复等精细调节。
- **独立 iPhone 原生客户端**：仓库同步提供 [SwiftUI + 系统播放器 iPhone 版](ios-native/README.md)，无需电脑端服务。

---

## 🛠️ 从源码构建

需要 **JDK 17**、**Android SDK 36**。在仓库根目录执行：

```sh
./kotlin-tv/gradlew -p kotlin-tv :core:test :app:assembleDebug :app:lintDebug --console=plain
```

构建产物位于：`kotlin-tv/app/build/outputs/apk/debug/app-debug.apk`。

构建独立修复版需提供对应签名配置（环境变量 `HONGGUOTV_KEYSTORE`、`HONGGUOTV_STORE_PASSWORD`、`HONGGUOTV_KEY_ALIAS`、`HONGGUOTV_KEY_PASSWORD` 或 `kotlin-tv/keystore.properties`）：

```bash
./kotlin-tv/gradlew -p kotlin-tv :core:test :app:assembleDebug :app:lintDebug -Phongguotv.sideBySide=true --console=plain
```

更多工程细节见 [原生工程与构建文档](kotlin-tv/README.md) · [预加载验证记录](kotlin-tv/RELEASE_0.13.0-local.md) · [账号同步验证](kotlin-tv/RELEASE_0.14.13-local.md)。

---

## 📺 适用设备与关键词索引

本客户端专为客厅大屏与安卓电视生态优化，适用于 **Android TV、Google TV、小米电视 / 小米盒子、华为智慧屏、TCL / 雷鸟电视、海信 / VIDAA、创维 / 酷开、当贝盒子、芝杜、极米 / 坚果 / 当贝投影仪** 等 Android 8.0+ 设备。

> **相关关键词**：红果短剧 TV 版 · 红果免费短剧电视版 · 红果漫剧 TV · 红果 TV 客户端 · 红果短剧大屏版 · 红果短剧安卓电视版 · 红果短剧 APK · 短剧 TV · 漫剧电视版 · 电视盒子看红果短剧 · 红果弹幕 · 红果多季合集 · 红果扫码同步 · 开源免费电视短剧软件 · HongguoTV · Hongguo Drama Android TV

---

## 📜 来源与开源许可

- 本项目基于 [N3urda/hongguoTV](https://github.com/N3urda/hongguoTV) 持续维护与增强，保留原生工程与旧 React Native / Node 源码；新取址适配参考 [jackotom/hongguo-drama](https://github.com/jackotom/hongguo-drama)，签名与媒体处理算法同源于 [woshishiq1/drpys](https://github.com/woshishiq1/drpys)。
- 原生应用及派生实现采用 **GPL-3.0-only** 许可证，详见 [kotlin-tv/LICENSE](kotlin-tv/LICENSE) 与 [NOTICE](kotlin-tv/NOTICE.md)；其他原始目录按各自已有许可证。
- 本项目为开源学习与自用客户端，与红果官方无关联。

<details>
<summary>📂 展开查看早期 React Native / Node 桥接版历史资料</summary>

早期版本采用 React Native TV + 独立 Node 服务（`server/`），历史文档保留于：
- [Docker 部署指南](docs/DOCKER.md) · [接口说明](docs/API.md) · [架构说明](docs/ARCHITECTURE.md) · [项目状态](docs/PROJECT_STATUS.md) · [v0.1.1 交付说明](docs/RELEASE_0.1.1.md)

</details>

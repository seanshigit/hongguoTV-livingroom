# 原生版第三方声明

`core` 中内容请求签名、Spade URL / key 处理、MP4 CENC 处理是以下 GPL-3.0 源码的 Kotlin 移植：

- drpys, `spider/js/红果果[短].js`
- https://github.com/woshishiq1/drpys/tree/22261adfa31435e3b3ef5a730b8a2a75bcaf1715
- 本仓库对照源：`../server/vendor/hongguo.cjs`，取回于 2026-09-21。
- 本版改动：完整 Kotlin 实现；签名只选择已验证的 hash branch 0；加密媒体通过 Media3 DataSource 直接读取；增加样本边界检查、子样本处理和 AVC 原始编码恢复。

`kotlin-tv/` 原生应用源码和派生实现以 GPL-3.0-only 发布，许可证全文见 `LICENSE`。发布 APK 时同时提供本分支对应源码、Gradle 包装器和构建说明。APK 不包含 Node、React Native、JavaScript 引擎或该 JavaScript 源文件。`tools/signing-oracle.cjs` 仅为开发期生成对照测试数据的工具，不参与应用构建或运行。

2026-10-13 的访客签名适配参考：

- jackotom/hongguo-drama，`src/native/app-source.js`
- https://github.com/jackotom/hongguo-drama/tree/5a12c8840ec54fe1a7b10d0519cf64b4875b1983
- GPL-3.0-only；它同样基于上面的 drpys / N3urda 签名算法。
- 本版移植：每次请求生成本地临时访客编号，在 URL 和签名中使用相同编号；会话 nonce 与启动时间不再固定；响应必须包含所选分集，不能替换成其他集。保留已验证的 hash branch 0。
- `tools/visitor-signing-oracle.cjs` 可用上述固定版本源码生成独立对照数据；仅开发期使用，APK 无 Node 依赖。

2026-10-28 播放设备注册与空响应修复参考：

- tsukiyo-zero/hongguoTV，提交 `388931852ddc614db8b00775a3dc54c5ede6307f`：`DeviceRegister.kt`、`PlaybackDeviceSession.kt` 的匿名设备注册与进程内身份复用实现。
- 该部分继续以 GPL-3.0-only 发布；本分支仅移植注册协议、白名单 Cookie 处理和直接 `video_list` 模型解析，未引入账号凭据或持久设备身份。

2026-11-03 播放请求与空响应恢复参考 jackotom/hongguo-drama 5.4 的 [`93e694e3f4ab`](https://github.com/jackotom/hongguo-drama/commit/93e694e3f4ab)：按实际请求签名，并在空响应时尝试备用官方主机及有限频率的匿名设备更新。仍使用本客户端的 Kotlin 签名实现。

2026-11-13 播放协议更新参考：

- jackotom/hongguo-drama [`v7.1`](https://github.com/jackotom/hongguo-drama/tree/bdab9d6158e07524f234f88c1168f20baa2cd507)，`src/native/app-source.js`、`playback-signature.js`：播放专用 Argus/Ladon 签名、当前 video-tab GET 接口、空响应时有界回退 gzip POST、逐次匿名播放身份及模型解析。搜索和账号继续使用原签名。
- `PlayerSigner.kt` 精简移植自 N3urda/hongguoTV [`7444bb01`](https://github.com/N3urda/hongguoTV/tree/7444bb01aec7b0420740103e551c45f1f66101c9) 的 `Argus.kt`；原文件注明来源为 GPL-3.0-only 的 [ch6vip/fqapp](https://github.com/ch6vip/fqapp) `rust/src/sign/{argus,simon,ladon,protobuf}.rs`。仅保留播放所需编码和签名，不引入注册期旧 Gorgon 或解码调试功能。
- 固定签名测试向量同源于上述 N3urda `PlayerSignTest.kt` 和 hongguo-drama `playback-signature.test.cjs`，不使用实现自签结果作为期望值。

2026-11-22 播放 V5 GET 协议修复参考：

- N3urda/hongguoTV [`18c37c2afd0567520135abcae312352542f09083`](https://github.com/N3urda/hongguoTV/tree/18c37c2afd0567520135abcae312352542f09083)，`Signer.kt`、`AesV3.kt`、`V5Constants.kt`：V5 摘要、签名封装和协议专用 carrier。新增独立 `PlaybackV5Signer.kt`，不改变搜索、账号与旧 POST 的签名实现。上述文件到核对的 `ac3a1e2e866b2a917651575ba507adfe62344932` 未变化。
- jackotom/hongguo-drama [`92df757ed7be8ea658ee274a6a429b77f49e54e8`](https://github.com/jackotom/hongguo-drama/tree/92df757ed7be8ea658ee274a6a429b77f49e54e8)，`src/native/playback-v5.js`、`app-source.js`：当前 video-tab GET 的设备参数、三个 V5 请求头、最终查询串及空字节正文摘要。Kotlin GET 集成同时核对 N3urda/hongguoTV `1782dda` 的 `MobilePlayback.videoTabRequest`。
- `signing-v5-f13.json`、`signing-v5-carrier.json` 保留上述固定 Kotlin 提交的独立测试向量；`playback-v5-get.json` 由固定 JS 提交配合合成设备身份和固定随机数生成，覆盖完整 GET 请求。夹具不包含真实账号、设备身份或签名媒体地址。
- 以上移植继续使用 GPL-3.0-only；APK 不包含参考 SDK、Node 运行时或 JavaScript 引擎。
- 新增缓存回归的两段 AVC MP4 为本项目用 FFmpeg 生成的纯色测试样本，生成参数和用途见 `core/src/test/resources/media/README.md`。

2026-11-22 连播兼容片源修复参考：

- N3urda/hongguoTV [`ac3a1e2e866b2a917651575ba507adfe62344932`](https://github.com/N3urda/hongguoTV/tree/ac3a1e2e866b2a917651575ba507adfe62344932)，`MobilePlayback.kt`、`ContentRepository.kt`、`PlaybackModels.kt`：GET 仅提供 ByteVC2 时，保留同一匿名设备身份，向官方备用域名的当前 player 接口请求 `device_level=1` 的兼容模型。本分支只增加一次该 POST；空响应沿用原处理，业务拒绝、无效密钥及解密失败不触发新的兼容回退。
- POST 延用上述独立 V5 签名器，对实际发送的 gzip 字节计算摘要并使用签名器返回的最终 URL；`playback-v5-post.json` 由上述固定 `92df757` 的未修改 JS 实现配合合成设备身份、固定 gzip 字节和固定随机数生成，覆盖四种时间戳变体的完整 POST 请求。原 GET 向量保持不变。新增移植继续以 GPL-3.0-only 发布。

2026-10-17 对照 jackotom/hongguo-drama `v1.73` / [`84b6e88e65374942c123a53c7d6ad9e78bcd101b`](https://github.com/jackotom/hongguo-drama/tree/84b6e88e65374942c123a53c7d6ad9e78bcd101b)，播放接口实现相对上述版本未变化。参考其有限重试、取消与完整响应保护思路，为本客户端的内容及分段 GET 请求增加短退避；未引入桌面端运行时依赖。具体差异见 [核对记录](../docs/research/2026-10-17-upstream-iteration.md)。

其他依赖：

- ZXing core（本机生成手机输入与更新二维码）：https://github.com/zxing/zxing — Apache-2.0
- Kotlin 标准库：https://github.com/JetBrains/kotlin — Apache-2.0
- AndroidX Media3（含 `media3-exoplayer` / `media3-effect` / `media3-ui`）：https://github.com/androidx/media — Apache-2.0
- AMD FidelityFX CAS（Contrast Adaptive Sharpening 着色器算法参考）：https://github.com/GPUOpen-Effects/FidelityFX-CAS — MIT
- AMD FidelityFX FSR 1.0（EASU / RCAS 着色器算法参考）：https://github.com/GPUOpen-Effects/FidelityFX-FSR — MIT
- Qualcomm Snapdragon Game Super Resolution 1（SGSR 1 空间超分着色器算法参考）：https://github.com/SnapdragonGameStudios/snapdragon-gsr — BSD-3-Clause
- Anime4K（漫剧解析式去模糊与高光钳位算法参考）：https://github.com/bloc97/Anime4K — MIT
- OkHttp / Okio：https://github.com/square/okhttp / https://github.com/square/okio — Apache-2.0
- Bouncy Castle SM3：https://github.com/bcgit/bc-java — MIT
- jsoup（仅解析官网 HTML，不执行网页脚本）：https://jsoup.org/ — MIT
- Android desugar_jdk_libs：https://github.com/google/desugar_jdk_libs — GPL-2.0 with Classpath Exception
- org.json（仅 JVM 工具，APK 使用 Android 内置实现）：https://github.com/stleary/JSON-java — 公有领域声明
- JUnit（仅测试）：https://github.com/junit-team/junit4 — EPL-1.0

应用图标和 TV banner 沿用本仓库素材。这里的应用不是内容平台官方客户端。

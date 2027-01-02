# 红果客厅影院 设计规范

更新：2027-01-01

## 方向
- **C 骨架（折叠书脊 + 横排剧目情报砖）+ A 配色（深松烟青绿暗房 + 麦穗暖金）**：拆掉顶层导航栏、固定左频道栏与 98dp 顶部预览横幅，将 83% 电视安全区直接还给 `3×4 = 12` 部免移焦左图右文情报砖；7 大入口收拢为左侧 48dp 折叠图标书脊，聚焦时以 0 重排浮层抽屉原地展开。（用户确认，替代 2026-10-14 旧版 5/7 列竖海报墙与冷蓝黑配色）
- Android TV 端沿用 Kotlin 原生 View、RecyclerView、OkHttp 与 Media3，不引入界面框架或网页容器；Apple TV（tvOS）端沿用同一套视觉与信息骨架，原生 SwiftUI + AVFoundation 实现。（用户确认）

## 品牌资产（不动）
- 名称「红果客厅影院」完整保留，居各页顶条右端与抽屉顶部，不独占一整行。（用户确认）
- 红果果实播放图标（`kotlin-tv/app/src/main/res/drawable/app_icon.xml`）。（用户确认）

## 语义角色
共享视觉令牌集中在 `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/TvStyle.kt`，并与 `kotlin-tv/app/src/main/res/values/styles.xml` 保持同步：
- `background` / `surface` / `panel` / `raised` / `selected` / `outline`：深松烟青绿暗房五阶明度表面（反衬暖色短剧封面，LCD 阶梯满足 `surface/bg >= 1.14`、`raised/surface >= 1.25`、`outline/bg >= 2.20`）。（用户确认配色方向，阶梯数值 Agent 推断）
- `accent` / `onAccent`：麦穗暖金用于焦点 3dp 外框、4dp 左侧灯柱、激活标签、续播文字与观看进度条（聚焦对比度 `>= 10:1`、饱和度 `< 80%`）。（用户确认）
- `urgent` / `urgentText`：红果绯红仅用于「新增 N 集」追更实心签与高优先提示。（Agent 推断）
- `comicAccent`：漫剧模式灯柱与模式切换标识专用青瓷色，与短剧暖金形成跨片库瞬时区分。（Agent 推断）
- 字体与排印：系统 Noto Sans CJK 与等宽数字；单砖内建三阶梯（14.5–15sp Medium 双行剧名 → 13sp 语义状态与等宽内联榜号 → 13sp 灰阶题材），全站禁用低于 13sp 文字与缩放动画（scaleX、scaleY）。（Agent 推断）
- 焦点与零重排铁律：所有页面保留 5% 电视过扫描安全边距；焦点切换使用预分配 `StateListDrawable`（`0 requestLayout`、`0` 逐帧 Drawable 分配、`0` 阴影、网格封面禁用 `clipToOutline`）。（用户确认技术底线）

## 可用组件
- `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/TvStyle.kt`：全站色板、字号常量、`brickBackground`、`drawerItemBackground`、`filterPillBackground`、`whisperBackground`。
- `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/TvSpineShell.kt`：48dp 折叠图标书脊与 208dp（1.4 倍字号为 240dp）INVISIBLE 与 VISIBLE 零重排覆层导航抽屉。
- `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/PosterWaterfallView.kt`：零卡顿横排情报砖瀑布流（标准字号 3×4 共 12 部、1.4 倍字号 3×3 共 9 部；左侧 FIT_CENTER 无裁切封面、右侧完整双行剧名+内联排行号/集数+标签+进度条；4 边焦点钳制与缓存视图恢复）。
- `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/HomeScreen.kt`：`SeriesPreview(whisper = true)` 28dp 底部焦点微条，以及首页顶边单行频道条 + `3×4` 瀑布流。

## 遥控器与交互规则
- 主剧目墙首列（Col 0）按左键原地展开 208dp 书脊抽屉；按右键或返回关闭抽屉并精确回归原剧目砖。（用户确认）
- 顶边筛选条最左项按左键止位防穿透，避免回滑频道时误开抽屉。（Agent 推断）
- 频道与分类切换沿用“上下左右移焦、确认切换”防误触；瀑布流深翻按返回执行两段式返回（先回顶/聚焦筛选条，再按开书脊，首页抽屉再按退出）。（Agent 推断）
- 短按确认进详情或直接续播，长按确认与 `MENU` 键并列呼出片单管理。（用户确认基线）

## 样板页面
- `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/HomeScreen.kt`：Android TV 首页 C+A 完整样板（已迁完）。
- `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt`：Android TV 全局 `TvSpineShell` 与分类、排行榜、收藏、最近观看、搜索、合集、设置全 7 页同步迁完。
- `appletv-native/App/TvSpineShell.swift`、`appletv-native/App/DramaBrickView.swift`、`appletv-native/App/TvScreens.swift`、`appletv-native/App/TvPlayerView.swift`：Apple TV（tvOS 17+）原生 SwiftUI + AVFoundation 同源 C+A 完整落地（复用 `ios-native/Sources/HongguoCore`）。

## 用户取舍
- 2027-01-01：对比现状（5 部）与 A/B/C 三方案实渲图后，用户明确选定 **「C 的骨架 + A 的配色」**，并要求分两步走：先完成 Android TV 重构与测试，再开发原生 Apple TV（tvOS）版。（用户确认）

## 不要做
- 不用 98dp 顶部预览横幅或大横幅挤走首屏剧目，不加自动播放预览，不恢复分页按钮。（用户确认）
- 不用生成海报替换真实封面，不裁切封面文字（必须 FIT_CENTER），不编造评分或推荐理由。（用户确认）
- 不劫持遥控器 MENU 键（始终归属片单管理），不将主壳设为 GONE（离场通过 removeView 摘除）。（Agent 推断）

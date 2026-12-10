# 红果账号登录与云端同步说明

用户目标：用本人红果/抖音账号扫码登录红果 TV，在电视端同步红果云端收藏（含收藏夹）、观看历史及续播位置，同时保持纯 APK 安装，无需自行部署服务端。

## 当前实现

1. **红果官网扫码登录（`QrLoginClient.kt`）**
   - 通过 `https://hongguoduanju.com/passport/web/get_qrcode/` 与 `check_qrconnect/` 完成手机红果 App 扫码确认登录，获取会话 Cookie 并调用 `/passport/account/info/v2/` 校验 `user_id`；
   - 会话凭据通过 Android Keystore AES-GCM 加密保存在 `AccountVault`（`official-account-v1`）中，请求严格锁定官方 HTTPS 域名且禁止重定向与 Cookie 泄漏。
2. **观看历史与续播进度同步（`CloudHistoryClient.kt` / `CloudHistoryState.kt`）**
   - 读取 `/reading/bookapi/read_history/list/v` 与 `/reading/bookapi/read_progress/get/v`，并将电视端播放进度通过 `/reading/bookapi/read_history/update/v` 与 `/reading/bookapi/read_progress/upload/v` 写回云端；
   - 支持本地防抖队列与剧集元数据（`plan/v` / `multi_video_detail/preload/v1`）补全，按账号 `userId` 哈希隔离存储于 `official-history-v1`，退出登录立即切回游客本地记录。
3. **云端收藏与官方收藏夹同步（`CloudHistoryClient.kt` / `CloudFavoritesState.kt`）**
   - 书架主接口优先读取 `/reading/bookapi/bookshelf/video/list/v1/?target_user_id=<uid>`，空结果或异常时回退 `/reading/bookapi/bookshelf/video/info/v1/`（`code: 0, data: null` 按空书架处理）；
   - 官方收藏夹读取 `POST /reading/distribution/bookshelf_folder/list/v1/` 与 `POST /reading/distribution/bookshelf_folder/detail/v1/`，合并去重并保留 19 位 `series_id` 精确字符串与所属收藏夹标签；
   - 电视端收藏/取消收藏通过 `POST /reading/bookapi/bookshelf/video/update/v1/` 双向写回云端（支持离线队列待同步与登录后合并游客本地收藏），并在「收藏」页提供按官方收藏夹筛选。
4. **电视端快捷入口**
   - 「收藏」「最近观看」页顶部均提供直接的「扫码登录同步 / 红果账号」入口，「设置」页保留完整账号管理弹窗。

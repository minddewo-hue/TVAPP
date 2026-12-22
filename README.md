# Family TV Player（小小放映室）

面向家庭儿童观看场景的策展型 Android TV 播放器：服务端负责多源发现、字幕增强 5D 大模型审核、渐进式兴趣推荐与成长激励；电视端基于原生 Java + Jetpack Media3 (`ExoPlayer`) 提供无广告、Kiosk 防跳出、闲时预缓存秒播与大屏遥控体验。

公网部署与反向代理细节可参阅 [docs/FAMILY_TV_PUBLIC_PLAN.md](docs/FAMILY_TV_PUBLIC_PLAN.md)，推荐与审核设计参阅 [docs/SMART_RECOMMEND_DESIGN.md](docs/SMART_RECOMMEND_DESIGN.md)。

---

## 核心架构

- **服务端（`server/`）**：
  - 基于 **Node.js 22.5+ / 24+ 零第三方 npm 依赖**（使用内置 `node:http`、`node:sqlite`、`node:test`、全局 `fetch` 与 `WebSocket`）。
  - **统一 SQLite 存储（`server/data/family-tv.db`，WAL 模式）**：集中管理配置、片库、多档案审核结论（`review_verdicts`）、待复核队列（`review_queue`）、字幕缓存（`subtitles_cache`）、观看历史与进度（`watch_history`）、互动答题（`challenges`）、探索护照账本（`growth_ledger`）及每日餐桌话题（`daily_digests`），启动时自动迁移旧版 JSON 数据。
  - **多源发现与流媒体中转**：默认启用 `TV_SOURCES=bilibili,youtube`（可通过环境变量加入 `douyin`），配合 `yt-dlp`、`ffmpeg` 及受控本地 Chrome CDP 抓取候选与字幕；支持 HTTPS 直连、Range 文件流、`HEAD` 探测与并发受限的实时音视频合流，内置 DNS 级 SSRF 防护与原生 `/tv` 反向代理前缀支持。
- **Android 客户端（`android/`）**：
  - 标准 **Gradle 8.14 + Android Gradle Plugin 8.11 + Jetpack Media3 (`ExoPlayer`) + OkHttp** 构建，最低支持 Android 6.0（API 23），目标 API 35。
  - 提供 4 个构建变体（Product Flavors）：`tv`（正式电视 Kiosk 包）、`tvTest`（电视并存测试包）、`phone`（手机安全测试包，编译期移除 `HOME` 桌面与 Kiosk 服务）、`preview`（独立预览包），同时保留一键构建脚本 `build.ps1`。
  - 双 `OkHttpClient` 物理隔离自家 API 凭据（按服务器 Origin 独立生成 256-bit 密钥并由 Android `KeyStore` AES-GCM 加密存储）与第三方 CDN 媒体请求，跨域重定向自动剥离敏感头。
- **Web 管理与遥控端（`server/public/`）**：
  - `http://<server-ip>:8787/`：手机优先的家长控制台（**今天 / 选片 / 规则 / 我的**），支持 `HttpOnly` 安全会话登录、SSE 实时状态同步、今日餐桌聊天话题卡、好习惯探索星奖励、UP 主订阅与待复核审批。
  - `http://<server-ip>:8787/advanced`：技术运维后台（片源连通性诊断、平台登录 Cookie 同步、L2/L3 模型与预算配置、本地媒体库扫描、字幕编辑与崩溃日志）。
  - `http://<server-ip>:8787/remote`：手机遥控器页（多电视切换、播放控制、进度跳转、队列选片与多源搜索）。

---

## 观看管控与成长激励规则

1. **无每日总额硬限，采用“作息时段 + 连续 30 分钟护眼休息”**：
   - 不设每日总分钟数上限，避免孩子因“抢着把额度看完”产生焦虑。
   - **连续观看满 30 分钟**，电视自动暂停并弹出 90 秒不可跳过的 **护眼休息弹窗**（期间屏蔽蓝牙/遥控器媒体键穿透播放；暂停或回到首页休息满 10 分钟后连续计时自动清零）。
   - **作息时段管控**：家长可在“规则”页配置工作日、周末可看时间段与睡觉时间（支持强制锁屏或仅提醒）；电视端会将时段规则缓存至本地，**断网离线状态下同样生效**，且禁看时段不会清空本地离线片库快照。孩子在禁看时段按确认键可向家长发送延时申请，家长可在“今天”页一键临时解禁。
2. **片尾行为双独立开关（家长可配）**：
   - **单集播完自动连播下一集（`playback.autoPlayNext`）**：开启后片尾自动衔接同系列下一集或推荐节目；关闭后播完自动平静返回首页选片。
   - **播完弹出趣味探索答题卡（`playback.postWatchQuiz`）**：开启后片尾弹出 1 道基于视频内容与字幕生成的 60 秒互动小挑战，参与/答对可获探索星；关闭后播完直接按连播设置进入下一集或回首页。
3. **探索护照与餐桌话题**：
   - 完整看完节目（`+1` 星）、完成探索挑战（`+1~2` 星）、追完整个系列（`+5` 星勋章）以及家长在“今天”页点击 **好习惯探索星**（户外运动 / 自主阅读 / 按时完成作业，`+2` 星）均计入孩子的探索护照等级。
   - 家长端“今天”页根据当日真实观看记录自动生成 1~2 条费曼式 **今晚餐桌聊天话题**。

---

## 快速启动

### 1. 启动服务端

环境要求：**Node.js 22.5+（推荐 Node.js 24 LTS）**、Google Chrome（用于可选平台登录/抖音搜索），以及 PATH 中的 `yt-dlp` 与 `ffmpeg`。

在 `server/.env` 中配置管理员口令与大模型参数：

```ini
ADMIN_TOKEN=请替换为至少32位随机字符串
LLM_BASE_URL=https://api.example.com/v1
LLM_API_KEY=sk-...
LLM_MODEL=qwen4
TV_SOURCES=bilibili,youtube
```

启动服务：

```powershell
cd server
node server.js
```

公网反向代理（支持挂载在根路径 `/` 或 `/tv/` 子路径下）请设置 `PUBLIC_MODE=1`（强制 HTTPS、32 位以上 `ADMIN_TOKEN` 与电视配对码准入），或使用守护中继脚本：

```powershell
powershell -ExecutionPolicy Bypass -File .\tools\start-tv-relay.ps1
```

运行自动化测试集：

```powershell
cd server
npm test
```

### 2. 构建 Android 客户端

环境要求：**JDK 21** 与 **Android SDK（Platform 35 / Build-Tools 35.0.0）**。支持通过 `build.ps1` 或直接运行 `android/gradlew.bat` 构建：

```powershell
$env:ANDROID_HOME = 'D:\android_sdk'

# 1. 正式电视包 -> build/family-tv.apk (com.familytv.player, Kiosk 开启)
powershell -ExecutionPolicy Bypass -File .\build.ps1

# 2. 电视并存测试包 -> build/family-tv-test.apk (com.familytv.player.test)
powershell -ExecutionPolicy Bypass -File .\build.ps1 -TestBuild

# 3. 手机安全测试包 -> build/family-tv-phone.apk (移除 HOME 桌面与 Kiosk)
powershell -ExecutionPolicy Bypass -File .\build.ps1 -PhoneTest

# 4. 独立预览包 -> build/family-tv-preview.apk (com.familytv.player.preview)
powershell -ExecutionPolicy Bypass -File .\build.ps1 -Isolated

# 运行 Android JVM 单元测试
.\android\gradlew.bat -p android testTvReleaseUnitTest
```

> 本地部署服务器地址与正式签名证书可写入 gitignore 的 `local.properties`（参考 `local.properties.example`）。

---

## 电视端遥控交互与家长门禁

- **首页与浏览**：开机默认进入全屏首页（继续观看、今日精选、专题货架、收藏与探索护照）；支持分类首帧浏览器与五列封面墙。设备闲置且处于非计费网络时，`IdleCacheManager` 自动后台缓存片库并在前台点播时毫秒级让路。
- **播放控制**：确认键暂停/继续；左右键快退/快进 10 秒；**上下键呼出底部可获焦控制栏**（返回选片、快退/快进 10 秒、播放/暂停、选集/队列、下一集、不感兴趣、菜单）；返回键直接回到选片首页。
- **Kiosk 模式与家长 PIN 门禁**：
  - 正式电视包作为默认 `HOME` 桌面运行，结合 `lockTaskMode` 与 `KioskAccessibilityService` 防止跳出到第三方应用；首次启用可执行：
    ```powershell
    powershell -ExecutionPolicy Bypass -File .\tools\enable-kiosk.ps1
    ```
  - 菜单中所有管理与维护操作（**服务端设置、本机缓存管理、设备锁定/无障碍设置、删除当前视频、修改家长密码、自动连播/观后挑战开关、崩溃日志、退出播放器返回电视桌面**）均受 **家长 PIN 码** 保护（加盐 SHA-256 存储、固定 6 位掩码防猜长度、连续输错 5 次冷却 30 秒；解锁后保留 2 分钟管理会话，返回首页或开播即自动重新上锁）。

---

## OTA 自动升级发布

使用相同签名证书构建更高 `versionCode` 的 APK 后执行：

```powershell
# 仅本地生成签名清单与产物
powershell -ExecutionPolicy Bypass -File .\tools\publish-update.ps1

# 同步推送至配置的中继发布服务器
powershell -ExecutionPolicy Bypass -File .\tools\publish-update.ps1 -Deploy
```

`SignUpdateManifest.java` 会生成包含 APK 大小、`sha256`、`publishedAt` 与 `SHA256withRSA` 签名的 `version.json`。客户端回到前台或手动检查更新时会自动校验签名与证书指纹，并在 Android 12–15 上正确处理系统安装确认会话。

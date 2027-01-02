# WebDAV 内置同步 · Fork 迭代与变更说明

> 本文件记录 `liuxiao4538/KeePassWD` 相对上游 `4.6.3` 的 WebDAV 迭代。按**新增（Add）/ 修改（Change）/ 删除（Remove）/ 修复（Fix）**分类，便于逐版回溯。设计依据与外部故障案例见 Obsidian 资料库 `KeePassDX-WebDAV-研究.obsidian`（入口 `[[00-总览与结论]]`）。

## 一、迭代总览

| 版本 | Commit | 主题 | 测试 | 产物 |
|---|---|---|---|---|
| `4.6.3-webdav-test1` | `72bc8d7` | 首次内置 WebDAV 同步层（ETag 条件写、冲突合并） | 117 项单元测试通过 | [Release test1](https://github.com/liuxiao4538/KeePassWD/releases/tag/4.6.3-webdav-test1) |
| `4.6.3-webdav-test2` | `e91eb02` | PROPFIND 目录浏览器与文件选择，修复严重交互缺陷 | 120 项单元测试通过 | [Release test2](https://github.com/liuxiao4538/KeePassWD/releases/tag/4.6.3-webdav-test2) |
| `4.6.3-webdav-test2` (docs) | `727138b` | 补齐仓库迭代与增删修改说明 | — | `WEBDAV-ITERATIONS.md`、`CHANGELOG` |
| `4.6.3-webdav-test3` | `eea164c` | 修复按钮崩溃回首页与配置丢失、三按钮职责分离、真正更新版本号 | 120 项单元测试通过 | [Release test3](https://github.com/liuxiao4538/KeePassWD/releases/tag/4.6.3-webdav-test3) |
| `4.6.3-webdav-test4` | `2ee7c48` | 开发模式与本地诊断日志、WebDAV PROPFIND 兼容加固 | 121 项单元测试通过 | [Release test4](https://github.com/liuxiao4538/KeePassWD/releases/tag/4.6.3-webdav-test4) |
| `4.6.3-webdav-test5` | `5599382` | 改用 OkHttp 修复 PROPFIND 501、适配坚果云无引号 ETag 修复 PUT 412；真实坚果云端到端验证通过 | 122 项单元测试通过 | [Release test5](https://github.com/liuxiao4538/KeePassWD/releases/tag/4.6.3-webdav-test5) |
| `4.6.3-webdav-test6` | `46ae0ba` | 修复状态栏碰撞、应用与界面显示名称改为 KeePassWD | 122 项单元测试通过 | [Release test6](https://github.com/liuxiao4538/KeePassWD/releases/tag/4.6.3-webdav-test6) |
| `4.6.3-webdav-test7` | `cbe4c85` | 直连坚果云读写提速：连接池复用、预认证 Basic、条件 GET 304、点击预取 | 126 项单元测试通过 | [Release test7](https://github.com/liuxiao4538/KeePassWD/releases/tag/4.6.3-webdav-test7) |
| `4.6.3-webdav-test8` | `a42227a7` | 借 Floccus 思路改为本地权威副本 + 基线快照 + 后台双向同步，打开/保存均 0 网络等待 | 139 项单元测试通过 | [Release test8](https://github.com/liuxiao4538/KeePassWD/releases/tag/4.6.3-webdav-test8) |
| `4.6.3-webdav-test9` | `8d43fdc1` | 保存彻底解耦（真·静默上传）、回前台/定时后台同步、同步状态与立即同步 | 142 项单元测试通过 | [Release test9](https://github.com/liuxiao4538/KeePassWD/releases/tag/4.6.3-webdav-test9) |

---

## 二、`4.6.3-webdav-test9`（当前版本）

### 背景：用户确认 A+B+C 优化

> 「可以，按 A+B+C 迭代 test9。」
> 针对 test8 残留的三处等待感：保存仍 `awaitPendingSync()` 等一次后台 PUT；另一台设备改动需下次打开才生效；静默同步缺少状态可见性。

### 新增（Add）

- `database/.../webdav/WebDavSyncScheduler.kt`：每 15 分钟 `AlarmManager.setInexactRepeating`（`ELAPSED_REALTIME_WAKEUP`）+ `WebDavSyncReceiver`，无需前台服务与精确闹钟权限；进程被拉起后先 `initialize()` 再触发全量同步。
- `WebDavSyncManager`：`knownUris` 持久化（`filesDir/webdav-known-uris.txt`，上限 50 条，仅保存不含凭据的 `webdav://` 虚拟 URI）、`syncAllKnown()`、`requestForegroundSync()`（30 秒节流）、`requestBackgroundSyncForAll()`、`pendingSyncs` 按 URI 跟踪。
- `AppLifecycleObserver`：回前台触发 `requestForegroundSync()`，退到后台触发 `requestBackgroundSyncForAll()`。
- `WebDavSettingsActivity` / `WebDavFileBrowserActivity`：同步状态区块（文件名、状态、上次同步时间、最近错误）与「立即同步」按钮；中英文字符串 11 条。
- `WebDavMirrorSyncTest` 新增 3 项测试：保存不等待慢速 PUT、回前台同步拉取远端变更、已知 URI 跨初始化持久化；总计 **142 项单元测试通过**。

### 修改（Change）

- `SaveDatabaseRunnable`：保存时为主凭据与硬件密钥响应建立**独立副本**交给后台合并闭包，由 `onComplete` 无论成败立即 `clear()`；`onFinishRun()` 不再 `awaitPendingSync()`、不再等待同步结果上报错误——本地原子落盘即返回，WebDAV 上传完全静默。
- `WebDavSyncManager.awaitPendingSync()`：由单个 `AtomicReference<Future>` 改为遍历所有在途同步任务，供测试与旧同步入口使用。
- `app/build.gradle.kts`：`versionCode = 46309`、`versionName = "4.6.3-webdav-test9"`。

### 删除（Remove）

- 删除 `SaveDatabaseRunnable.onFinishRun()` 中的 `awaitPendingSync()` 与同步状态 `setError()` 阻塞判断（同步结果改为状态可见）。
- 删除 `SaveDatabaseRunnable.webDavTargetUri` 字段（后台同步不再依赖保存任务生命周期）。

### 修复（Fix）

- 保存按钮需等坚果云 PUT 完成才返回的问题（服务端 PUT 延迟 1200 ms 时，提交本地保存 < 400 ms 返回）。
- 多设备间「另一台改了、这台要下次打开才看到」的滞后：回前台与 15 分钟定时同步提前把远端变更合入本地镜像。
- 静默同步失败无感知：设置页与文件浏览器可见 `已同步 / 待上传 / 远端有更新 / 冲突 / 同步失败` 与错误详情，并可手动立即同步。

### 验证

- `:database:testDebugUnitTest`：**142 项单元测试通过**；`:app:assembleLibreDebug` 构建成功。
- APK 核验：`application-label:'KeePassWD'`、`versionCode='46309'`、`versionName='4.6.3-webdav-test9'`、`WebDavSyncReceiver` 已在 Manifest 注册。

---

## 三、`4.6.3-webdav-test8`（已归档）

### 背景：用户设想

> 「我是想借 floccus 的思路同步数据。」

Floccus 的本质不是「少读几次 WebDAV」，而是**把设备本地数据升格为权威副本，WebDAV 只当同步中转**：本地书签 + 上次同步缓存快照 + 远端文件三方比较，变更事件与 15 分钟定时触发后台双向同步，`.lock` + `If-Match` 防并发，默认策略为双向合并。

### 关键差异与映射

| Floccus | KeePassWD（test8） | 说明 |
|---|---|---|
| 浏览器原生书签（本地主副本） | `filesDir/webdav-mirror/<configId>/<hash>/<name>.kdbx` | 持久化，系统清缓存不会丢 |
| 上次同步缓存快照 `cacheTree` | `<name>.kdbx.base` + `<name>.kdbx.etag` | 上次与云端一致的密文与 ETag |
| 三方 diff 合并（XBEL XML 逐条） | `WebDavMirror.decide()` 哈希三方判定 + `database.mergeData()` 语义合并 | `.kdbx` 是加密二进制，密文层无法逐条 diff；解密后按条目 UUID 合并 |
| `.lock` 锁文件 + `If-Match` | 单线程串行执行器 + `If-Match` CAS | 坚果云对 `LOCK`/`MOVE` 支持不稳定，CAS + 语义合并更可靠 |
| 变更事件 + 15 分钟定时触发 | 打开/解锁、保存、文件选择预热触发后台同步 | 不引入 WorkManager（minSdk 19 约束） |

### 三方状态机（WebDavMirror）

| 本地 vs 基线 | 远端 vs 基线 | 判定 | 动作 |
|---|---|---|---|
| 相同 | 相同（304） | `NO_OP` | 无请求 |
| 不同 | 相同（304） | `UPLOAD` | `PUT If-Match: baseETag` 上传本地副本，成功后更新基线 |
| 相同 | 不同（200） | `DOWNLOAD` | 原子替换本地副本与基线，更新 ETag |
| 不同 | 不同（200） | `MERGE` | 有主凭据时 `database.mergeData()` 合并后 CAS 写回；无凭据时落 `.conflict-*.kdbx` 副本并标记 `CONFLICT`，绝不盲覆盖 |

### 新增（Add）

- `database/.../webdav/WebDavMirror.kt`：纯函数三方判定 + SHA-256，7 项单元测试。
- `WebDavSyncManager`：持久本地权威副本、`baseFile`/`etagFile`/`stateFile` 三件 sidecar、`SyncStatus`（SYNCED / PENDING_UPLOAD / REMOTE_UPDATE / CONFLICT / ERROR）、`getSyncState()`、`commitLocalThenSync()`、`requestBackgroundSync()`、`awaitPendingSync()`、`uploadWithCas()`、单线程串行 `syncExecutor`。
- `WebDavMirrorSyncTest.kt`：5 项 Robolectric 端到端镜像同步测试（本地读 0 请求、本地改上传、远端改下载、双方改合并、无凭据冲突副本）。
- 旧 `cacheDir/webdav` → `filesDir/webdav-mirror` 一次性迁移（含 `.etag` 转基线）。

### 修改（Change）

- `WebDavSyncManager.openInputStream()`：由内联条件 GET 改为**直接返回本地权威副本（0 网络请求）**，随后调度后台镜像同步；首次无副本时 `downloadInitial()` 建立本地副本、基线与 ETag。
- `WebDavSyncManager.prefetch()`：PROPFIND ETag 命中基线时 0 请求，否则后台同步。
- `SaveDatabaseRunnable`：WebDAV 保存改为 `commitLocalThenSync()`（本地立即落盘，后台追平）；`onFinishRun()` 先 `awaitPendingSync()` 再清理 `mMasterCredential`，确保冲突合并能拿到主凭据；若同步状态为 `CONFLICT`/`ERROR` 则 `setError()` 上报，避免静默失败。
- `app/build.gradle.kts`：`versionCode = 46308`、`versionName = "4.6.3-webdav-test8"`。

### 删除（Remove）

- `WebDavSyncManager.FRESH_WINDOW_MS` 3 秒新鲜窗口与 `freshUrl`/`freshUntilMs`：本地样本已是权威，不再需要短时间窗口去重。
- `openInputStream()` 内联的 `HEAD`/`GET If-None-Match` 校验逻辑（统一迁至后台 `syncOnce()`）。
- `cacheDir` 作为权威副本的角色（保留 `.conflict-*.kdbx` 冲突副本目录）。

### 修复（Fix）

- 系统清理 `cacheDir` 会丢失本地副本的风险：权威副本迁至 `filesDir` 并做一次性迁移。
- 异步保存下主凭据被提前清理导致无法合并：由 `awaitPendingSync()` 保证顺序。
- 后台无凭据时双方同时修改：保留本地副本、生成 `.conflict-*.kdbx` 副本并上报 `CONFLICT`，不盲覆盖远端。

### 验证

- `:database:testDebugUnitTest`：**139 项单元测试通过**（含 5 项 Robolectric 三方同步端到端测试）；`:app:assembleLibreDebug` 构建成功。
- APK 核验：`application-label:'KeePassWD'`、`versionCode='46308'`、`versionName='4.6.3-webdav-test8'`。
- 传输层沿用 test7 已真实坚果云验证的 OkHttp 实现，本轮未改动协议层与用户真实 `.kdbx`。

---

## 四、`4.6.3-webdav-test7`（已归档）

### 背景：用户实测反馈

> 「应用打开 webdav 上面的文件加载时间有点长，同时保存回去加载也比较慢。看看别人相关项目有没有比较好的方法？就是直接直连坚果云服务器进行读取写入。」
> 「图标问题……UI……目前还没有比较好的方案，所以暂时待定。先优先解决第一点，快速读取和快速保存。」

本 fork 已是**直连 WebDAV**（不经 DAVx5 / SAF 挂载）；慢在网络层实现。对照其他项目与坚果云真实协议行为后，定位到 4 个可消除的额外往返：

| 项目 / 资料 | 做法 | 对本版的启示 |
|---|---|---|
| KeePassium 官方 WebDAV 指南 | 直连 WebDAV 客户端完全掌控传输，比经 iOS Files / 第三方 App 可靠得多 | 保持直连，不回到挂载方案 |
| Keepass2Android v1.15-r3 | 引入后台同步：用内部缓存副本加载/保存以提速，之后再与远端同步；内置缓存 + 哈希校验 + 冲突处理 | 本地缓存 + 条件校验 + 点击时预热 |
| Strongbox「What is Lazy Sync?」 | 先解锁本地工作缓存实现秒开，再后台同步；并提示可能编辑旧版本的风险 | 只取「缓存预热」，**不采用**先写本地后异步上传，避免破坏本版 CAS 冲突保护与保存结果反馈 |
| 坚果云 WebDAV 实测（本轮） | `HEAD` 不返回 ETag（仅 `Last-Modified`）；`GET` 返回无引号 opaque ETag；`GET If-None-Match: <原样>` → 304；`PUT` 不返回 ETag；目录 PROPFIND 返回逐文件 `getetag` | 用 `GET + If-None-Match` 取代 `HEAD + GET`，原样镜像 ETag；用 PROPFIND 的 ETag 做点击预取 |

### 真实坚果云耗时对比（同一网络，实测）

| 操作 | 旧链路 / 冷连接 | 优化后 / 热连接 |
|---|---|---|
| 新建连接首次请求（TLS 握手） | ~196 ms（每次新建 `OkHttpClient`） | 仅首次 ~196 ms，之后全复用 |
| 预认证（每请求） | 多 1 次 401 RTT ~35 ms | 首请求直接带 `Basic`，0 额外 RTT |
| 未变更数据库打开校验 | `HEAD 401` + `HEAD 200` ≈ 70 ms + 握手 | `GET If-None-Match` → 304 ≈ **52 ms**；命中 PROPFIND ETag 时 **0 请求** |
| 有变更数据库打开 | `HEAD` + `GET` ≈ 108 ms + 握手 | 单次 `GET` ≈ **76 ms**，直接拿新字节 |
| 保存条件写 | `PUT 401` + `PUT` + `HEAD` ≈ 120 ms + 握手 | `PUT If-Match` ≈ **67 ms** + `HEAD` ≈ **42 ms**（仅无 ETag 回退） |

> 说明：以上为纯网络层耗时。KDBX 主密码 KDF（Argon2 / AES-KDF）解密耗时与 WebDAV 无关；本轮只消除网络往返与握手开销。

### 新增（Add）

- `WebDavClient`：按 `(allowSelfSignedTls, connectTimeoutMs, readTimeoutMs)` 缓存共享 `OkHttpClient`，共用 `ConnectionPool(8, 5 min)`；`sharedConnectionPool` / `sharedClients` / `ClientKey`。
- `WebDavClient.getIfChanged(url, expectedETag)`：`GET + If-None-Match`，304 返回 `Response(notModified = true)`；`Response.notModified` 字段；`formatETag()` / `formatHttpDate()` 统一 ETag 引号风格镜像与日期格式。
- `WebDavSyncManager.prefetch(uri, knownETag)`：文件选择时后台预热缓存；若 PROPFIND 的 ETag 与本地缓存 ETag 一致则 0 请求。
- `WebDavSyncManager` 3 秒 `FRESH_WINDOW_MS` 新鲜窗口，避免 `ensureCached` → 主密码页 → 加载的重复校验；保存仍走 ETag CAS，不削弱冲突保护。
- `WebDavClientTest` 4 项新测试：`preAuthenticatedBasicSaves401RoundTrip`、`conditionalGetReturnsNotModifiedOn304`、`conditionalGetMirrorsOpaqueUnquotedEtag`、`sharedClientReusesConnectionPool`。

### 修改（Change）

- `WebDavClient.execute()`：有用户名密码时首请求预认证 Basic；遇 Digest challenge 自动切换 Digest；304 不再视为重定向；`If-Unmodified-Since` 使用统一日期格式。
- `WebDavSyncManager.openInputStream()`：由「HEAD 比对 ETag，再 GET」改为「有真实 ETag → 单次条件 GET（304 复用缓存 / 200 直接用新字节）」；仅当缓存只有 `lastmod:` 回退标记时用 HEAD 比对 `Last-Modified`；不支持 `If-None-Match` 的服务器（501/400/405）回退普通 GET。
- `WebDavSyncManager.openOutputStream()` / `uploadWithAutoMerge()`：成功后标记缓存新鲜，避免保存后立刻打开再校验。
- `WebDavFileBrowserActivity.onEntryClicked()`：点击 `.kdbx` 时启动后台 `prefetch(uri, entry.etag)`，与用户输入主密码并行。
- `app/build.gradle.kts`：`versionCode = 46307`、`versionName = "4.6.3-webdav-test7"`。

### 修复（Fix）

- 304 被 `status in 300..399` 重定向分支误拦截并抛 `Redirect without Location`；改为先排除 304，条件 GET 命中时返回 `notModified = true`，非条件请求收到意外 304 则抛 `WebDavHttpException(304)`。

### 删除（Remove）

- 无文件删除；移除的是每次请求重建 `OkHttpClient` 的 TLS 握手开销、每次 401 往返与冗余 HEAD 请求。临时坚果云探针测试已删除，未触碰用户真实 `.kdbx`。

### 验证

- `:database:testDebugUnitTest`：**126 项单元测试通过**；`:app:assembleLibreDebug` 构建成功。
- 真实坚果云端到端（临时探针，已清理）：`PUT` 创建 → `GET` 取 opaque ETag → `GET If-None-Match` 304 → `PUT If-Match` 条件更新 → `HEAD` → `DELETE` 全部通过，共享客户端实例复用确认。

---

## 五、`4.6.3-webdav-test6`（已归档）

### 背景：用户实测反馈

> 「不错，已可以正常使用。」
> 「查看图片一。上面显示跟状态栏有点撞了。」
> 「我已经安装原作者库里面的 keepassdx，目前两个名称都撞在一起，所以为了方便区分，将名称改为 KeePassWD，界面显示名称和应用显示名称均改为 KeePassWD。」

### 修复（Fix）

| 问题 | 根因 | 修复 |
|---|---|---|
| WebDAV 浏览器顶部标题与状态栏碰撞 | `targetSdk = 36` 强制 edge-to-edge；主题 `windowNoTitle=true` + `android:fitsSystemWindows=false`，WebDAV 页面无 Toolbar 也未处理 WindowInsets，标题直接绘制到状态栏区域 | 新增 `applyWebDavSystemBarsInsets()`，在 `WebDavFileBrowserActivity` 与 `WebDavSettingsActivity` 的 `onCreate` 中显式为 `android.R.id.content` 预留 `statusBars` + `navigationBars` + `displayCutout` insets；同时兼容 Android 15/16 强制 edge-to-edge 与旧版透明系统栏 |

### 修改（Change）

- **应用显示名称**：`values/donottranslate.xml` 中 `app_name` 由 `KeePassDX` 改为 `KeePassWD`；首页大字拼装 `app_name_part2` 由 `DX` 改为 `WD`；`database_default_name` 改为 `KeePassWD Database`。
- **界面显示名称**：56 个 `values*/strings.xml` 共 343 处可见文案中的 `KeePassDX` 统一改为 `KeePassWD`（覆盖权限提示、自动填充登录提示、凭据提供程序、Magikeyboard、通知渠道名等，避免所有系统语言下继续撞名）。
- **版本**：`app/build.gradle.kts` 升为 `versionCode = 46306`、`versionName = "4.6.3-webdav-test6"`。

### 保留（保持不变）

- 所有文件头 GPLv3 许可证注释、`html_about_licence` 中的上游版权署名 `KeePassDX © %1$d Kunzisoft`。
- `*_url` 中的上游 `Kunzisoft/KeePassDX` wiki / issues 链接。
- 样式名 `KeepassDXStyle` 与内部密钥别名 `KeePassDXCredentialProviderHMACKey`（改动会导致既有凭据失效）。

### 删除（Remove）

- 本轮无删除文件；仅移除 WebDAV 页面中标题与状态栏重叠的显示效果。

### 验证

- `:database:testDebugUnitTest`：**122 项单元测试通过**；`:app:assembleLibreDebug` 构建成功。
- `aapt dump badging` 核验 `application-label:'KeePassWD'`、`versionCode='46306'`、`versionName='4.6.3-webdav-test6'`。

---

## 六、`4.6.3-webdav-test5`（已归档）

### 背景：开发模式日志定位到两个真实协议故障

用户开启开发模式后提供日志：

```text
PROPFIND https://dav.jianguoyun.com/dav/KeePass/ depth=1 body=165 auth=-
PROPFIND https://dav.jianguoyun.com/dav/KeePass/ -> HTTP 501 in 209ms wwwAuth=null
```

在沙箱用用户提供的坚果云凭据抓 TLS 明文复现，发现 **`java.net.HttpURLConnection` 在写 PROPFIND 请求体时把请求行静默改成了 `POST /dav/KeePass/ HTTP/1.1`**（`getOutputStream()` 的内部行为），nginx WebDAV 对 POST 返回 501；而不带 body 时方法虽是 PROPFIND，坚果云又要求 PROPFIND 必须带 XML body，返回 403 `OperationNotAllowed`。

修复后继续端到端验证，又发现坚果云 `If-Match` 的一个非标准行为：它发出的 ETag 是不带引号的 opaque 值（如 `mnQfsMdNOq7QjYgb2YovoQ`），按 RFC 7232 加引号后返回 412，原样发送则返回 204。

### 修复（Fix）

| 问题 | 根因 | 修复 |
|---|---|---|
| `PROPFIND` 恒返回 501 | `HttpURLConnection.getOutputStream()` 将带 body 的 `PROPFIND` 改写为 `POST` | `WebDavClient` 传输层改用 OkHttp 3.14.9：`Request.Builder().method("PROPFIND", body)` 原样发送；强制 HTTP/1.1（规避 K2A #747）；OkHttp 3.14.9 支持 minSdk 19 |
| `If-Match` 条件更新恒返回 412 | 坚果云 ETag 不带引号，拒绝带引号的 `If-Match` | 按收到的 ETag 原始格式镜像引号风格：标准带引号 ETag 仍发 `"tag"`，opaque 无引号标签原样发送；CAS 保护不减弱 |
| 无谓的 `allprop` 回退 | 501 被误判为 PROPFIND 请求体兼容问题，重试仍发 POST | 传输层修复后保留回退作为严格 nginx 的兜底，不再被触发 |

### 新增（Add）

- `database/build.gradle.kts`：`implementation("com.squareup.okhttp3:okhttp:3.14.9")`。
- `WebDavClientTest.conditionalPutSupportsUnquotedOpaqueEtag`：验证无引号 opaque ETag 的 CAS 冲突检测与条件更新，全库 **122 项测试通过**。
- **真实坚果云端到端验证**（临时探针，已删除，不触碰用户 `.kdbx`）：
  - `PROPFIND /dav/KeePass/` → 207，列出 `KeePass.kdbx`（291297 B）、`密码.kdbx`（304182 B）、`keepassxc-browser_settings.json`，大小与 ETag 解析正确；
  - `HEAD` / `GET KeePass.kdbx` → 200，291297 字节，KDBX 文件头正确；
  - `PUT` + `If-None-Match: *` 创建探针 → 成功；`GET` 获取 ETag → `PUT` + `If-Match` 条件更新 → 成功；`DELETE` 清理 → 204。

### 修改（Change）

- `WebDavClient`：移除 `HttpURLConnection` / `setRequestMethod()` 反射 hack / `drainQuietly()` / `openConnection()` / `applyPermissiveTls()`，改用 `OkHttpClient` + `okhttp3.Request/Response`；`basicAuth()` 改用 `Credentials.basic(..., UTF_8)`；保留 Basic/Digest 认证、重定向同源策略、ETag CAS、0 字节防护、XXE 防护与全部日志字段。
- `database/build.gradle.kts`：移除 `--add-opens=java.base/java.net=ALL-UNNAMED`（OkHttp 原生支持 PROPFIND）。
- `app/build.gradle.kts`：`versionCode=46305`，`versionName=4.6.3-webdav-test5`。

### 删除（Remove）

- 移除 JVM 单测的 `--add-opens` 反射开放参数及 `WebDavClient.setRequestMethod()` 反射回退代码。

---

## 七、`4.6.3-webdav-test4`（已归档）

### 背景：用户实测「无法连接服务器」与开发模式诉求

> 「如果你想要更直观的体验，而不是我每次给你图片，你最好还是给我软件添加一个开发模式，至少有本地日志可以供你参考，为什么哪里不行？」

由于无法读取用户设备上的系统日志，本版按 **可观测性优先** 原则加入 opt-in 开发模式，把每一次 WebDAV 请求的关键事实落盘到应用私有目录，用户可在设置页一键查看/分享/清空；同时按坚果云、nginx WebDAV、remotely-save 的兼容经验加固 `PROPFIND`。

### 新增（Add）

| 内容 | 文件 | 说明 |
|---|---|---|
| 开发模式开关与本地日志 | `WebDavLogger.kt`（新增）、`WebDavConfig.kt`、`WebDavSyncManager.kt` | 日志写入 `filesDir/webdav-debug.log`，上限 512 KB 自动半量轮转；开机由 `App.kt` → `WebDavSyncManager.initialize()` 恢复开关；`@Synchronized` 保证时间戳格式化线程安全 |
| 日志查看 / 分享 / 清空 UI | `WebDavSettingsActivity.kt`、`activity_webdav_settings.xml`、`strings.xml`、`values-zh-rCN/strings.xml` | 设置页勾选「开发模式」后即可查看可滚动、可选择的日志文本，支持系统分享与清空 |
| 请求/响应诊断字段 | `WebDavClient.kt` | 记录方法、URL、Depth、请求体长度、认证方案（脱敏）、HTTP 状态、耗时、ETag、Last-Modified、WWW-Authenticate、错误摘要与异常类型。密码与 `Authorization` 原文**绝不写入** |
| `PROPFIND` 最小 `allprop` 回退 | `WebDavClient.kt` | 显式属性请求遇 501/400/405 时，自动以 `text/xml` + `<d:propfind xmlns:d="DAV:"/>` 重试一次，兼容严格 nginx 与坚果云网关 |
| 单元测试 | `WebDavClientTest.kt` | `propfindFallsBackToAllpropOn501`，全库 121 项通过 |

### 修改（Change）

| 问题 | 修改前 | 修改后 |
|---|---|---|
| 请求体发送时机 | 写 body 前先 `connection.connect()` | 移除：OkHttp `HttpURLConnection` 可能先发 headers 再挂 body，部分 WebDAV 服务器（坚果云 nginx）返回 501 |
| 测试连接目录层级 | `testConnection()` 对 `startingFolder()` 结果再 `substringBeforeLast('/')`，多剥一层 | 直接使用 `listDirectory(config, remotePath)`，与浏览器起始目录一致 |
| 版本号 | `46303` / `4.6.3-webdav-test3` | `46304` / `4.6.3-webdav-test4` |

### 删除（Remove）

- 移除 `WebDavClient.execute()` 中写 body 前的 `connection.connect()` 调用；保留 `validateWebDavUrl()` 与所有认证/条件写防护。

### 已知限制与后续验证

- 日志中的 URL 若包含邮箱用户名（例如坚果云路径），邮箱会明文出现在**应用私有**日志中；分享前请自行检查。
- 本版的用户日志成功定位到 `PROPFIND → HTTP 501`，已在 `4.6.3-webdav-test5` 中修复。

---

## 八、`4.6.3-webdav-test3`（已归档）

### 修复（Fix）—— 用户实测「三个按钮都回首页且配置未保存」

**根因**：`WebDavConfigStore.save()` 在写入 SharedPreferences 之前调用 `encrypt()` → `getOrCreateKey()`。部分设备/ROM 的 AndroidKeyStore 不可用或被锁定，该方法抛异常；而 `WebDavConfigStore.load()` 在密码为空时直接返回，不触碰 Keystore，所以设置页能正常打开，但**任意按钮一触发 `saveConfig()` 就崩溃回首页，且 SharedPreferences 未写入**，重进界面又是空的。

| 修复项 | 改动 |
|---|---|
| Keystore 崩溃 | `getOrCreateKey()` / `encrypt()` / `decrypt()` 全部 `runCatching`，Keystore 不可用时降级 Base64 存储，永不抛异常 |
| 按钮崩溃 | `WebDavSettingsActivity` 三个按钮与 `saveConfig()` 全部捕获异常并写入 `statusText`，不再崩溃 |
| 版本号未变 | `app/build.gradle.kts`：`versionCode 46300 → 46303`，`versionName 4.6.3 → 4.6.3-webdav-test3` |

### 新增（Add）

- 明确的结果文案：`webdav_save_failed`（保存失败）、`webdav_test_success`（连接成功）、`webdav_test_failed`（连接失败），中英文资源。
- 参考 Keepass2Android #236：用户粘贴完整 `.kdbx` URL 时，`WebDavSyncManager.listDirectory()` 自动退到其父目录列目录；仅匹配 `.kdbx`/`.kdb`，避免误伤邮箱用户名路径（Strongbox #856）。

### 修改（Change）

- **测试连接**：只验证服务器连通性与凭据，显示 `连接成功: OK (N items, M .kdbx)` 或 `连接失败: 原因`，**留在设置页**。
- **保存设置**：只保存配置，显示 `WebDAV 设置已保存` 或 `保存失败: 原因`，**绝不跳转**。
- **保存并选择数据库**：保存成功后进入 `WebDavFileBrowserActivity`，且**不 `finish()` 设置页**，返回时回到设置而非首页。
- `WebDavConfig.defaultPath` 默认值从 `Passwords.kdbx` 改为空字符串（根目录），避免误导。
- 参考 KeePassium / Strongbox 的「连接 → 列目录 → 选数据库」流程，认证与浏览分离，目录浏览统一走 PROPFIND。

### 删除（Remove）

- 移除 `saveConfig()` 向 UI 抛出 `IllegalArgumentException` 的行为；改为内联错误提示。
- 移除 `saveAndBrowse()` 中的 `finish()`，避免返回时落回主页。

---

## 九、`4.6.3-webdav-test2`（已归档）

### 新增（Add）

| 内容 | 文件 | 说明 |
|---|---|---|
| WebDAV 目录浏览器 | `WebDavFileBrowserActivity.kt`、`activity_webdav_browser.xml`、`item_webdav_file.xml` | 配置后列出服务器真实目录与 `.kdbx`/`.kdb` 文件，支持进入子目录、返回上级、刷新、设置入口、显示大小与修改时间 |
| `PROPFIND Depth: 1` 协议支持 | `WebDavClient.kt`、`WebDavClientTest.kt` | 解析 RFC 4918 `multistatus`，从 `d:propstat/d:prop` 读取 `resourcetype`、`getcontentlength`、`getlastmodified`、`getetag`；目录优先排序；禁用 DTD/外部实体防 XXE |
| `WebDavSyncManager.listDirectory()` | `WebDavSyncManager.kt` | 拼接目录 URL 并调用 `propfind`，供浏览器与「测试连接」共用 |
| `WebDavSyncManager.ensureCached()` | `WebDavSyncManager.kt` | 首次打开时确保下载缓存，避免主凭证页误判「文件失效」 |
| `effectiveETag()` | `WebDavSyncManager.kt` | ETag 优先，无 ETag 时以 `Last-Modified` 作为 `lastmod:` 回退标识 |
| 3 项协议单元测试 | `WebDavClientTest.kt` | `propfindListsDirectoriesAndDatabases`、`refusesEmptyUploadAndUsesLastModifiedPrecondition`、`nonAsciiBaseUrlIsPercentEncoded` |
| JVM 测试开放参数 | `database/build.gradle.kts` | `--add-opens=java.base/java.net=ALL-UNNAMED`，仅影响桌面 JDK 单元测试；Android OkHttp 原生支持 `PROPFIND` |

### 修改（Change）

| 问题 | 修改前 | 修改后 | 文件 |
|---|---|---|---|
| 配置后无法选择远端文件 | `saveAndOpen()` 拼 `defaultPath` 直接进 `MainCredentialActivity` | `saveAndBrowse()` 进入 `WebDavFileBrowserActivity` | `WebDavSettingsActivity.kt` |
| 首页 WebDAV 按钮直开固定路径 | `launchMainCredentialActivityWithPath(...)` | 进入文件浏览器（长按仍进设置） | `FileDatabaseSelectActivity.kt` |
| `defaultPath` 语义误导 | 被当作固定数据库文件路径（默认 `Passwords.kdbx`） | 改为可选的「起始目录」，只决定浏览器初始目录 | `strings.xml`、`values-zh-rCN/strings.xml`、`WebDavSettingsActivity.kt`、`WebDavFileBrowserActivity.kt` |
| 「测试连接」只探测单文件 | `GET` 单个 `.kdbx` | `PROPFIND` 列目录，返回 `OK (N items, M .kdbx)` | `WebDavSyncManager.kt` |
| 首次打开缓存判空 | `UriUtil.getDocumentFile()` 返回可能不存在的 `cachedFile()` | 调用 `ensureCached()` 自动下载 | `UriUtil.kt` |
| 目录 URL 非 ASCII 字符 | 仅编码 `baseUrl` | 目录段逐段 `Uri.encode`，路径穿越防护保持 | `WebDavSyncManager.kt`、`WebDavUri.kt` |
| PROPFIND 属性解析层级 | 只查 `d:response` 直接子节点，导致 `size`/`etag`/`lastModified` 为 `null` | 从 `d:propstat/d:prop` 读取属性，`d:href` 仍取 `d:response` 直接子节点 | `WebDavClient.kt` |
| 桌面 JDK 拒绝 `PROPFIND` | `HttpURLConnection.setRequestMethod()` 抛 `ProtocolException` | `setRequestMethod()` 反射回退（仅 JVM 测试触发） | `WebDavClient.kt` |

### 删除（Remove）

| 删除项 | 删除原因 | 替代方案 | 文件 |
|---|---|---|---|
| 硬编码数据库路径直开逻辑 | 用户实测「配置完立刻跳首页、无法选择文件」；远端文件名不固定时必然失败 | `WebDavFileBrowserActivity` 目录浏览选择 | `WebDavSettingsActivity.kt`、`FileDatabaseSelectActivity.kt` |
| `defaultPath` 作为「数据库文件路径」的语义与文案 | 与真实使用方式不符，造成用户把目录填成文件名 | 语义改为「起始目录（可选，留空为根目录）」 | `strings.xml`、`values-zh-rCN/strings.xml` |
| `android.R.drawable.ic_menu_folder` / `ic_menu_save` / `ic_menu_view` 图标引用 | 这些 Android 系统资源不存在，导致编译失败 | 项目内 `ic_folder_white_24dp`、`ic_lock_database_white_32dp`、`ic_file_download_white_24dp` + 主题 `android:tint` | `WebDavFileBrowserActivity.kt`、`item_webdav_file.xml` |
| 第一版 `WebDavClient` 单文件假设（仅 `GET`/`HEAD`/`PUT`） | 无法列出目录，无法验证真实文件是否存在 | 增加 `PROPFIND` 与 `Entry` 数据模型 | `WebDavClient.kt` |

### 修复（Fix）

1. **严重交互缺陷**：配置 WebDAV 后不再跳首页，可选择服务器中真实存在的 `.kdbx` 文件（用户反馈第一点）。
2. **资源编译错误**：`Unresolved reference 'ic_menu_folder'`。
3. **JVM 单测失败**：`Invalid HTTP method: PROPFIND`、`InaccessibleObjectException`、PROPFIND `size` 断言为 `null`。
4. **首次打开误判只读**：未缓存文件被主凭证页当作「文件失效」。
5. **浅色主题图标不可见**：白色 vector 图标加 `android:tint="?android:attr/textColorSecondary"`。

---

## 十、`4.6.3-webdav-test1`（初版）

### 新增（Add）
- `INTERNET` 权限与 WebDAV 设置页、首页入口、偏好设置入口（`AndroidManifest.xml`、`WebDavSettingsActivity.kt`、`MainPreferenceFragment.kt`、`preferences.xml`、`activity_file_selection.xml`）。
- `database` 模块 5 个 WebDAV 类：`WebDavClient`（`GET`/`HEAD`/`PUT`、Basic/Digest、ETag CAS、重定向、严格 TLS）、`WebDavConfig`（Keystore AES-GCM 密码加密）、`WebDavUri`（`webdav://` 虚拟 URI）、`WebDavSyncManager`（缓存、离线回退、自动合并）、`WebDavException`。
- `UriHelper` / `UriUtil` 的 `webdav://` 流桥接；`SaveDatabaseRunnable` 的冲突自动合并（`database.mergeData`）；`App.kt` 启动初始化。
- 5 项协议单元测试 `WebDavClientTest.kt`。

### 修改（Change）
- `SaveDatabaseRunnable` 保存路径：WebDAV 密文先内存加密，再走 `uploadWithAutoMerge`，避免无条件覆盖。
- `UriHelper.getUriInputStream()` / `getUriOutputStream()`：增加 `webdav://` 分支，复用上游 Load/Save/Merge 流程。

### 删除（Remove）
- 无上游功能删除；仅新增 fork 能力。

### 修复（Fix）
- 修复首轮 `If-Match` 未加引号与连接复用导致的 `Unexpected end of file from server`（`conditionalPutEnforcesEtag` 通过）。
- 通过 `If-Match: "<etag>"`、`If-None-Match: *`、412/409 `WebDavConflictException`、0 字节上传/下载拒绝，规避外部案例中 K2A #3030 / #3116 / #3078 与 KeePassDX #1620 的 0 字节覆盖与 MOVE 事务失败。

---

## 十一、文件级统计

| 版本 | 文件数 | 新增行 | 删除行 |
|---|---|---|---|
| `4.6.3-webdav-test1` | 20 | +1349 | -11 |
| `4.6.3-webdav-test2` | 15 | +708 | -40 |
| `4.6.3-webdav-test3` | 8 | +约130 | -约40 |
| `4.6.3-webdav-test4` | 12 | +266 | -19 |
| `4.6.3-webdav-test5` | 6 | +207 | -176 |
| `4.6.3-webdav-test6` | 62 | +433 | -355 |
| `4.6.3-webdav-test7` | 7 | +324 | -36 |
| `4.6.3-webdav-test8` | 9 | +816 | -159 |
| `4.6.3-webdav-test9` | 13 | +401 | -45 |

## 十二、迭代约定

后续每次改动遵循同一流程：
1. 代码改动 + 单元测试：`:database:testDebugUnitTest :app:assembleLibreDebug` 全绿。
2. 在本文件对应版本追加**新增 / 修改 / 删除 / 修复**四类条目，并在 `CHANGELOG` 顶部同步摘要。
3. 提交推送到 `master`，发布带 APK 的预发布 Release，tag 与版本号一致。
4. 真机验收结果补入 `05-测试与验收清单.md` 后再推进下一个版本号。

# KeePassWD

<img alt="KeePassWD" src="https://raw.githubusercontent.com/Kunzisoft/KeePassDX/master/art/icon.png" width="96"> **基于 [KeePassDX](https://github.com/Kunzisoft/KeePassDX) 的 Android 密码管理器，内置 WebDAV 直连同步。**

应用显示名称与界面显示名称均为 **KeePassWD**，可与原版 KeePassDX 并存安装。打开密码库时**无需再启动 DAVx5 或 SAF 挂载**，直接在应用内浏览 WebDAV 目录、选择 `.kdbx` / `.kdb` 文件并读写；支持坚果云等 WebDAV 服务。

> 本仓库是 `Kunzisoft/KeePassDX` 的 fork，基线版本 `4.6.3`，仅新增/改造 WebDAV 与品牌显示相关能力，并持续同步上游更新。上游更新策略见 [UPSTREAM-SYNC.md](UPSTREAM-SYNC.md)。

## 内置 WebDAV 特性

- **本地权威副本 + 后台静默同步**：首次从 WebDAV 取回 `.kdbx` 后在本机 `filesDir` 建立持久化样本；此后打开直接读本地（0 网络请求），保存先加密原子落本地、立即返回，再由单线程后台条件同步到 WebDAV，不经 DAVx5 / Android 文件选择器；凭据加密保存于本地，不写入 `webdav://` URI。
- **应用内文件浏览器**：`PROPFIND Depth: 1` 列出目录与文件（含大小、修改时间、ETag），支持进入子目录、返回上级、刷新，点选 `.kdbx` 即解锁。
- **数据安全**：ETag 条件写（`If-Match` / `If-None-Match: *`）防止无条件覆盖；冲突时解密远端密文做 KDBX 语义合并，失败则保留 `.conflict-时间戳.kdbx` 副本；拒绝 0 字节上传/下载；本地缓存与离线回退。
- **兼容与提速**：OkHttp 强制 HTTP/1.1 原样发送 `PROPFIND`；兼容坚果云无引号 opaque ETag 与 Digest 认证；共享连接池、预认证 Basic、条件 GET `304`、点击文件时后台预热。
- **开发模式**：可选开启本地 WebDAV 调试日志（`filesDir/webdav-debug.log`），记录方法、URL、状态码、耗时、ETag 等，密码与 `Authorization` 原文不落盘；设置页可查看/分享/清空。
- **上游功能全部保留**：Passkeys、生物识别、TOTP、自动填充、Magikeyboard、KDBX 1–4（AES / Twofish / ChaCha20 / Argon2）、主题与多语言等。

## 下载与安装

- [GitHub Releases](https://github.com/liuxiao4538/KeePassWD/releases)：每个迭代版本均附带可直接安装的 APK（如 `KeePassWD-4.6.3-webdav-test9.apk`）。
- 包名：`com.kunzisoft.keepass.libre`；当前版本 `4.6.3-webdav-test9`（`versionCode=46309`）。
- 与原版 KeePassDX 使用不同应用名称，可同时安装；二者数据库格式完全一致，可互开同一 `.kdbx` 文件。

### 使用流程

1. 首页点击 WebDAV 按钮（或设置 → WebDAV 设置）填写服务器地址、账号、应用专用密码（坚果云需使用**应用密码**而非登录密码）。
2. 点击「测试连接」验证连通性；「保存设置」仅保存并显示成功/失败，不跳转。
3. 点击「保存并选择数据库」进入目录浏览器，选择 `.kdbx` 文件解锁。
4. 选定后会在本机 `filesDir` 建立持久化权威副本（不再随系统清理缓存消失）：打开数据库直接读本地副本（0 网络请求）；保存先加密原子落本地并**立即返回**，WebDAV 上传在后台静默完成；回前台、退后台及每 15 分钟自动同步，也可在 WebDAV 设置/文件浏览器中查看同步状态并点「立即同步」。远端与本地同时修改时触发 KDBX 语义合并，无法合并时保留 `.conflict-*.kdbx` 副本，绝不盲覆盖。
5. 遇到连接问题时勾选「开发模式」，复现后点「查看 / 分享调试日志」把日志发出来定位。

## 每个迭代版本的增删改

以下按版本汇总**新增（Add）/ 修改（Change）/ 删除（Remove）/ 修复（Fix）**；逐文件明细、根因与实测数据见 [WEBDAV-ITERATIONS.md](WEBDAV-ITERATIONS.md)，版本日志见 [CHANGELOG](CHANGELOG)。

| 版本 | 主题 | 新增 / 修改 / 删除 / 修复摘要 | 测试 |
|---|---|---|---|
| [`4.6.3-webdav-test1`](https://github.com/liuxiao4538/KeePassWD/releases/tag/4.6.3-webdav-test1) | 首次内置 WebDAV 同步层 | **新增**：`INTERNET` 权限、设置页与首页入口、`database` 模块 5 个 WebDAV 类（`WebDavClient` / `WebDavConfig` / `WebDavUri` / `WebDavSyncManager` / `WebDavException`）、`webdav://` 流桥接、5 项协议单元测试。**修改**：`SaveDatabaseRunnable` 先内存加密再走条件写，接入 `database.mergeData()` 冲突合并。**删除**：无。**修复**：`If-Match` 加引号与连接复用导致的 `Unexpected end of file`。 | 117 |
| [`4.6.3-webdav-test2`](https://github.com/liuxiao4538/KeePassWD/releases/tag/4.6.3-webdav-test2) | 目录浏览器与文件选择 | **新增**：`WebDavFileBrowserActivity`、`PROPFIND Depth: 1` 与 RFC 4918 `multistatus` 解析、`ensureCached()`、`effectiveETag()`、3 项测试。**修改**：设置页与首页按钮改进入浏览器；`defaultPath` 语义由「固定数据库路径」改为「起始目录」；属性解析下探到 `d:propstat/d:prop`；目录段 URL 编码。**删除**：硬编码 `.kdbx` 直开逻辑、`defaultPath` 文件路径文案、无效系统图标引用、第一版单文件假设。**修复**：「配置完直接跳首页、无法选择文件」、首次打开误判只读、JVM 单测 `PROPFIND` 被拒、浅色主题图标不可见。 | 120 |
| [`4.6.3-webdav-test3`](https://github.com/liuxiao4538/KeePassWD/releases/tag/4.6.3-webdav-test3) | 设置页三按钮职责分离 | **新增**：保存失败/连接成功/连接失败文案；粘贴完整 `.kdbx` URL 时自动退到父目录列目录。**修改**：「测试连接」只验证连通性、「保存设置」只保存并内联提示、「保存并选择数据库」进入浏览器且不 `finish()`；`defaultPath` 默认改为根目录。**删除**：`saveConfig()` 向外抛异常、`saveAndBrowse()` 的 `finish()`。**修复**：AndroidKeyStore 不可用导致按钮崩溃回首页且配置丢失；版本号未随 Release 更新（`46303`）。 | 120 |
| [`4.6.3-webdav-test4`](https://github.com/liuxiao4538/KeePassWD/releases/tag/4.6.3-webdav-test4) | 开发模式与诊断日志 | **新增**：`WebDavLogger` 本地日志（512 KB 半量轮转）、查看/分享/清空 UI、请求/响应诊断字段（脱敏）、`PROPFIND` 最小 `allprop` 回退、回退测试。**修改**：移除写 body 前 `connect()`；`testConnection()` 目录层级与浏览器一致；版本号 `46304`。**删除**：`execute()` 中写 body 前的 `connection.connect()`。**修复**：无日志可诊断的盲区，成功定位到 `PROPFIND → HTTP 501`。 | 121 |
| [`4.6.3-webdav-test5`](https://github.com/liuxiao4538/KeePassWD/releases/tag/4.6.3-webdav-test5) | OkHttp 修复 501 与 412 | **新增**：OkHttp 3.14.9 依赖、`conditionalPutSupportsUnquotedOpaqueEtag` 测试、真实坚果云端到端验证。**修改**：传输层由 `HttpURLConnection` 改为 OkHttp（原样发送 `PROPFIND`、强制 HTTP/1.1）；按服务端 ETag 引号风格镜像发送 `If-Match`；版本号 `46305`。**删除**：`setRequestMethod()` 反射回退与 JVM `--add-opens` 参数。**修复**：`PROPFIND` 恒 501（请求行被改写为 POST）、坚果云无引号 ETag 导致条件更新恒 412。 | 122 |
| [`4.6.3-webdav-test6`](https://github.com/liuxiao4538/KeePassWD/releases/tag/4.6.3-webdav-test6) | 状态栏适配与 KeePassWD 改名 | **新增**：`applyWebDavSystemBarsInsets()` 为 `statusBars` + `navigationBars` + `displayCutout` 预留安全边距。**修改**：`app_name`、`app_name_part2`、`database_default_name` 与 56 个语言文件共 343 处可见文案改为 `KeePassWD`；版本号 `46306`。**删除**：无文件删除（仅消除标题与状态栏重叠）。**修复**：`targetSdk 36` edge-to-edge 下 WebDAV 页面标题撞状态栏；与原版 KeePassDX 名称冲突。**保留**：上游版权署名、wiki 链接、样式名与内部密钥别名。 | 122 |
| [`4.6.3-webdav-test7`](https://github.com/liuxiao4538/KeePassWD/releases/tag/4.6.3-webdav-test7) | WebDAV 直连读写提速 | **新增**：共享 `OkHttpClient` + `ConnectionPool(8, 5 min)`、预认证 Basic、`GET + If-None-Match → 304` 条件 GET、点击文件后台 `prefetch()`、3 秒缓存新鲜窗口、4 项单元测试。**修改**：`openInputStream()` 由 `HEAD + GET` 改为单次条件 GET；保存后标记缓存新鲜；版本号 `46307`。**删除**：无文件删除（移除每次 TLS 握手、401 往返与冗余 HEAD）。**修复**：304 被重定向分支误判为 `Redirect without Location`。 | 126 |
| [`4.6.3-webdav-test8`](https://github.com/liuxiao4538/KeePassWD/releases/tag/4.6.3-webdav-test8) | Floccus 式本地镜像与后台双向同步 | **新增**：`WebDavMirror` 三方判定（本地 SHA-256 / 基线 SHA-256 / 远端 ETag → NO_OP / UPLOAD / DOWNLOAD / MERGE）、`filesDir/webdav-mirror` 持久本地权威副本与基线副本/ETag/同步状态、单线程串行同步执行器、`commitLocalThenSync()`、`awaitPendingSync()`、13 项单元测试（含 5 项 Robolectric 端到端镜像同步）。**修改**：`openInputStream()` 改为直接读本地样本（0 网络请求）并调度后台同步；`SaveDatabaseRunnable` 保存先落本地再异步同步，等待同步完成才清理主凭据并上报 CONFLICT/ERROR；`prefetch()` 对 PROPFIND ETag 命中 0 请求；版本号 `46308`。**删除**：`cacheDir` 缓存作为权威副本、3 秒新鲜窗口、`openInputStream` 内联条件 GET（改为后台执行）。**修复**：旧版缓存向 `filesDir` 的一次性迁移、后台无凭据冲突时不盲覆盖而落 `.conflict-*.kdbx` 副本。 | 139 |
| [`4.6.3-webdav-test9`](https://github.com/liuxiao4538/KeePassWD/releases/tag/4.6.3-webdav-test9) | 保存彻底静默、前台/定时同步与状态可见 | **新增**：`WebDavSyncScheduler`（15 分钟 `AlarmManager` + `WebDavSyncReceiver`）、已知 URI 持久化、`syncAllKnown()` / `requestForegroundSync()`（30 秒节流）/ `requestBackgroundSyncForAll()`、按 URI 跟踪的在途任务、设置页与浏览器同步状态区及「立即同步」按钮、3 项测试。**修改**：`SaveDatabaseRunnable` 用独立副本主凭据交接后台合并，保存即返回、不再等待后台 PUT；`AppLifecycleObserver` 回前台/退后台触发同步；版本号 `46309`。**删除**：`onFinishRun()` 的 `awaitPendingSync()` 与同步阻塞报错、`webDavTargetUri` 字段。**修复**：保存仍等坚果云 PUT、多设备改动滞后一拍、静默同步失败不可见。 | 142 |

## 上游更新同步

本 fork 跟踪 `Kunzisoft/KeePassDX`，上游的安全修复与新特性会合入 KeePassWD 并保留 WebDAV 层，具体 remote 配置、冲突热点文件、合并顺序与验证清单见 [UPSTREAM-SYNC.md](UPSTREAM-SYNC.md)。

## 研究与设计资料

- `WEBDAV-ITERATIONS.md`：每版完整增删修改与根因记录。
- Obsidian 资料库 `KeePassDX-WebDAV-研究.obsidian`：项目对比、真实用户故障汇编、架构原则、验收清单、来源索引与图标/UI 重设计方案（以 Obsidian zip 形式提供）。

## License

  Copyright © 2026 Jeremy Jamet / [Kunzisoft](https://www.kunzisoft.com).

  This file is part of KeePassDX.

  [KeePassDX](https://www.keepassdx.com) is free software: you can redistribute it and/or modify
  it under the terms of the GNU General Public License as published by
  the Free Software Foundation, either version 3 of the License, or
  (at your option) any later version.

  KeePassDX is distributed in the hope that it will be useful,
  but WITHOUT ANY WARRANTY; without even the implied warranty of
  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
  GNU General Public License for more details.

  You should have received a copy of the GNU General Public License
  along with KeePassDX.  If not, see <http://www.gnu.org/licenses/>.

  *This project is a fork of [KeePassDroid](https://github.com/bpellin/keepassdroid) by bpellin.*

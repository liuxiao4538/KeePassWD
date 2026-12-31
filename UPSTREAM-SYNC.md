# 上游 KeePassDX 更新同步设定

本仓库 `liuxiao4538/KeePassWD` 是 `Kunzisoft/KeePassDX` 的 fork。目标是：**上游 KeePassDX 的安全修复、KDBX 兼容性与功能更新，能持续、可验证地应用到已内置 WebDAV 的 KeePassWD，且不破坏 WebDAV 层。**

- 上游仓库：https://github.com/Kunzisoft/KeePassDX
- 当前已同步基线：`4.6.3`（上游最新正式 Release，记录于 `UPSTREAM-BASELINE`）
- 本 fork 版本：`4.6.3-webdav-test7`（`versionCode=46307`）
- 自动提醒：`.github/workflows/upstream-check.yml` 每周一北京时间 09:00 检查上游新 Release，有更新时自动开 Issue 提醒（**不自动合并代码**，避免破坏 WebDAV 与发布节奏）

## 一、Remote 配置

```bash
git remote -v
# origin    https://github.com/liuxiao4538/KeePassWD.git
# upstream  https://github.com/Kunzisoft/KeePassDX.git
```

若在新环境克隆后缺少 `upstream`：

```bash
git remote add upstream https://github.com/Kunzisoft/KeePassDX.git
```

GitHub 网页端也提供 **Sync fork → Update branch**，但该按钮会直接把上游 commit 合入 `master`，可能触发下表的冲突热点；建议优先按下面的流程在本地先合并、验证再推送。

## 二、标准同步流程

```bash
# 1. 保持工作区干净
git status

# 2. 拉取上游
git fetch upstream --tags

# 3. 查看上游新增了什么
git log --oneline master..upstream/master

# 4. 在独立分支合并（脚本自动完成 2-4 并列出冲突）
bash scripts/sync-upstream.sh 4.6.4   # 参数为上游新 tag；不带参数则用 upstream/master

# 5. 按「冲突热点与策略」解决冲突，不丢 WebDAV 补丁

# 6. 全量验证
ANDROID_HOME=/opt/android-sdk ./gradlew :database:testDebugUnitTest :app:assembleLibreDebug

# 7. 升版本、补 CHANGELOG / WEBDAV-ITERATIONS.md / UPSTREAM-BASELINE，推送并发布 Release
```

> 安全修复（加密、KDBX 解析、权限、生物识别）优先同步；纯 UI 大改可延后，待图标/UI 重设计落地后一并处理，减少反复冲突。

## 三、冲突热点与解决策略

上游更新最可能触碰以下文件，按类别处理：

| 类别 | 文件 | 策略 |
|---|---|---|
| **A. 上游优先 + 重放本 fork 补丁** | `app/src/main/AndroidManifest.xml` | 保留上游组件/权限改动，仅重放 `INTERNET` 权限与两个 WebDAV Activity 注册 |
| | `app/build.gradle.kts` | 保留上游依赖与 SDK 版本，仅重放 `versionCode` / `versionName` 的 `-webdav-testN` 后缀与单调递增 code |
| | `database/build.gradle.kts` | 保留上游配置，仅重放 `implementation("com.squareup.okhttp3:okhttp:3.14.9")` |
| | `app/src/main/java/com/kunzisoft/keepass/utils/UriUtil.kt` | 保留上游逻辑，仅重放 `withWebDavScheme()` 的 `ensureCached()` 与 `persistUriPermission()` 跳过 |
| | `app/src/main/java/com/kunzisoft/keepass/app/App.kt` | 保留上游初始化，仅重放 `WebDavSyncManager.initialize(this)` |
| **B. 手工三方合并** | `database/src/main/java/com/kunzisoft/keepass/utils/UriHelper.kt` | 上游改动 `getUriInputStream` / `getUriOutputStream` 时，在两个分支内保留 `withWebDavScheme()` |
| | `app/src/main/java/com/kunzisoft/keepass/database/action/SaveDatabaseRunnable.kt` | 上游改动保存流程时，确认 WebDAV 内存加密 + `uploadWithAutoMerge()` 分支仍在 `database.saveData()` 之前 |
| | `app/src/main/java/com/kunzisoft/keepass/activities/FileDatabaseSelectActivity.kt` | 保留上游首页改动，重放 WebDAV 按钮（点击进入浏览器、长按进设置） |
| | `app/src/main/java/com/kunzisoft/keepass/settings/MainPreferenceFragment.kt`、`res/xml/preferences.xml` | 保留上游偏好项，重放 WebDAV 设置入口 |
| | `app/src/main/res/values*/strings.xml` | 上游新增字符串照收；同时把新增文案中可见的 `KeePassDX` 改为 `KeePassWD`，**保留** `*_url`、`html_about_licence`、GPL 版权署名 |
| **C. 本 fork 独占，原样保留** | `database/src/main/java/com/kunzisoft/keepass/webdav/*.kt`（6 个文件） | 上游不存在，任何冲突都保留本 fork 版本 |
| | `app/src/main/java/com/kunzisoft/keepass/settings/WebDavSettingsActivity.kt`、`WebDavFileBrowserActivity.kt` | 同上 |
| | `app/src/main/res/layout/activity_webdav_settings.xml`、`activity_webdav_browser.xml`、`item_webdav_file.xml` | 同上 |
| | `app/src/main/res/values/donottranslate.xml` 中的 `app_name` / `app_name_part2` / `database_default_name` | 上游若改 `app_name`，保留 `KeePassWD` 与首页 `WD` |
| **D. 不要改动** | `res/values/styles.xml` 中 `KeepassDXStyle`、内部密钥别名 `KeePassDXCredentialProviderHMACKey` | 改名会导致主题/凭据失效 |

## 四、合并后验证清单

1. `ANDROID_HOME=/opt/android-sdk ./gradlew :database:testDebugUnitTest :app:assembleLibreDebug` 全绿（当前 126 项单元测试）。
2. `aapt dump badging app/build/outputs/apk/libre/debug/app-libre-debug.apk`：
   - `application-label:'KeePassWD'`
   - `versionCode` 单调递增、`versionName` 带 `-webdav-testN`
3. WebDAV 回归（真机 + 开发模式日志）：
   - 「测试连接」→ 200/207，不再出现连续 401
   - 「保存设置」→ 内联成功提示、不跳转、重进保留
   - 「保存并选择数据库」→ 目录浏览器列出 `.kdbx`，标题不与状态栏碰撞
   - 打开/保存 `.kdbx` → 日志出现 `304 Not Modified` 或 `prefetch cache matches PROPFIND ETag`，无 `PROPFIND → HTTP 501`、`If-Match → HTTP 412`
4. 上游功能抽检：解锁、生物识别、自动填充、TOTP、数据库导出/导入。
5. 同步完成后更新 `UPSTREAM-BASELINE` 为新上游 tag，并在 `WEBDAV-ITERATIONS.md` / `CHANGELOG` / `README.md` 记录本次合并的增删改。

## 五、版本命名与回滚

- 版本号：`<上游版本>-webdav-testN`，`versionCode` 只增不减（当前 `46307`）。例如同步上游 `4.6.4` 后为 `4.6.4-webdav-test8`（`46308`）。
- 每次同步前确认本地 tag 完整；若合并引入回归，可用 `git revert -m 1 <merge-commit>` 或直接切回上一个 Release tag 重建 APK。
- 上游 Release 与 GitHub 自动检查：`.github/workflows/upstream-check.yml` 对比 `UPSTREAM-BASELINE`，发现新版本时创建带 `upstream-sync` 标签的 Issue；同步完成后人工关闭并更新基线文件。

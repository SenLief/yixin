# 一心 · Android

## 项目介绍

一心是一款支持离线使用和 CalDAV 同步的待办与专注计时应用。主界面一次展示一张任务卡片，左右滑动即可切换。也可以打开日历，点日期查看当天的待办。

- 用「新安排」添加任务，在「卡片叠」筛选、排序待办或点太阳安排到今天，在「收好」查看完成记录。
- 从任务中直接进入专注。支持正计时、倒计时和横竖屏，暂停进度按任务保留。
- 任务、设置和计时进度保存在本机。支持导出 JSON 备份，也可以导入网页端的备份。

应用使用 Kotlin、Jetpack Compose 和 Room，支持 Android 8.0（API 26）及以上。

### 连接自定义 CalDAV 服务

1. 在服务端获取 HTTPS CalDAV 地址和登录凭据。服务需要提供支持待办（`VTODO`）的列表和用于双向同步的读写权限。
2. 在一心打开「设置 → CalDAV 同步」，填写地址、用户名和密码或令牌，查找并选择待办列表，然后点「连接并同步」。
3. 新建任务和该列表中的编辑、完成、恢复、删除会双向同步。编辑可同步标题、备注和到期日。正在使用应用时会自动同步，也可在设置页点「立即同步」。可在同步设置中选择冲突处理方式（手动处理、以本机为最新或以服务端为最新），互不冲突的字段修改仍会自动合并；手动模式下支持逐条或批量一键同步。

- Vikunja 的连接地址和专用令牌可在「设置 → CalDAV」获取。
- 自建服务如 Radicale 可填写服务根地址，也可填写具体待办列表的地址。
- iCloud 可填写 `https://caldav.icloud.com/`、Apple 账户邮箱和 App 专用密码。已升级的 iCloud「提醒事项」不会通过 CalDAV 提供待办。旧账号能否同步，取决于服务端是否仍返回待办列表。[Apple 的 App 专用密码说明](https://support.apple.com/zh-cn/102654) · [iCloud CalDAV 兼容性](https://www.davx5.com/tested-with/icloud)

一次连接一个列表。连接前已有的本机任务仍只保存在本机。断开或切换连接时，该列表的本机缓存和待同步修改会保留，重新连回同一列表即可继续。卡片顺序、置顶、类别、预计用时和专注进度由一心管理。凭据使用 Android Keystore 加密，JSON 备份只包含本机任务和设置。

### 界面截图

| 卡片视图 | 日历视图 | 专注计时 |
| --- | --- | --- |
| <img src="docs/screenshots/cards.png" width="220" alt="一心的待办卡片首页"> | <img src="docs/screenshots/calendar.png" width="220" alt="标有每日待办数量的月历"> | <img src="docs/screenshots/focus.png" width="220" alt="极光风格的全屏专注倒计时"> |

## 开发指南

### 环境准备

- JDK 17
- Android SDK Platform 35
- Android SDK Build Tools 35.0.0

### 本地运行

```sh
git clone https://github.com/SenLief/yixin.git
cd yixin
```

用 Android Studio 打开仓库根目录，选择 `app` 并在模拟器或设备上运行。也可以设置 `JAVA_HOME` 和 `ANDROID_HOME`，从命令行构建并安装。

```sh
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### 测试

```sh
./gradlew :core:jvmTest :data:testDebugUnitTest :app:lintDebug
```

Room 和界面测试会写入测试数据，请使用专用模拟器或测试设备。

```sh
./gradlew :data:connectedDebugAndroidTest :app:connectedDebugAndroidTest
```

### 版本与 CI

版本标签使用 `vX.Y.Z`，例如 `v0.0.8`。APK 的 `versionName` 使用 `X.Y.Z`，每次发布时递增 `versionCode`。GitHub Actions 在分支和拉取请求上运行测试与构建。推送版本标签时，工作流校验版本及固定发布证书，再把签名后的 APK 发布到同名的 GitHub Release。缺少发布密钥或签名证书不匹配时，发布构建会失败。

每次发布复用同一份 keystore，以支持覆盖更新。Actions 通过仓库 Secrets 读取 `ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS` 和可选的 `ANDROID_KEY_PASSWORD`。仓库里的 `scripts/release-certificate.sha256` 只保存公开证书指纹。

本地签名先运行 `./gradlew :app:assembleRelease`，再通过上述环境变量提供同一份发布密钥并运行 `bash scripts/sign-apk.sh v0.0.8`。

### 模块结构

- [`app`](app/) 包含 Compose 界面、导航和 Android 系统集成。
- [`core`](core/) 包含任务模型、排序、专注计时和备份规则。
- [`data`](data/) 实现 Room 数据库与本地持久化。

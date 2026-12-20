# MiNavigateRing Band 11（导航环）

把手机上**高德地图**的步行 / 骑行导航，同步到**小米手环 11 NFC** 的一个独立导航页：转向箭头、距下一转向的距离、路名；换转向或临近路口时手环震动。手机锁屏后继续工作。

> 基于 [MiNavigateRing](https://github.com/laizhixingxingdeli/MiNavigateRing)（原版适配小米手环 9 NFC）适配到小米手环 11 NFC（212×520 屏幕）。

**非官方项目**：与小米、高德无关，也未获得其认可。仅供个人学习和自用，使用风险自负（给手环安装第三方应用有风险，请先读 [小米官方 Vela 文档](https://iot.mi.com/vela/quickapp/)）。

## 手环 11 NFC 适配了什么

| 项目 | 手环 9 NFC（原版） | 手环 11 NFC（本项目） |
|---|---|---|
| 屏幕分辨率 | 192 × 490 | **212 × 520** |
| designWidth | 192 | **212** |
| 方向图标 | 140 × 140 | **168 × 168**（从 SVG 矢量重渲染） |
| 距离字号（≤3 位） | 64px | **66px** |
| 距离字号（≥4 位） | 52px | **54px** |
| 路名字号 | 34px | **38px** |
| 出口字号 | 26px | **30px** |
| 方向文字字号 | 42px | **38px** |

所有字号用 Pillow 按微软雅黑 Bold 逐条实测文本宽度，确保不溢出 196px 内容宽。详见 [docs/band11-adaptation.md](docs/band11-adaptation.md)。

手环界面预览（212×520，非实机照片）：

| 导航中 | 直行 4 位距离 | 环岛出口 |
|:---:|:---:|:---:|
| <img src="design/band11-preview/01-navigating.png" width="160" alt="导航中"> | <img src="design/band11-preview/02-straight-4digit.png" width="160" alt="直行"> | <img src="design/band11-preview/03-roundabout-exit.png" width="160" alt="环岛出口"> |

## 它是怎么工作的

```
高德地图 ──导航通知──▶ AmapNotificationService（通知监听，只看高德的通知）
                          │  AmapParser：只按文字解析方向 / 距离 / 路名；认不出就标"无法识别"，绝不猜方向
                          ▼
                  导航状态 + 提醒去重（纯 Kotlin，可在 JVM 上单测）
                          ▼
           ProbeForegroundService（前台服务，每 5 秒心跳；导航期间才持有唤醒锁）
                          │  MessageApi.sendMessage（UTF-8 JSON）
                          ▼
   小米官方 xms-wearable SDK ──▶ 小米运动健康 ──蓝牙──▶ 手环上的快应用"导航环"（回执 ack）
```

- 手机端 **不用** 逆向蓝牙协议：通信走小米官方的手机端 SDK，依赖小米运动健康在后台工作。
- 手机端应用代码里没有任何网络请求；它只读取高德（`com.autonavi.minimap`）的通知，不读其他应用的通知。
- 导航开始时，手机会自动调用 SDK 的 `launchWearApp` 把手环上的导航页拉起来（默认开，可在诊断页关闭）。

### OPPO / ColorOS / OnePlus 设备的流体云

在 OPPO 系（ColorOS / OxygenOS）设备上，高德通过 **Seedling SDK 流体云** 推送导航方向（如"16米后右转"），而不是写在通知文字里。通知栏文字始终是"正在您步行导航>>"，不含转向信息。

App 内置了 `FluidCloudReader`，通过读取系统 logcat 中 `CardWidget_SEEDLING_SUPPORT_SDK` 标签的日志来获取流体云导航数据。

有两个版本，区别仅在于 logcat 读取方式：

| | v0.8.5（当前主线） | v0.8.4（Shizuku 版，commit `82bde7e`） |
|---|---|---|
| logcat 读取方式 | `Runtime.exec("logcat")`（app 自身 UID） | `Shizuku.newProcess("logcat")`（shell UID） |
| 需要 Shizuku | ❌ 不需要 | ✅ 需要安装并激活 |
| 需要的权限 | `READ_LOGS`（通过 ADB 授予） | Shizuku 授权 |
| OPPO 实测 | ❌ SELinux 阻止 app UID 读取其他应用日志 | ✅ 已验证可用 |
| 代码差异 | 无 Shizuku 依赖，纯 Runtime.exec | 额外集成 Shizuku API v12.2.0 |

> **OPPO / ColorOS 用户请用 v0.8.4（Shizuku 版）。**
> 在 OPPO 设备上，SELinux 将 app 进程隔离在 `untrusted_app` 域中，即使授予了 `READ_LOGS` 权限，app 自身 UID 也无法读取其他应用的 logcat 输出。只有 shell UID（2000）在 `log` 组中，可以读取完整日志流。Shizuku 正是以 shell UID 运行进程，从而绕过 SELinux 限制。

**v0.8.4 设置步骤（OPPO / ColorOS 推荐）**：

1. **在系统设置中「禁用系统优化」** — 设置 → 应用管理 → 导航环 → 耗电管理/系统优化 → 选择"禁用系统优化"。OPPO 的 OplusAppStartupManager 会阻止后台应用的服务绑定，禁用系统优化后通知监听服务才能正常绑定。
2. 安装 [Shizuku](https://shizuku.rikka.app/) 并通过 ADB 或无线调试激活：
   ```bash
   adb shell sh /storage/emulated/0/Android/data/moe.shizuku.privileged.api/start.sh
   ```
3. 通过 ADB 授权 Shizuku 权限：
   ```bash
   adb shell pm grant com.minavigatering.probe moe.shizuku.manager.permission.API_V23
   ```
4. 切到 commit `82bde7e` 构建安装，打开 app 后通知监听服务自动连接并启动 FluidCloudReader
5. FluidCloudReader 以 shell UID 运行 logcat，实时解析流体云导航方向

**v0.8.5 设置步骤（非 OPPO 设备）**：

1. 通过 ADB 授权 READ_LOGS：`adb shell pm grant com.minavigatering.probe android.permission.READ_LOGS`
2. FluidCloudReader 自动启动，实时解析流体云导航方向

手环页只有三种显示：

| 手环显示 | 什么时候 |
|---|---|
| 方向箭头 + 距离 + 路名 | 有可用的转向信息（14 种动作之一） |
| 暂无导航 | 尚未开始、已结束、或高德这条通知读不出方向 |
| 连接中 | 超过 15 秒没有收到手机的帧 |

## 构建

### 手环端（Vela 快应用 RPK）

需要：Node.js 20+。

```bash
cd band-app && npm install
cd .. && node scripts/build-rpk-band11.js
# 产物：band-app/dist/com.minavigatering.probe.debug.0.3.0-band11.rpk
```

> `scripts/build-rpk-band11.js` 是手环 11 专用构建脚本，以产物是否存在为准（绕开 aiot-toolkit 在 Windows 上收尾删除被拦截的问题）。
>
> 签名证书需要 `app/signing/private.pem` 和 `certificate.pem`，不随仓库分发。可用 `openssl req -x509 -newkey rsa:2048 -nodes -keyout app/signing/private.pem -out app/signing/certificate.pem -days 3650 -subj "/CN=MiNavigateRing"` 生成。

### 手机端（Android APK）

需要：JDK 17、Android SDK（compileSdk 37）、Python 3 和 `keytool`。

```bash
export ANDROID_HOME=/path/to/Android/Sdk
./gradlew :app:testDebugUnitTest assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

- 技术栈：Kotlin、Jetpack Compose、Android Gradle Plugin 9.4.1、Gradle 9.8.1。minSdk 26，targetSdk 36。
- 小米官方手机端 SDK（`xms-wearable-lib_1.4_release.aar`）**不随仓库分发**：请按 [docs/sdk-provenance.md](docs/sdk-provenance.md) 从小米官方示例包里取出，放进 `app/libs/`。
- **手环 RPK 和手机 APK 必须同包名、同签名证书**（官方 interconnect 的要求）。

### 测试

```bash
# 手环端
cd band-app && npm install
cd .. && node --test band-app/test/startup.test.js band-app/test/session.test.js band-app/test/codec.test.js

# 手机端
./gradlew :app:testDebugUnitTest
```

## 安装

1. **手机**：`adb install -r app/build/outputs/apk/debug/app-debug.apk`
2. **手环**：用第三方工具（如 AstroBox）安装 RPK
   - 手环进入配对态：设置 → 系统操作 → 连接新手机
   - AstroBox 连接设备 → 快应用 → 安装本地 `.rpk`
   - 装完回小米运动健康重连手机
   - ⚠️ 同名包会冲突，装新版前先卸旧版

## 首次设置

打开手机上的「导航环」，按设置清单三步走：

1. **允许通知读取** — 给"导航环"打开通知读取权限，它只读高德的通知
2. **后台不被冻结** — 把「导航环」和「小米运动健康」都设为自启动 + 省电无限制
3. **选模式并开桥** — 选步行或骑行，点「开启导航桥」

## 日常使用

1. 导航桥保持开启（重启手机后自动恢复）
2. 高德里搜地点，选步行或骑行，开始导航
3. 手环上的「导航环」页面自动打开，显示转向箭头 + 距离 + 路名
4. 新转向时震动一次；步行距转弯 30 米、骑行 100 米时再震一次
5. 导航结束后手环显示「暂无导航」

手环熄屏时不会自己亮屏，抬腕即可看到。长按方向文字可展开/收起诊断面板。

## 常见问题

| 现象 | 怎么办 |
|---|---|
| 开始导航后手环页没自动打开 | 看诊断页"最近一次自动拉起"的提示；也可在手环上手动打开 |
| 手环显示"暂无导航"但高德在导航 | 高德有时只发通用通知没有方向信息，等下一条带转向的通知 |
| 手环显示"连接中" | 检查导航桥是否开着、小米运动健康是否连着手环、有没有被省电策略限制 |
| 息屏后不更新 | 系统冻结了后台：确认两个应用都设了自启动 + 无限制 |
| OPPO 设备上方向不更新 | OPPO 的 SELinux 阻止 app 读取其他应用日志，需用 v0.8.4 Shizuku 版（见上方说明）；同时需在系统设置中「禁用系统优化」，否则通知监听服务无法绑定 |

## 验证状态

本项目的手环 11 适配**未在真机上运行过**。所有结论来自官方规格参数、文本宽度实测与构建产物校验。手机端代码零改动，验证状态与原项目一致。详见 [docs/band11-adaptation.md](docs/band11-adaptation.md) 第 5 节。

## 目录

```
app/                  Android 手机端（代码零改动）
band-app/             手环端 Vela 快应用（designWidth 212）
  src/
    manifest.json     designWidth 212, minAPILevel 1
    pages/index/      页面布局与样式（字号已放大）
    common/images/    14 个方向图标（168×168，SVG 重渲染）
scripts/
  build-rpk-band11.js 手环 11 专用构建脚本
  build-rpk.js        原版构建脚本（手环 9）
docs/
  band11-adaptation.md  手环 11 适配说明（改动清单、依据、未验证项）
design/
  band11-preview/     6 张 212×520 手环界面预览图
```

## 致谢

- 原项目 [MiNavigateRing](https://github.com/laizhixingxingdeli/MiNavigateRing) by laizhixingxingdeli
- [小米 Vela 快应用开发文档](https://iot.mi.com/vela/quickapp/)

## 许可

[MIT](LICENSE)。小米官方手机端 SDK 不随仓库分发（见 [docs/sdk-provenance.md](docs/sdk-provenance.md)）。

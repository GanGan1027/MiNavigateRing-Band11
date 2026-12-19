# 小米手环 11 NFC 适配说明

本文件记录把 MiNavigateRing（导航环）从**小米手环 9 NFC** 适配到
**小米手环 11 NFC** 的全部改动、依据与未验证项。

> 非官方项目，与小米、高德无关，也未获得其认可。给手环安装第三方应用有风险，
> 请先读 [小米官方 Vela 文档](https://iot.mi.com/vela/quickapp/)。

---

## 1. 两代手环的硬件差异

| 项目 | 手环 9 NFC（原版） | 手环 11 NFC（本次适配） |
| --- | --- | --- |
| 屏幕尺寸 | 1.62 英寸 AMOLED | **1.72 英寸 AMOLED** |
| 逻辑分辨率 | 192 × 490 | **212 × 520** |
| 峰值亮度 | 1200 nits | 2000 nits（HBM 1500 nits） |
| 蓝牙 | 5.4 | 5.4 |
| 电池 | 233 mAh | 233 mAh |
| 设备代号 | — | q66 / miwear.watch.q66cn |

来源：小米官网 [Xiaomi Smart Band 11 规格页](https://www.mi.com/global/product/xiaomi-smart-band-11/specs)。

**关键点**：手环 11 屏幕在宽度上多 20px（+10.4%）、高度上多 30px（+6.1%）。
快应用按 `designWidth` 做等比缩放，因此**主要工作是放大字号与图标，让大屏不被浪费**；
通信协议、解析逻辑、提醒语义全部与机型无关，一行未改。

---

## 2. 改动清单

### 2.1 `band-app/src/manifest.json`

| 字段 | 原值 | 新值 | 理由 |
| --- | --- | --- | --- |
| `config.designWidth` | `192` | **`212`** | 手环 11 逻辑宽度 |
| `minPlatformVersion` | `1070` | 删除 | 手环 11 快应用改用 `minAPILevel` |
| `minAPILevel` | — | **`1`** | 参照手环 11 社区快应用的通行写法 |
| `config.logLevel` | — | `"log"` | 与手环 11 参考项目一致 |
| `versionName` | `0.2.0-navigation` | **`0.3.0-band11`** | 版本标识 |
| `versionCode` | `11` | **`12`** | 递增 |

包名 `com.minavigatering.probe` 保持不变——**包名同时是手环 storage 的命名空间，
换包名等于存档清零**。

### 2.2 `band-app/src/pages/index/index.ux`（样式）

内容宽度从 176px（192−16）提升到 **196px**（212−16），据此重新定值：

| 元素 | class | 手环 9 | 手环 11 | 依据 |
| --- | --- | --- | --- | --- |
| 方向图标 | `.nav-icon` | 140×140 | **156×156** | 等比放大 |
| 方向文字 | `.title` | 42px | **38px** | 5 字"到达目的地"的硬上限是 39px |
| 距离（≤3 位） | `.distance-short` | 64px | **66px** | "999米"实测 189px < 196px |
| 距离（≥4 位） | `.distance` | 52px | **54px** | "1000米"实测 186px < 196px |
| 路名 | `.road` | 34px | **38px** | 5 字"进入人民路"实测 190px < 196px；40px 会溢出 |
| 环岛出口 | `.exit` | 26px | **30px** | "第2出口"实测 109px < 196px |
| 诊断行 | `.diag-line` | 15px | **15px**（不变） | 调试信息，默认收起 |

**字号是用 Pillow 按微软雅黑 Bold 逐条实测的，不是估算。** 测量脚本见文末。

### 2.3 方向图标资源

14 个方向图标从 140×140 **重新渲染为 168×168**。

原版是从 SVG 路径渲染的，本次沿用同一份 `band-app/src/common/icons.js` 中的
矢量路径，用 resvg 重新光栅化到 168×168，因此**放大后依然锐利**，
不是把 140px 位图拉伸。

### 2.4 新增构建脚本 `scripts/build-rpk-band11.js`

原 `scripts/build-rpk.js` 要求 `aiot` 退出码为 0。但 aiot-toolkit 2.0.5 在
Windows 上会在收尾阶段（"Migrate temporary project"）用 rimraf 删除
`.temp_band-app`；该删除在部分环境下被安全软件/沙箱拦截，导致 aiot 以非 0 退出，
**而 RPK 其实已经生成在 `.temp_band-app/dist/` 下**。

新脚本以"产物是否真实存在"为准而非退出码，并在取回后做完整校验：

- 包内 `manifest.json` 的 `versionName` / `versionCode` / `package` 与源码一致
- `config.designWidth === 212`
- `logo.png` 为 192×192（手环 11 官方应用同样使用 192×192 图标）
- 统计包内方向图标数量

### 2.5 单元测试 `band-app/test/startup.test.js`

图标尺寸断言从 140 更新为 168，并注明手环 11 的 `designWidth` 与 `.nav-icon` 尺寸。

### 2.6 手机端（Android）

**手机端代码一行未改。** 手机端只依赖"小米运动健康"作为通信中转，
对具体手环型号无感知；`app/src/` 内不存在任何 9 代/192×490 的硬编码。

---

## 3. 证书一致性（重要）

小米官方 interconnect 要求**手机 APK 与手环 RPK 必须同包名、同签名证书**。

本机没有 keytool 的原始环境，因此证书按下列方式生成，确保两端同源：

1. 用 `openssl` 生成 `private.pem` + `certificate.pem`（CN=MiNavigateRing Band11，10 年）。
2. **手环端**：RPK 构建直接用这两个 pem 签名。
3. **手机端**：把同一对 pem 用 `openssl pkcs12 -export` 打包成 `debug.jks`，
   配合 `signing.local.properties` 供 Gradle 使用。

验证方式（两者指纹必须相同）：

```bash
openssl pkcs12 -in app/signing/debug.jks -passin pass:<密码> -nokeys -clcerts \
  | openssl x509 -noout -fingerprint -sha256
openssl x509 -in app/signing/certificate.pem -noout -fingerprint -sha256
```

---

## 4. 构建与安装

### 4.1 手环端 RPK

```bash
node scripts/build-rpk-band11.js
```

产物：`band-app/dist/com.minavigatering.probe.debug.0.3.0-band11.rpk`

### 4.2 手机端 APK

```bash
export JAVA_HOME=<JDK 17 路径>
export ANDROID_HOME=<Android SDK 路径>
./gradlew :app:assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`

> 前提：`app/libs/xms-wearable-lib_1.4_release.aar` 必须存在（不随仓库分发）。
> 从官方示例包 `interconnect_dev_test_demo.zip` 中提取，
> 详见 `docs/sdk-provenance.md`。

### 4.3 装到手环

参考社区做法（**非官方路径，风险自负**）：

1. 手环进入配对态：设置 → 系统操作 → 连接新手机
2. 用第三方工具（如 AstroBox）连接手环
3. 设备页 →「快应用」→ + → 选择本地 `.rpk` → 安装
4. 装完回「小米运动健康」重新连接手机

> ⚠️ 同名包会冲突：装新版本前先在应用列表里卸载旧的。

---

## 5. 未验证 / 不声称通过

诚实说明本次适配的边界：

- **未在真机上运行过。** 所有结论来自官方规格参数、文本宽度实测与本地构建产物校验，
  没有手环 11 实机截图，也没有户外/夜间亮度下的观感验证。
- **长按手势在真机是否可用未验证**：诊断块的展开/收起依赖长按 `.title`，
  本次只能证明处理器与模板绑定正确，不能证明真机手势能被识别。
- **5 位及以上距离**（如 `10000米`）在 54px 下实测 219px > 196px，仍会换行。
  这与原版手环 9 的行为一致（原文档明确记录这档"可能换行"），
  本次**没有**通过截断、改单位或缩字来规避——保持语义不变。
- **诊断文字行**（如"生命周期 init=0 ready=0 show=0 tick=0"）在 196px 内会换行。
  原版 176px 下同样换行，属既有行为，且诊断默认收起。
- 骑行模式的真实导航、连续 30 分钟以上锁屏场景、手环运动记录中被顶掉的行为，
  均沿用上游未验证状态，本次未做实机测试。

---

## 6. 附：字号实测脚本

本次字号定值的依据（微软雅黑 Bold，内容宽 196px）：

```python
from PIL import ImageFont
F = r"C:\Windows\Fonts\msyhbd.ttc"
CW = 196
def w(t, s):
    f = ImageFont.truetype(F, s)
    return f.getbbox(t)[2] - f.getbbox(t)[0]

for text, size in [("1000米", 54), ("999米", 66), ("进入人民路", 38),
                   ("到达目的地", 38), ("第2出口", 30)]:
    got = w(text, size)
    print(f"{text} @{size}px = {got}px  {'OK' if got <= CW else '溢出'}")
```

实测输出：

```
1000米 @54px = 186px  OK
999米 @66px = 189px  OK
进入人民路 @38px = 190px  OK
到达目的地 @38px = 190px  OK
第2出口 @30px = 109px  OK
```

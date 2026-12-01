# 小黑桌宠 · Android 移植版

把 Mac/Windows 版《小黑桌宠》（Electron）的**渲染层原样搬进 Android WebView**，用一个透明置顶悬浮窗把它托在电视桌面上。
立绘、动作、表情、状态机、菜单、设置页、音效全部还是它自己的代码在跑，Android 这边只补宿主环境（窗口、触摸、存档、菜单、OTA）。

- 目标设备：天翼智慧屏 S100V8H（Android 9 / 1280×800 / density 160）
- 包名：`com.deepfish.xiaohei`
- 形态：少年（`h1b/h1w` 分层立绘）、黑猫（`v2tv` 整图）、嘿咻球，三套都在
- 当前版本：**1.0**（`v1.0`，`versionCode=100`），支持 OTA 自更新（见「OTA 更新」）
- 仓库：<https://github.com/coolsmile1026/xiaohei-pet-android>

> 注：本仓库 v1.0 是 **Java / aapt2 手动构建** 的重写版（2026-11-26 起）。
> 11-24 的 Kotlin/Gradle 初版技术文档保留在 [`README-旧版Kotlin.md`](README-旧版Kotlin.md)，
> 真机截图在 [`shots/`](shots/)，供对照参考。

---

## 一、架构

原版是 `透明窗口 + 鼠标穿透 + 主进程 IPC`。安卓没有等价物，拆成两层：

| 原版 | 这里 |
| --- | --- |
| BrowserWindow（transparent / alwaysOnTop / click-through） | `TYPE_APPLICATION_OVERLAY` 悬浮 WebView 铺满整屏，`FLAG_NOT_TOUCHABLE` 让点击全透给下层应用 |
| 主进程全局鼠标钩子判定「点到宠物了」 | 独立的小触摸接收窗，跟着渲染层上报的 `pet-box` 移动，只盖住宠物本体 |
| 渲染进程的鼠标事件 | 触摸窗把 `MotionEvent` 经 `evaluateJavascript` 合成成 `mousedown/mousemove/mouseup` 回灌页面 |
| `ipcRenderer` / Electron API | `shim.js` 提供兼容层，`XHNative` 桥接到 Java |
| 主进程 `openMenu2()` | `menu2` 原样在页面里跑，长按桌宠/遥控器长按 OK 触发 |
| 主进程持有 settings 对象 | `PetSettings` 用 SharedPreferences 持久化，改完推 `settings` 事件给渲染层 |
| 主进程 OTA | `OtaUpdater` + `ApkProvider`，见下文 |

**关键点：没有改一行原版渲染层代码。** 所有适配都在 `shim.js` 和 Java 宿主里。

---

## 二、目录

```
.
├── app/src/main/
│   ├── assets/web/
│   │   ├── renderer/          # 原版渲染层 JS + HTML（含 menu2/、settings、about 等）
│   │   │   ├── shim.js        # Electron 兼容层（菜单分派、IPC、音频、触摸、dock 适配）
│   │   │   ├── pageshim.js    # 小窗口（关于页）的假 ipcRenderer + OTA 状态桥
│   │   │   ├── settings.html/js/def.js  # 原版设置页（外观/行为/声音；玩法/按键/系统按电视版隐藏）
│   │   │   └── about.html     # 关于页：版本 / 更新 / 版权
│   │   └── assets/            # 解密后的 PNG、音效、视频、JSON
│   ├── java/com/deepfish/xiaohei/
│   │   ├── PetService.java          # 舞台 + 触摸层 + 小窗口 + IPC + OTA 状态机（核心）
│   │   ├── PetSettings.java         # 设置持久化（SharedPreferences）
│   │   ├── PetLauncherActivity.java # 启动入口：有悬浮窗权限直接拉起服务，无白屏
│   │   ├── SettingsActivity.java    # 无悬浮服务时的兜底设置页
│   │   ├── KeyWatchService.java     # 无障碍：遥控器方向键 / 长按 OK 呼出菜单
│   │   ├── DockWatchService.java    # 无障碍：真识别 Aerial dock 上沿
│   │   ├── BootReceiver.java        # 开机 / 解锁 / 插电 / 联网 多广播自启
│   │   ├── OtaUpdater.java          # OTA：版本比较 / 多线路竞速 / 下载校验 / 安装
│   │   └── ApkProvider.java         # 把下载好的 APK 以 content:// 交给系统安装器
│   ├── res/                   # 图标、样式、无障碍配置
│   └── AndroidManifest.xml
├── build_fresh.sh             # 从零构建：aapt2 → javac → d8 → zip → zipalign → apksigner
├── normalize_wav.py           # WAV 归一化（标准 PCM）
├── decode_v2.js               # 通用 obfuscator 字符串表解码器（分析用）
├── decrypt_from_mac.js        # 从 Mac 版解包素材（换素材时用）
├── update.json                # 自托管 OTA manifest（Releases API 的备用通道）
├── README-旧版Kotlin.md       # 11-24 Kotlin 版技术文档存档
└── shots/                     # 真机验证截图
```

---

## 三、构建

无需 Gradle，纯 Android SDK 命令行工具（aapt2 / javac / d8 / zipalign / apksigner）。

| 项 | 值 |
| --- | --- |
| 编译 SDK | 34 |
| minSdk | 26（Android 8.0） |
| 签名 | 构建脚本用 `build/debug.keystore`（与线上版本同签名，OTA 校验依赖它） |
| SDK 路径 | 见 `build_fresh.sh` 顶部 `SDK=` 变量，按本机改 |

```bash
cd fresh
bash build_fresh.sh
# 产物：xiaohei-pet-mac.apk
```

构建脚本会重新归一化音效，所以改完 JS/Java/resources 后直接重跑即可。

**换/补原版素材时**：原版安装包里的 PNG 是加密的，`decrypt_from_mac.js` 用 Mac 版密钥解包；
`normalize_wav.py` 把音效重写成电视 WebView 能播的标准 PCM。

**无障碍（遥控器菜单必须）**：重装后跑一次（服务列表是冒号分隔，脚本会把小黑追加进去）：

```bash
bash enable-a11y.sh 192.168.31.225:5555
```

---

## 四、操作方式（电视上）

- 点桌面 App 图标直接「叫小黑出来」——无白屏启动页。
- **触摸**：点小猫摸头，拖动拎起来，长按（约 600ms）呼出扇形菜单。
- **遥控器**：方向键在菜单项间环形导航、OK 执行、返回关菜单；未开菜单时方向键透传桌面；长按 OK 约 650ms 呼出菜单。
- 菜单：动作 / 撸猫 / 摸摸头 / 变成人（或变成猫）/ 嘿咻 / 躲起来 / 回主页（回 aerial 待机风景屏）/ 更多（设置 / 怎么玩 / 关于 / 退出小黑）。
- 设置页：外观（大小）、行为（活泼度/好奇心/摸头范围/待在原地/睡着点醒/人形行为）、声音。玩法/按键/系统三页按电视版隐藏（PC 专属）。
- 开机自启：`BootReceiver` 监听 BOOT_COMPLETED / USER_PRESENT / 插电 / 联网，任一延迟 2 秒拉起服务。

---

## 五、OTA 更新

菜单「更多 → 关于」打开关于页即自动检查一次；也可点「检查更新 / 现在更新」。

- **manifest**：默认 GitHub Releases `releases/latest`，备用仓库根 `update.json`。
- **国内网络**：manifest 与整包下载都带一组镜像前缀（gh-proxy.com / ghfast.top / gh-proxy.net / ghfile.geekertao.top / ghproxy.net），先并发竞速（各探 64KB、谁快用谁），下载中低速熔断。
- **版本比较**：逐段数字，`1.10 > 1.9`，`1.0 == 1.0.0`，忽略 `v` 前缀。
- **校验**：ZIP 魔数、包可解析、包名一致、版本不低于 manifest、签名与本机一致，才交系统安装器。
- **安装**：APK 经自家 `ApkProvider` 以 `content://` 暴露（Android 7+ 不能用 `file://`），交给系统安装界面。

换源：设备 `files/ota.txt`，第一行 manifest URL，`mirror: https://xxx/` 追加镜像，`mirror: none` 关内置镜像。

更新状态文件 `files/pet_ota.state.json` 是跨进程唯一真相（服务、控制页、关于页共用）。

### 发版铁律

1. `AndroidManifest.xml` 改 `versionName`（如 `1.1`）和 **`versionCode` 必须递增**（1.0→100、1.1→110），否则系统按「降级」拒装。
2. 更新 `update.json` 的 `version / url / size / notes`。
3. tag 必须是 `v<versionName>`，Release 附件名必须是 `xiaohei-pet-v<版本>.apk`；四者（versionName / tag / 附件名 / update.json.version）对不上会导致反复提示更新。
4. Release 必须是**已发布的正式版**（非 draft / 非 prerelease），`/releases/latest` 才返回它。
5. 仓库必须 public，镜像代理和 OTA 匿名读取附件。
6. 签名必须和线上一致，否则 OTA 校验不通过、系统也会拒装。

---

## 六、真机验证记录（2026-12-01，v1.0）

设备天翼智慧屏 `192.168.31.225:5555`（Android 9 / 1280×800），走真实桌宠菜单路径：

| 场景 | 结果 |
| --- | --- |
| 三形态（猫 / 人 / 嘿咻）站 Aerial dock 上沿，离开回落贴底 | 通过 |
| 遥控器长按 OK / 触摸长按呼出菜单，方向键导航 | 通过 |
| 设置页只显示 外观 / 行为 / 声音 / 关于（玩法/按键/系统隐藏），行为页 8 项参数真实生效 | 通过 |
| 猫动作子菜单去掉「上窗口」；「敲键盘」播放键盘动画 | 通过 |
| 点 App 图标无白屏直接进桌宠；开机自启（真实 reboot 验证） | 通过 |
| OTA：manifest 竞速 12 路，1.25s 拿到 `v1.0`（赢家为 GitHub API 直连，国内镜像自动跳过） | 通过 |
| OTA：关于页渲染「版本 1.0 / ✓ 已经是最新版 / 自动更新」，`about-state` IPC 正常 | 通过 |

> 未端到端验证的一步：让高版本真实覆盖安装（同版本系统按重装处理）。安装链路已验证到
> 「Intent 可解析 + 包名/版本/签名三重校验」，等 `versionCode=110` 的下一版可完成全流程。

---

## 七、版权

「罗小黑」角色版权归北京京东华春动画技术有限公司所有。本软件是非官方粉丝作品，与版权方无关，永久免费。
如版权方提出要求，我们会立即下架。APK 内素材来自 Mac 版解包，公开传播前请自行评估版权风险。

---

## 八、调试

- 日志：`adb logcat -s XHPet XiaoheiOta`
- 详细渲染日志：设备 `files/override/dev/trace.on` 建空文件，重启桌宠。
- 热更新：同名文件放到 `files/override/renderer/` 下可覆盖 assets 内的版本（`shim.js`、`settings.html` 等）。
- OTA 换源：设备 `files/ota.txt`（格式见「OTA 更新」）。

---

## 九、发布记录

| 项 | 值 |
| --- | --- |
| Release | <https://github.com/coolsmile1026/xiaohei-pet-android/releases/tag/v1.0> |
| 附件 | `xiaohei-pet-v1.0.apk` + `update.json` |
| `releases/latest` | `tag_name=v1.0`，已发布正式版 |

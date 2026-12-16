# 目-MU

> 把一部旧手机变成家里的「眼睛 + 耳朵 + 一点脑子」。
> 名字取自「目」的拼音 mù，读作「目」。

[English](README.en.md) ｜ 中文

---

## 这是什么

很多家庭想装个摄像头，但常见的方案要么把画面传到云端，要么一个月几十块订阅费。
**目-MU 把一部闲置安卓手机变成采集节点**：画面和声音都在**本机**处理，只有结论（几个人、有没有陌生人、谁在说话）
通过局域网给到你自己的电脑。不上云、不联外网、不需要账号。

它也可以只当一个**"有变化才录"的省空间录像机**：不联网、不开电脑，单机就能用。

## 功能

### 采集

| 模式 | 说明 |
|---|---|
| **守候**（视觉） | 每隔 N 秒看一帧，画面变化够大才录一段，平时几乎不占空间 |
| **连续录制** | 一直录，按段保存，停止时自动合成一整段 |
| **即时录像** | 立刻录一段（含事发前约 10 秒画面） |
| **只看 / 视听 / 只听** | 三态：只采画面 / 画面+声音 / 不碰相机只录声音 |

- 六档画质：原生 4K / 1080p / 720p / 480p + 录后压缩 360p / 240p
- 存储上限自动清理最旧记录；低空间自动停止
- **熄屏/锁屏继续值守**：前台服务 + 唤醒锁 + 电池优化豁免 —— 屏幕黑了采样和录像都不停
- **连续录制可选「不限时」**：单段最长 12 小时，点停止立即收尾，不用等上限
- **边播边录**：实时画面与录制可以同时进行，不再互相踢掉

### 本机智能分析（全部离线）

| 分析器 | 输出 |
|---|---|
| 画面活动（帧差） | 画面静止 / 轻微变化 / 有活动 |
| 在线学习（小型 SNN） | 熟悉 N% / 新画面（带"无纹理不学"守卫） |
| YOLO 数人 | 人 N 个（置信度可调） |
| 人脸检测 + 认人 | 脸 N 张；认出是谁则给名字与相似度 |
| 声纹（CAM++） | 谁在说话（音量门限 + 最短时长门限） |

**隐私设计**：白名单（谁算"认识"）以文件形式**由电脑生成**，手机只在本地做余弦比对，
对外只给"名字 + 分数"，**从不返回人脸/声纹特征值**。没有任何数据上传到互联网。

### 对外（局域网，只读）

内置一个手写的 HTTP 服务（不引第三方 Web 框架），6 位配对码换 token：

- `GET /api/v1/hello` 能力自述（摄像头档位、模型、白名单人数、能提供什么）
- `GET /api/v1/ai` 当前这一刻的结论；`GET /api/v1/ai/recent?since=N` 增量取每条记录的结论
- `GET /api/v1/events`、`/api/v1/file`（支持 Range 断点续传）、`/api/v1/thumb`
- `GET /api/v1/live.jpg` / `live.mjpg` 实时画面（640×480，约 15 fps，≈640 kbps）
- `GET /api/v1/live.wav` / `live.pcm` 实时声音（16 kHz 单声道；按需开麦克风，30 秒无人取自动关）
- 共享页 `GET /`：网页看列表、下载、看实时画面 + 右侧推理结果面板
- UDP 8931 多机自动发现（广播自己的真实端口与能力摘要）

协议细节见 [`docs/协议-目MU给assistant.md`](docs/协议-目MU给assistant.md)。

### 记录

录像库按天分组、可折叠，支持筛选（录到人 / 仅声音 / 已压缩）、60 分钟活动时间轴、长按多选批量删/发/压缩/合并。

## 目录结构

```
app/                 Android 应用（Kotlin + Jetpack Compose）
├─ src/main/java/com/example/visualrecorder/
│  ├─ event/         采集状态机、录制、AI 分发、入库（核心）
│  ├─ camera/        CameraX 封装、分辨率档位、实时画面
│  ├─ ai/            活动判断 / 在线学习 / YOLO / 人脸 / 声纹 / 发件箱 / 自检
│  ├─ audio/         只听录音、PCM 解码、实时声音源
│  ├─ share/         内置 HTTP 服务、页面、多机发现、客户端
│  ├─ settings/      DataStore 设置、数值微调、采集模式
│  └─ ui/            首页 / 分析中心 / 录像库 / 设置
docs/                交接文档、协议、设计说明、装机说明
tools/               电脑侧小工具（纯标准库 Python / PowerShell）
releases/            预构建 APK（见下）
```

## 构建

需要：

- JDK 17 或更高（本项目用 Android Studio 自带 JBR 测过）
- Android SDK：`compileSdk 35`、`build-tools 35+`
- Gradle 用仓库自带的 wrapper（9.6.0）

```bash
# 1) 指向你的 SDK
echo "sdk.dir=/你的/Android/Sdk" > local.properties

# 2) 打包（会自动按 ABI 分五个包）
./gradlew :app:assembleDebug

# 产物
app/build/outputs/apk/debug/app-arm64-v8a-debug.apk      # 主流手机
app/build/outputs/apk/debug/app-armeabi-v7a-debug.apk    # 老手机
app/build/outputs/apk/debug/app-x86_64-debug.apk         # 模拟器
app/build/outputs/apk/debug/app-universal-debug.apk      # 通用（很大）
```

> 都是 **debug 签名**，自己装用没问题；要发布请换成你自己的 release keystore。

## v2.2 更新（2026-12-16）

- **共享常驻**：打开「互联」共享后，切页、回桌面、锁屏都不再断开，电脑可随时访问；关闭开关才释放端口
- **配对记忆**：配对 token 持久化到本机（`files/share_paired.json`），重开共享或重启 App 不用重新配对；可点「清空配对」全部作废
- **白名单热加载**：人脸/声纹白名单文件替换后自动重新加载，不用重启 App
- **结构化识别结果**：`/api/v1/ai`、`/api/v1/ai/recent` 与本地事件新增 `faceScore`（0~1，无人脸时为 `null`），人数/脸数/人名直接来自结构化状态，不再从中文展示文案里抠
- **状态上报与推送重试**：共享开启/关闭向 `push_url` 的 `/status` 上报状态（开启期间每 30 秒重发）；识别结果 POST `/ai` 失败自动重试（最多 3 次，间隔 1s、2s）

## v2.1 更新（2026-12-13）

- **熄屏保活**：屏幕黑了采样和录像都不停（前台服务 + 唤醒锁 + 电池优化豁免）
- **不限时录制**：连续录制可选「不限」，单段最长 12 小时，点停止立即收尾
- **边播边录**：实时画面与录制同时进行，不再互相踢掉
- **首页重做**：采集模式二选一（全程录 / 变化才录），实时直播独立开关，分组更清楚
## 预构建安装包

**到 [Releases](https://github.com/m0hv1217/MU/releases) 页面下载**（仓库里不再重复存二进制，省得每次 clone 拉 90 MB）：

| 文件 | 适用 | 大小 |
|---|---|---|
| `mu-arm64-v8a.apk` | 主流手机（2017 年后的基本都是） | 48.1 MB |
| `mu-armv7.apk` | 老手机（32 位 ARM） | 42.9 MB |

校验值记录在 [`releases/SHA256SUMS.txt`](releases/SHA256SUMS.txt)。
模拟器用的 x86 / x86_64 包，以及超过 GitHub 单文件 100 MB 限制的通用版，请自行用 `./gradlew :app:assembleDebug` 构建。

### 校验下载完整性（SHA-256）

| 文件 | 大小 | SHA-256 |
|---|---|---|
| `mu-arm64-v8a.apk` | 50,411,757 字节 | `c958df467ac210a9336a890ac50a1ecdb8373c89709532844224566eaf7c1883` |
| `mu-armv7.apk` | 45,003,657 字节 | `0fb579c7bbe3316ba5dcd0a8c6d879b0d222879150c5953d9140e737c99aefa5` |

校验命令：

```powershell
# Windows
Get-FileHash .\mu-arm64-v8a.apk -Algorithm SHA256
```
```bash
# Linux / macOS
shasum -a 256 mu-arm64-v8a.apk
```

也可以直接对照 [`releases/SHA256SUMS.txt`](releases/SHA256SUMS.txt)。

## 模型需要你自己准备（重要）

**仓库里不包含任何模型权重**，原因见 [NOTICE.md](NOTICE.md)（YOLO 是 AGPL、InsightFace 权重仅限非商用）。
把模型放到手机的应用私有目录 `files/models/`，按文件名自动识别：

| 文件名含 | 用途 | 来源 |
|---|---|---|
| `yolo`（`.onnx`） | 数人 | Ultralytics YOLOv8（**AGPL-3.0**，请自行遵守） |
| `det_` / `face` | 人脸检测（SCRFD） | InsightFace model zoo（**非商用**） |
| `w600k` / `arcface` / `embed` | 人脸特征（512 维） | InsightFace model zoo（**非商用**） |
| `campplus` / `speaker` / `3dspeaker` | 声纹（CAM++，192 维） | 阿里 3D-Speaker（Apache-2.0） |

没有模型也能跑：守候、连续录制、即时录像、实时画面、实时声音、共享、记录管理全部可用，
只是"数人/认人/认声音"这些分析项为空。详见 [`docs/models/README.md`](docs/models/README.md)。

## 电脑侧工具（`tools/`）

| 工具 | 用途 |
|---|---|
| `工具-找手机.py` | 自动发现局域网里的手机（先听广播，听不到就扫网段） |
| `工具-查看手机.py` | 看手机状态与能力；`--ai 配对码` 顺便看推理结果 |
| `工具-看画面.py` | 取一帧 / 连续收帧并统计帧率 |
| `工具-听声音.py` | 近实时听现场声音（分段拉 WAV，带电平显示） |
| `工具-监听识别结果.py` | 增量拉每条记录的结论到 `识别结果.jsonl` |
| `工具-接收识别结果.py` | 电脑端接收手机主动推送（监听 8930） |
| `工具-从录像生成人脸白名单.py` / `工具-从录音生成声纹白名单.py` | 用素材生成白名单 |

全部只用 Python 标准库，不用 pip 装任何东西。

## 数据存在哪

| 内容 | 位置 |
|---|---|
| 录像 / 录音 | 手机 `Movies/目-MU/`、`Recordings/目-MU/` |
| 记录索引、活动标记、发件箱 | 应用私有 `files/` |
| 模型、白名单 | 应用私有 `files/models/`、`files/*_whitelist.json` |

备份 = 拷走上面这些目录。

## 已知限制

- 实时画面是 **MJPEG 快照流**（约 15 fps），不是 30 fps 视频；暗光下偏黑
- 连续录制切段之间有 100–300 ms 空隙，合成后接缝会跳一下（CameraX 限制）
- 声纹没做真正的 VAD，只靠音量门限；持续噪声（风扇/空调）可能被算成"陌生声音"
- 认人/认声音需要白名单；没有名单时只数数量、不猜是谁
- 4K 约 20 GB/小时，长时值守建议 240p（约 0.18 GB/小时）
- 系统深度休眠仍可能杀进程（已用前台服务 + 常驻通知降低概率）

## 许可证与致谢

本仓库**自有代码**采用 [MIT 许可证](LICENSE)。

用到的第三方组件与模型各自保留其许可证，详见 [NOTICE.md](NOTICE.md)。特别感谢：

- **ONNX Runtime**（微软，MIT）—— 手机上跑模型靠它
- **AndroidX / Jetpack Compose / CameraX / DataStore**（Apache-2.0）
- **Ultralytics YOLOv8**（AGPL-3.0）、**InsightFace**（非商用）、**阿里 3D-Speaker**（Apache-2.0）—— 模型来源

## 免责声明

本软件用于自己家里的设备。**在他人身上使用摄像头与录音前，请遵守当地法律法规并取得同意。**
作者不对使用者的合规性负责。

## 交接文档

- [`docs/交接-工程总览.md`](docs/交接-工程总览.md) —— 半小时上手：目录职责、数据落位、接口、设计决策、踩坑表
- [`docs/交接-给下一个AI.md`](docs/交接-给下一个AI.md) —— 更细的增量说明与验证方法
- [`docs/装机说明.txt`](docs/装机说明.txt) / [`docs/交付自验清单.txt`](docs/交付自验清单.txt)

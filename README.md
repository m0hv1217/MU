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

### 蜂群网络（HiveLink v0，v2.8 实验性）

- **是什么**：给设备一个独立的蜂群身份（`hive_node_id` + EC P-256 密钥 + 自签 X.509 v3 证书 + SPKI 指纹），在局域网里通过 UDP 发现、6 位码双向确认配对、TLS 1.3 双向认证（mTLS）+ SPKI 固定，互读身份/能力表并交换签名声明。v0 只到「身份 / 信任 / 能力表 / 签名声明」这一层；自 v2.7 起 `POST /hive/v0/ops` 启用只读 `events.list` / `events.thumb`（默认全关，需在信任列表逐台授权 `allowed_ops`；单文件 ≤200MB，`events.file` 已于 v2.8 启用）。
- **怎么开**：首页 →「蜂群网络」→ 打开「开启蜂群」开关；页面可改名字、查看本机指纹与 node_status、发现列表、开配对窗口/确认/拒绝、添加设备（选设备或手输 `IP:配对端口` + 6 位码）、信任列表撤销、节点表与重置本机身份。开关状态持久化；重新打开界面时若上次是开启则自动恢复。
- **端口**：主端口 `8950–8959`（优先复用 `files/hive/port.json` 上次端口）；配对端口仅在 120 秒窗口内由系统临时分配；发现 UDP `8931`（`hive-announce`，与旧 `mu-announce` 共存，互不干扰）；旧共享 `8899–8909` 与 `/api/v1/*` 完全不变。
- **数据存放**：应用私有 `files/hive/`：`identity.json`（公开身份）、`identity_cert.pem`（证书字节复用，重启不重签）、`identity.key`（仅软件密钥时）、`trust/<node_id>.json`、`counter.json(+bak)`、`caps_state.json`、`port.json`、`nodes.json`（节点表持久化）、`audit.jsonl`。备份拷这个目录即可；卸载 App 会清空（重置身份需重新配对）。
- **隐私边界**：私钥、配对码、token、人脸/声纹数据永不出现在日志、HTTP 响应、UDP 广播、`identity.json` 与审计中；`hive-announce` 只含白名单字段（node_id/boot_id/name/port/pairing/pair_port/caps_*/ts）；广播只是线索，身份只在 TLS + SPKI 阶段验证；审计不存音视频。签名声明与节点表落盘 `files/hive/nodes.json`（原子写 tmp+fsync+rename；重启恢复行时把 link_status/session_status 重置为 unknown/none、链路计时清零，TTL 过期按 unknown 显示；只存公开字段不含私钥；重置身份时一并删除）。
- **已知限制**：
  - PC 侧信任记录记的是配对时 MU 的 `main_port`，PC 只在没有 host/port 时才查发现列表 → MU 换 IP/端口后 PC 不会自动纠正（MU 侧直连失败时会先用发现列表刷新 trust 地址/端口再重试；PC 侧自动纠正仍属 v0 已知限制）。
  - 对端能力表版本合并（§5.1）：收到更大 `caps_revision` 声明后引擎后台（2/5/10/30 秒退避）用已信任 mTLS 连对端主端口 `GET /hive/v0/caps`，四项校验（摘要自洽 / 摘要=声明 / rev=声明 / schema=声明）全过才更新；不符或同 revision 异 digest 标 `caps_conflict`（节点表显示「能力表冲突」），更小 revision 丢弃，同 revision 同 digest 忽略；取不到保留旧值并重试。
  - L0–L3 服务调用留待下一批（v1）；2 跳 gossip 接收/转发到 hops=2，`hops>2` 丢弃；直连邻居 link 变 suspect/down（含 bye）时，经它看的 relayed 行 `node_status` 立刻置 unknown。
  - 电量守护暂停时 `node_status=maintenance`、停 UDP 广播、禁止开新配对窗并关闭已开窗口（不假装在线）。
  - 旧 `mu-announce`（旧共享发现）仍只发 `255.255.255.255`：手机处于热点形态（默认路由走蜂窝）时该广播可能到不了局域网，属既有行为；蜂群自己的 `hive-announce` 已同时发各网卡定向广播（2026-12-17 QA 第 1 轮 S1）。
- **仍未做（v0 之外）**：蓝牙/mDNS/跨网段/互联网穿透、L0–L3 服务调用（v1）、密钥轮换 `key/rotate`（v0.1）、`start_all.py/stop_all.py` 接入、PC 侧 IP/端口变化自动纠正、陌生人出现时可选播报。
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

## v2.15 更新（2026-12-22）

- **推流测试页排版**：功能测试与连接测试内容改为可滚动区域，底部四模式键行（USB / 局域网 / 蓝牙 / 本地）与结论条固定不滚动；录音 tab 有结果并保存日志后，四个模式键仍在一屏内可见。
- **常亮位随生命周期管理**：按 Home 进入后台（ON_STOP）时清除窗口的 FLAG_KEEP_SCREEN_ON，回到 App（ON_START）时按当前有效常亮规则重新加上；「提示屏」页仍在打开期间保持常亮，退回主页后恢复原规则。
- **版本**：versionCode 17 / versionName "2.15"。

## v2.14 更新（2026-12-21）

- **手机提示屏（无线蜂群 `screen.show`）**：`POST /hive/v0/ops` 新增第 6 个 op `screen.show`（需在手机「蜂群网络 → 信任列表 → 授权（设备授权）」里逐设备打开「手机提示屏（screen.show）」，**默认关**，关闭立即生效）：
  - 请求 `{"op":"screen.show","args":{"text":"...","duration_ms":30000}}`：`text` 去首尾空白后 1–200 个字符（按 Unicode 码点计，emoji 算 1 个）、`duration_ms` 1000–600000 整数（缺省 30000）；未知 args 忽略。
  - 成功返回轻信封 `{"ok":true,"op":"screen.show","result":{"shown":true,"duration_ms":N}}`；**手机没在前台打开「提示屏」页面** → 503 `unavailable`「手机未打开提示屏页面」（`retryable=true`）；未注入提示屏 → 503「手机端不支持（请升级 MU）」（`retryable=false`）；未授权 403「缺少授权：screen.show」；参数错 400；限速 30 次/60 秒（按 peer+op，超限 429）。
  - 审计：`screen.show` 每次调用（成功/失败）逐次一条，**不进** v2.13 媒体节流；访问记录显示「手机提示屏（screen.show）」。
  - **MU 新页面「提示屏」**：首页 →「数据与连接」→「📺 提示屏」；全屏黑底大字（按字数分档 72/52/36/26 sp，长文可滚动）、页面开着时保持亮屏、点屏幕提前关、倒计时到点自动回到「等电脑发来提示…」；不发声、不震动、不改亮度；仅手机前台开着该页面时受理，切后台/锁屏/退出即失效（不做后台弹窗）。
  - 设备授权弹层新增第 6 个开关「手机提示屏（screen.show）」（默认关，弹层可滚动）；协议详见 `docs/协议-目MU给assistant.md` §7.9。
- **版本**：`versionCode 16 / versionName "2.14"`；`:app:hiveSelfTest` PASS=770 FAIL=0、`:app:powerGuardSelfTest` 34/34、`:app:assembleDebug` 构建成功。
## v2.13 更新（2026-12-20）

- **无线蜂群版手机麦克风 / 摄像头**：蜂群 `POST /hive/v0/ops` 新增两个媒体 op（均需在手机「蜂群网络 → 信任列表 → 授权」里逐设备打开，**默认关**，关闭立即生效）：
  - `mic.chunk`：`args.ms` 整数 100–1000（缺省 400），成功返回 HTTP 200 `application/octet-stream` + `X-Audio-Format: pcm-s16le-16000-mono`，恰好 `32×ms` 字节的 16 kHz 单声道 s16le PCM；复用 `LiveAudioSource` 单例（30 秒无人取自动停）。手机锁屏/后台受 Android 14 前台服务限制时可能取不到，请把 MU 放前台或打开「USB 外接」。
  - `camera.snapshot`：忽略参数，成功返回 HTTP 200 `image/jpeg` 原始 JPEG；复用 USB 外接同一拍照路径（当前选中摄像头），**无需插线，但必须先在 MU 设置页打开「USB 外接（给电脑当麦克风/摄像头）」开关**。
  - 失败返回 503 `unavailable` + 中文原因；未授权 403「缺少授权：<op>」；`mic.chunk` / `camera.snapshot` 各 600 次/60 秒、按 peer+op 独立限速；审计对成功 60 秒 1 条、失败按错误码 10 秒 1 条（其它 op 照旧逐次），`/hive/v0/ops` 的节点表落盘节流 5 秒。
  - 授权弹层标题改为「设备授权」，新增「听手机麦克风（mic.chunk）」「看手机摄像头（camera.snapshot）」两个开关（默认关）；访问记录显示中文标签。详细协议见 `docs/协议-目MU给assistant.md` 7.8。
- **版本**：`versionCode 15 / versionName "2.13"`。

## v2.12 更新（2026-12-20）

- **手机当电脑扬声器（USB 外接新增 `POST /attach/speaker`）**：`AttachServer` 新增唯一写入型端点 `POST /attach/speaker`，请求体为裸 PCM 流（`X-Audio-Format: pcm-s16le-48000-mono`，48 kHz / 单声道 / 16-bit LE），不带 `Content-Length`、读到 EOF 结束；手机端边收边用 `AudioTrack`（`USAGE_MEDIA` + `CONTENT_TYPE_MUSIC`，`MODE_STREAM`，缓冲 ≥200 ms）播放。同一时间只允许一路（第二路 `409 {"error":"扬声器占用中"}`），`GET /attach/speaker` 返回 `405` + `Allow: POST`，带 `Transfer-Encoding: chunked` 返回 `400`，建轨失败返回 `503`。`GET /attach/hello` 新增 `speaker` 能力：`{"available":true,"sampleRate":48000,"channels":1,"bits":16}`。扬声器随 USB 外接一起启停，不新增开关与通知；`--es attach off`、通知「停止外接」或 Activity 销毁会关闭连接并释放 `AudioTrack`。播放音量由手机媒体音量决定；来电或系统其它音频可能使其静音/暂停；手机麦克风与手机扬声器同时开启会自激回声，语音对话时请二选一或改用电脑麦克风。详细协议见 `docs/协议-USB外接.md` 第 8 节。
- **版本**：`versionCode 14 / versionName "2.12"`。

## v2.11 更新（2026-12-20）

- **推流测试页**：首页「数据与连接」新增「推流测试」卡片，页内自上而下为功能测试、连接测试终端和四模式结果条：
  - **功能测试**：`拍照` / `录像` / `录音` 三切换。拍照显示缩略图、文件名、宽×高、字节数；录像显示 `mm:ss.s` 计时、停止后显示文件名/时长/大小并可点击用系统播放器播放（60 秒自动停，切 tab/返回/退后台自动停并保存，再录生成新文件）；录音显示最近约 3 秒 RMS 波形与「有声音/静音」指示，输出 16 kHz 单声道 16-bit WAV，停止后回填 44 字节 WAV 头，空数据提示「没有录到声音」并删除。文件统一位于 `getExternalFilesDir("streamtest")`，前缀 `streamtest_`（同秒重名自动加 `_2`）。
  - **可选摄像头 ID**：拍照/录像右上「摄像头」列出 `CameraCatalog.enumerate` 扫描到的全部摄像头（`label · ID x`，带等效焦距）和「默认（后置主摄）」；本页选择不改全局设置，绑定后用 `Camera2CameraInfo.cameraId` 显示实际生效 ID；所选 ID 不可用时提示「所选摄像头不可用，已回退后置主摄」。相机/麦克风被占用或未授权时显示中文提示并给重试/申请入口，不抢占用中的硬件；本页只解绑自己的 CameraX 用例，绝不 `unbindAll()`。
  - **连接测试**：黑底等宽终端框可运行 `USB` / `局域网` / `蓝牙` 探测并追加带时间戳的 `✓/✗` 摘要（最多 200 行、自动滚底，探测期间禁用按钮不并发）。USB 依次显示设备连接、连接对象、连接状态（8935 外接服务 + `127.0.0.1:9100/api/streamtest/ping` 耗时）、支持的软件（仅 `HTTP 200 && app=="assistant"` 判为 Windows 家庭助手）与结论；局域网显示 Wi‑Fi/IP、蜂群节点（逐节点使用自身地址和端口 1500 ms 探测可达性）、本机共享服务（8899）与结论；蓝牙显示权限/开关/已配对设备，并固定提示「蓝牙推流通道：尚未开发」。
  - **本地与日志**：本地模式只检查 `getExternalFilesDir("streamtest")` 可写、剩余空间和 `streamtest_` 文件数。`保存日志` 写入 `streamtest/logs/streamtest_log_<yyyyMMdd_HHmmss>.txt`（重名不覆盖），比屏上多记录原始结果、设备、端口、地址、耗时、错误、app=2.11、机型、Android 版本和本页 cameraId，保存后显示绝对路径并可经 FileProvider 分享；底部 `USB` / `局域网` / `蓝牙` / `本地` 四按钮与结果条同步。
- **权限与文件共享**：`AndroidManifest.xml` 新增 `BLUETOOTH_CONNECT`（API 31+ 页内运行时申请）与 `BLUETOOTH`（maxSdkVersion 30），挂载 `androidx.core.content.FileProvider`（authority `${applicationId}.fileprovider`，复用 `res/xml/file_paths.xml`）；视频/音频播放与日志分享使用 `content://` + `FLAG_GRANT_READ_URI_PERMISSION`。详细协议见 `docs/协议-USB外接.md` 第 7 节。
- **版本**：`versionCode 13 / versionName "2.11"`。
## v2.10 更新（2026-12-20）

- **USB 外接（给电脑当麦克风/摄像头）**：设置页「屏幕常亮」之后、「电量守护」之前新增「USB 外接（给电脑当麦克风/摄像头）」开关（默认关、不落盘、App 重启后不自动开）。打开后在通知栏显示「USB 外接中：麦克风 / 摄像头」常驻通知（带「停止外接」按钮），并在手机回环地址 `127.0.0.1:8935` 提供只读 HTTP 端点（只能经 USB `adb forward` 访问，局域网 IP 访问不通）：
  - `GET /attach/hello`：设备与能力信息（`app/model/name/androidSdk`、麦克风 `available/sampleRate/channels/bits/error`、摄像头 `available/cameraId/label/width/height/error`；宽高取最近一帧 JPEG 的 SOF 实测值，未出帧为 0）。
  - `GET /attach/mic.pcm`：16 kHz 单声道 16-bit LE PCM 连续流（响应头 `X-Audio-Format: pcm-s16le-16000-mono`）。
  - `GET /attach/camera.jpg`：最新一帧 JPEG；`GET /attach/camera.mjpg`：`multipart/x-mixed-replace; boundary=frameboundary` 连续画面（约 8 fps）。
- **唤起与安全**：`adb shell am start -n com.mumu.collector/com.example.visualrecorder.MainActivity --es attach on|off`（Activity 加 `launchMode="singleTop"`，开关幂等）；缺 `RECORD_AUDIO` 时请求权限并返回中文错误；录制/值守占用相机时只提供麦克风并如实报错；切换摄像头后外接画面跟着变；关闭开关、通知栏「停止外接」、Activity 销毁都会释放 8935 与前台服务。
- **版本与自测**：`versionCode 12 / versionName "2.10"`；`:app:hiveSelfTest` PASS=643 FAIL=0，`:app:powerGuardSelfTest` 34/34，`:app:assembleDebug` 成功。
- **限制**：当前手机麦克风/摄像头只在「家庭助手」里可用；微信 / Zoom / 浏览器里还选不到（后续需要虚拟声卡 / OBS 虚拟摄像头）。详见 `docs/协议-USB外接.md`。

## v2.9 更新（2026-12-19）

- **摄像头选择**：设置页新增「摄像头」一栏（「默认（后置主摄）」+ 本机扫描到的每颗摄像头，显示名称、ID 与等效焦距）；选中后预览、拍照、录像、监控、预录、AI 抽帧与共享抓拍/实时画面全用这颗镜头。选择持久化到 DataStore 的 `camera_id`，重启保持；所选摄像头不可用时回退默认后置并提示「所选摄像头不可用，已用后置主摄」。录制/监控/直播进行中禁止切换并提示中文原因；切换时按新镜头重建 Recorder/ImageCapture 并重探分辨率档位（旧档不支持时走现有回退提示），切换失败自动回滚原摄像头并提示。共享服务能力表里的摄像头档位按「开启共享时选中的镜头」一次性探测，共享开着时切换摄像头不刷新档位，重开共享才刷新。
- **版本与自测**：`versionCode 11 / versionName "2.9"`；`:app:hiveSelfTest` PASS=643 FAIL=0，`:app:powerGuardSelfTest` 34/34，`:app:assembleDebug` 成功。

## v2.8 更新（2026-12-19）

- **事件原文件下载（`events.file`）**：手机端 `POST /hive/v0/ops` 新增第三个只读 op `events.file`（`args.id`、`offset` 缺省 0、`length` 1..4194304 缺省 4 MiB，未知 args 忽略）；成功 200 原始字节（无信封），`Content-Type` 为 `video/mp4` 或 `audio/mp4`，附响应头 `X-File-Size / X-Offset / X-Length`；单文件上限 200 MiB，末尾块可短，`offset >= size` / 超 200 MB / 读取失败分别 400 / 400 / 500；只走 `contentResolver.openInputStream(content://…)` 分块读取，不整文件进内存。限速每 peer 每 op 独立：`events.file` 120 次/60s（list 30、thumb 300 不变）。每次请求写审计（成功 `count`=本次返回字节数；200 MiB=50 块=50 条）；手机「访问记录」只显示最近 20 条，一次下载会占满（设计取舍）。默认 4 MiB 块时 200 MiB=51 次 < 120，2 个并行 102 次 < 120，3 个并行会 429。
- **授权弹层第三开关**：信任列表「授权」里 `取原文件（events.file）` 由灰置改为可用 Switch（默认关；可单独开启，单开时 `events.file` 200 而 list/thumb 仍 403）；说明改为「允许对方下载原始录像/录音（单文件 ≤200MB）；随时可关，关掉立即生效」；切换立即写 `trust/<node_id>.json` 的 `allowed_ops` 并审计 `allowed_ops_changed`，逐请求复读、关掉立即 403；访问记录显示名「取原文件（events.file）」。
- **版本与自测**：`versionCode 10 / versionName "2.8"`；`:app:hiveSelfTest` PASS=643 FAIL=0，`:app:powerGuardSelfTest` 34/34，`:app:assembleDebug` 成功。

## v2.7 更新（2026-12-19）

- **跨设备可见性第一块（能力详情 + 事件清单/缩略图 + 授权）**：手机「蜂群网络」节点表点已信任直连节点 → 实时 `GET /hive/v0/caps` 弹层显示能力详情（名字、短指纹、它自己说的状态、我这边看到的链路与 session、caps_revision、摘要核对四项、逐项服务「可用｜不可用（原因）」、limits）；尚未收到签名声明时显示「尚未收到签名声明，暂无法核对（摘要自洽 通过/不通过）」，离线或校验不过显示「取不到（离线/校验不过）」；本机行无弹层，未信任/中继行提示不能直接取能力详情。
- **事件授权（默认全关、单向、逐请求复读）**：信任列表每台已信任设备加「授权」→ `看事件清单（events.list）`、`看缩略图（events.thumb）` 两开关（默认关；`取原文件（events.file）` 自 v2.8 起启用为第三开关）；切换立即写 `trust/<node_id>.json` 的 `allowed_ops` 并审计 `allowed_ops_changed`（peer_node_id/before/after），无需重启、逐请求复读，撤销信任/重新配对清空，蜂群关闭时按钮禁用并提示「先开启蜂群」。
- **手机端 `POST /hive/v0/ops`（mTLS，只读）**：`events.list`（limit 1..50 整数、缺省 20；before_ms 整数严格小于；按 createdAtMs 倒序；不含 uri/fileName/路径；`kind` 由 `videoWidth>0 && videoHeight>0` 派生 `video` 否则 `audio`，`hasThumb=(kind=="video")`）与 `events.thumb`（200 + `image/jpeg` 原始字节（二进制响应无信封）；未知/音频/失败 404）；成功=轻信封 `body{ok,op,result}`，错误=信封 `error{code,message}`（400/403/404/429/500）；`allowed_ops` 默认空，缺授权 403；限速每 peer 滑动窗口 list 30 次/60s、thumb 300 次/60s 分开计数；每次调用（含 400/403/404/429）写 `files/hive/audit.jsonl`（`event=ops`、`peer_node_id`、`op`、`ok`、`error?`、`count?`）；`events.file` 于 v2.8 启用（120 次/60s，分块二进制 + X-File-Size/X-Offset/X-Length）。
- **访问记录**：蜂群网络新增「访问记录」入口，列出最近 20 条 ops 访问（时间、对方、动作、结果：成功/被拒/错误）。
- **版本与自测**：`versionCode 9 / versionName "2.7"`；`:app:hiveSelfTest` PASS=575 FAIL=0，`:app:powerGuardSelfTest` 34/34，`:app:assembleDebug` 成功。

## v2.6 更新（2026-12-18）

- **蜂群节点表落盘归一化**：启动加载 `files/hive/nodes.json` 后，若磁盘里还留着重启前的 `link_status`/`session_status`/`link_down`/链路计时，构造期一次性写回归一值（unknown / none / false / 0）；读路径不写盘，再次加载无变化时不重写（mtime 不变），目录不存在不创建。
- **中继恢复即时**：直连邻居从非 up 回到 up（含 90 秒 suspect 后流量回流）时，经它看的 relayed 行按仍未过期的已接受声明重算 `node_status`（`link_status/session_status` 仍 unknown/none；`accepted_counter`/`conflict`/`seen` 不变；TTL 已过期的声明仍 unknown）；出站同步在合并声明前先记流量，避免漏判「非 up → up」。
- **版本与自测**：`versionCode 8 / versionName "2.6"`；`:app:hiveSelfTest` 新增中继恢复（TTL 内恢复 / 过期不恢复）、落盘归一化（写回 / 无变化不重写 / 缺失目录不创建）用例（PASS=450 FAIL=0）；`:app:powerGuardSelfTest` 34/34。

## v2.5 更新（2026-12-17）

- **蜂群 v0 收尾（节点表落盘 / 能力表合并 / 界面）**：节点表落盘 `files/hive/nodes.json`（原子写；强杀重开后行仍在，link/session/链路计时重置，TTL 过期按 unknown）；收到对端更高 `caps_revision` 声明后后台 `GET /hive/v0/caps` 四项校验并更新，冲突显示「能力表冲突」；节点表行显示来源（direct / relayed via 名字 hops=N）、本机 TTL、caps_revision、冲突标记；顶部提示条固定置顶（N1）；关闭蜂群后不再显示「当前状态 / 电量 / 能力表」运行态行（N2）。
- **版本与自测**：`versionCode 7 / versionName "2.5"`；`:app:hiveSelfTest` 新增 nodes.json 落盘恢复、链路计时重置、TTL 过期 unknown、caps 合并四分支与中继掉线用例（PASS=428 FAIL=0）；`:app:powerGuardSelfTest` 34/34。

## v2.4 更新（2026-12-17）

- **蜂群网络（HiveLink v0）**：首页新增「蜂群网络」入口；独立蜂群身份（EC P-256 + 自签 X.509 v3 + SPKI 指纹，优先 AndroidKeyStore、失败退软件密钥文件并如实记录）、UDP 8931 发现（`hive-announce` 与旧 `mu-announce` 共存）、6 位码双向确认配对、TLS 1.3 mTLS 主端口 8950–8959（端口落盘复用）、临时配对端口、签名声明与 `table/sync`、信任列表与撤销、内存节点表；电量守护暂停时 `maintenance` 且停广播/禁配对窗
- **自测**：新增 `:app:hiveSelfTest`（附录 F 向量、JCS 边界用例、声明/节点表/counter、caps revision 落盘、配对状态机、会话/重连、X.509 证书）；`app/build.gradle.kts` 版本号 2.4（versionCode 6）
## v2.3 更新（2026-12-16）

- **电量守护**：设置页新增「电量守护」区块（总开关、自动 / 只在充电时共享 / 始终共享三档、温度保护，默认开启）；自动档未插电时熄屏省电、画面无变化时跳过 AI 分析，电量 <20% 自动暂停共享与采集，≥25% 或插电自动恢复；≥43℃ 暂停并在 5 分钟后复测，降下来自动恢复
- **`/status` 带电量**：`POST /status` 追加 `battery:{level, charging, pause_reason}`，旧字段不变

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
| `mu-arm64-v8a.apk` | 主流手机（2017 年后的基本都是） | 49.1 MB |
| `mu-armv7.apk` | 老手机（32 位 ARM） | 43.9 MB |
| `MU-v2.14-source.zip` | 源代码 zip（对应 tag `v2.14`） | 约 1 MB |

发布页还附校验文件 `SHA256SUMS.txt`（SHA-256）与 `MD5SUMS.txt`（MD5）。

校验值记录在 [`releases/SHA256SUMS.txt`](releases/SHA256SUMS.txt)。
模拟器用的 x86 / x86_64 包，以及超过 GitHub 单文件 100 MB 限制的通用版，请自行用 `./gradlew :app:assembleDebug` 构建。

### 校验下载完整性（SHA-256）

| 文件 | 大小 | SHA-256 |
|---|---|---|
| `mu-arm64-v8a.apk` | 51,439,439 字节 | `d3c78f89dffce005d890a63515bc573364c11746b9c0f5e5a6b54b5dde2a2372` |
| `mu-armv7.apk` | 46,031,339 字节 | `10776971838d9e7ab6e54a549b69d00b43c6242779064f7e34b47ce288c48307` |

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
| 蜂群身份 / 信任 / counter / 节点表 / 审计 | 应用私有 `files/hive/`（见「蜂群网络」） |

备份 = 拷走上面这些目录。

## 已知限制

- 实时画面是 **MJPEG 快照流**（约 15 fps），不是 30 fps 视频；暗光下偏黑
- 连续录制切段之间有 100–300 ms 空隙，合成后接缝会跳一下（CameraX 限制）
- 声纹没做真正的 VAD，只靠音量门限；持续噪声（风扇/空调）可能被算成"陌生声音"
- 认人/认声音需要白名单；没有名单时只数数量、不猜是谁
- 4K 约 20 GB/小时，长时值守建议 240p（约 0.18 GB/小时）
- 系统深度休眠仍可能杀进程（已用前台服务 + 常驻通知降低概率）
- 蜂群 v0/v2.8：PC 侧不会自动纠正 MU 的 IP/端口变化；`/ops` 支持只读 `events.list`/`events.thumb`/`events.file`（L0–L3 与手机麦克风留待后续）；蓝牙/跨网段/互联网穿透未做；旧 `mu-announce` 仍只发 255.255.255.255（手机热点形态可能到不了 LAN）；能力表合并与中继掉线规则见上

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

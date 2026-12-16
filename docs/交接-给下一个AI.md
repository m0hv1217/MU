# 项目交接文档 · 目-MU（视觉事件记录）

> 给接手这个项目的 AI / 开发者看。目标是让你在 30 分钟内能独立改代码、打包、上机验证。
> 最后更新：2026-12-11 15:50

## 一、这是什么

**目-MU**（MU = 目 mù）是一个 Android 应用：把手机当成"眼睛 + 耳朵 + 一点脑子"。

- **采集**：相机 + 麦克风；支持「只看 / 视听 / 只听」三种采集模式
- **本地计算**：YOLO 数人、SCRFD 数脸 + ArcFace 认人、CAM++ 声纹认声音、内置帧差活动判断、**小型在线学习识别（第二级）**
- **记录**：每条录像/录音带识别结论（人数/人脸/是否认识/谁的声音），录像库能按天分组、按"录到人""仅声音"筛选
- **对外**：手机内置 HTTP 服务（只读），电脑/另一台手机/assistant 可以读能力、读结果、看画面、下载文件
- **定位**：它是 assistant（家庭助手）的"眼睛耳朵"，但**不依赖 assistant**，单独也能跑

工程目录：`<工程目录>/`
装机包：`&lt;装机包目录&gt;\`（APK + 模型 + 电脑侧工具 + 说明书 + 协议文档）
手机：Samsung &lt;测试机&gt; / Android 14 / arm64-v8a / `&lt;你的设备序列号&gt;`
网络：手机 `192.168.x.x:8899`，电脑 `192.168.x.x`

## 二、怎么构建、怎么上机

```powershell
$env:JAVA_HOME="<JDK 17+ 目录，例如 Android Studio 自带的 jbr>"      # 必须，否则 Gradle / apksigner 都不干活
cd "<工程目录>"
.\gradlew.bat :app:assembleDebug --console=plain
# 产物：app\build\outputs\apk\debug\app-*.apk（ABI splits 五个包）
adb -s &lt;你的设备序列号&gt; install -r app\build\outputs\apk\debug\app-arm64-v8a-debug.apk
adb -s &lt;你的设备序列号&gt; shell am force-stop com.mumu.collector
adb -s &lt;你的设备序列号&gt; shell am start -n com.mumu.collector/com.example.visualrecorder.MainActivity
```

- 包名 `com.mumu.collector`，主 Activity `com.example.visualrecorder.MainActivity`
- **给用户交付时不要代装**（用户自己装）；模型文件可以帮装（推进 `files/models`）
- 打包完记得把五个包拷到 `&lt;装机包目录&gt;\` 并 `apksigner verify`

## 三、目录结构与关键文件

```
app/src/main/java/com/example/visualrecorder/
├─ MainActivity.kt            总装：权限、各个 launcher（选模型/文件夹）、AppRoot 回调装配
├─ MuApplication.kt           进程级 LifecycleOwner（熄屏续跑）+ 启动时接入分析器
├─ event/EventController.kt   ★ 核心（约 2000 行）：采样循环、录制、监控分段、AI 分发、保存入库、发件箱
├─ event/MonitorState.kt      连续录制的进程级状态（防"孤儿监控"）
├─ camera/CameraController.kt CameraX 绑定、录像、预录（preroll）、实时画面快照
├─ camera/CameraResolutionCatalog.kt  分辨率档位（4K/1080p/720p/480p）+ 原生尺寸→录制档映射
├─ camera/LiveSnapshotSource.kt       实时画面（ImageAnalysis → JPEG）
├─ ai/AiTask.kt               FrameAnalyzer 接口 + AiRegistry（分析器注册表）
├─ ai/MotionAnalyzer.kt       帧差活动判断（32×32 灰度）
├─ ai/SnnMotionAnalyzer.kt    ★ 第二级：小型在线学习（膜电位 + 竞争学习）
├─ ai/YoloOnnxAnalyzer.kt     YOLOv8n → 「人 N 个」
├─ ai/FaceOnnxAnalyzer.kt     SCRFD → 「脸 N 张」+ 可选认人
├─ ai/FaceRecognizer.kt       ArcFace 512 维 + 白名单余弦（阈值 0.5）
├─ ai/VoicePrint.kt           CAM++ 192 维 + 白名单余弦（阈值 0.65）
├─ ai/KaldiFbank.kt           kaldi 风格 80 维 fbank + 峰值响度
├─ ai/ModelStore.kt           模型导入/列举（files/models）
├─ ai/AiOutbox.kt             识别结果发件箱（seq 递增、落盘 200 条）
├─ ai/ResultPusher.kt         主动推给电脑（尽力而为，失败不阻塞）
├─ audio/AudioOnlyRecorder.kt 「只听」录音（AAC / m4a）
├─ audio/PcmDecoder.kt        m4a/wav/mp3 → 16k 单声道 PCM
├─ data/EventStore.kt         EventRecord + events.json（索引）
├─ data/ActivityMarker.kt     活动标记（内存环形 + activity.json）
├─ device/DeviceCapabilities.kt 设备能力扫描（摄像头/传感器/麦克风/ABI）
├─ share/ShareServer.kt       ★ 内置 HTTP 服务 + 页面（约 2000 行，路由都在这）
├─ share/ShareClient.kt       去别的设备拉事件
├─ settings/AppSettings.kt    DataStore 设置（含 compareMethod / pushUrl / aiEnabled）
├─ settings/CompareMethod.kt  画面比较方式：PIXEL / SNN / BOTH
├─ ui/HomeScreen.kt           首页（分组卡片）
├─ ui/EventListScreen.kt      录像库（筛选/按天分组/折叠/时间轴）
├─ ui/AiScreen.kt             ★ 分析中心：总开关 / 分析器清单 / 白名单人数 / 模型文件（含删除）/ 画面比较 / 结果给谁看 / 声音分析
├─ ui/SettingsScreen.kt       设置（采集模式/分辨率/模型/推送到电脑/设备能力）
└─ ui/MainScreen.kt           AppRoot + 底部导航
```

## 四、数据落在哪（重要）

| 内容 | 位置 |
|---|---|
| 录像/录音文件 | `Movies/目-MU/`（视频）、`Recordings/目-MU/`（音频，MediaStore 不允许音频进 Movies） |
| 记录索引 | 应用私有 `files/events.json` |
| 活动标记 | `files/activity.json` |
| 识别结果发件箱 | `files/ai_outbox.jsonl` |
| 在线学习原型 | `files/snn_prototypes.json` |
| 模型 | `files/models/*.onnx` |
| 人脸/声纹白名单 | `files/face_whitelist.json`、`files/voice_whitelist.json` |
| 活动标记缓存 | `cacheDir/audio_only/`（临时）、`cacheDir/preroll/`（预录段） |

用 `adb shell run-as com.mumu.collector cat files/events.json` 可直接看索引。

## 五、对外接口（手机内置 HTTP，端口 8899）

鉴权：`?token=<32位>`（配对后拿到）或 `?code=<6位配对码>`（每次开共享随机）。

| 路径 | 用途 |
|---|---|
| `GET /api/v1/hello` | 自我介绍：`caps.camera.resolutions`、`caps.camera.canStream`、`caps.stream`、`caps.ai`（能力/模型/白名单人数/provides）、`caps.storage` |
| `GET /api/v1/pair`（POST） | 用配对码换 token |
| `GET /api/v1/ai` | 当前这一刻的识别结论（人数/脸数/名字/声纹/采集模式/时间） |
| `GET /api/v1/ai/recent?since=N` | **增量**取每条录制/录音的识别结论（`latest` 作为下次 since） |
| `GET /api/v1/events` | 事件列表（含 aiLabel/personCount/faceCount/faceName/speakerName） |
| `GET /api/v1/file?name=` | 下载文件（支持 Range 断点续传） |
| `GET /api/v1/thumb?name=` | 视频首帧缩略图（缓存 `cacheDir/thumbs`） |
| `GET /api/v1/live.jpg` / `live.mjpg` | 实时画面单帧 / MJPEG 流（约 5 帧/秒、640×480、~230 kbps） |
| `GET /` | 共享页面（内嵌 HTML，右侧有"模型推理结果"面板，每 2 秒刷新） |

协议细节见 `docs/协议-目MU给assistant-v1.md`（装机包有副本）。

## 六、关键设计决策（为什么这么做）

1. **白名单留在电脑**：电脑生成 `face_whitelist.json` / `voice_whitelist.json`，手机只做比对、零联网；"谁进白名单"的权力留在电脑。
2. **识别结果用"发件箱 + 游标拉取"**：电脑可能没开机，主动推要处理重试；拉取幂等、断线不丢（本地留 200 条）。`ResultPusher` 是"锦上添花"的主动推，失败静默、不阻塞录制。
3. **声纹前加音量门限（−42 dBFS 峰值窗）**：录像常是大段安静+几秒说话，整段平均会被静音拉低；取"最响的 50ms 窗"更稳。
4. **阈值来源**：人脸 0.5（同人 1.000 / 异人 0.074）；声纹 0.65（同人 0.948 / 异人 0.333）；但**经空气+麦克风后会掉分**（0.973 → 0.787），所以阈值留了余量。
5. **监控期间只录不压、停止后统一压一次**：后台同时跑两个硬件编码器会失败（实测个别段压缩失败）。
6. **在线学习（第二级）用"符号化脉冲 + 竞争学习"**：参考 `see_snn_v2.py` / `SNNPED128_v2` 的膜电位+STDP 思路，但简化成单步膜电位 + Hebbian 巩固；**画面无纹理（太暗/白墙）时不学**，避免把噪声学成"记忆"。

## 七、已知限制（别以为是 bug）

- 实时画面是 **MJPEG 快照流（约 5 帧/秒）**，不是 30fps 视频；暗光下画面偏黑（摄像头限制）
- 连续录制切段有 **100–300ms 空隙**（CameraX 限制），合并后接缝会跳一下
- 4K 约 **20 GB/小时**，长时值守请用 240p（约 0.18 GB/小时）
- 在线学习需要**有纹理的画面**才学得动；纯黑/白墙会输出「无纹理 · 不学」
- 系统深度休眠仍可能杀进程（有前台服务 + 通知降低概率）
- 声音还没有实时共享（只有录音文件与声纹结论）

## 八、踩过的坑（省你时间）

| 坑 | 症状 | 解法 |
|---|---|---|
| PowerShell 整段 `Replace` 静默失败 | 编译通过但改动没生效 | 文件是 CRLF、模板是 LF；改用 `edit` 工具，改完 `Select-String` 确认新代码在文件里 |
| `MediaFormat` 的键都是可选的 | WAV 解码报"失败"，看不出原因 | 读 `KEY_MAX_INPUT_SIZE` 等一律 `runCatching` + 默认值，日志带异常对象 |
| Python 读 PowerShell 写的文件 | URL 非法、报"连不上" | 配置一律 `encoding="utf-8-sig"`；兜底日志要打印异常类型 |
| `ps1` 含中文乱码 | 一堆 `Unexpected token` | `.ps1` 存 **UTF-8 带 BOM**；`.cmd` 里 `chcp 65001` |
| Compose 加控件报一堆 `Unresolved` | 21 个错误 | 先补 import、先加 UiState 字段、再把回调一路透传（漏一层就点了没反应且不报错） |
| 少一个 `}` | 85 个 `Cannot infer type` | 找 `Modifier 'private' is not applicable to 'local function'` 这条线索，去数括号 |
| `apksigner` 返回 1 | 好包被判"签名✗" | 先设 `JAVA_HOME` |
| `adb exec-out screencap` 重定向 | PNG 损坏 | `screencap -p /sdcard/x.png` → `pull` → `rm` |
| uiautomator 点 Compose Switch | 点到了相邻卡片 | 用同卡片里唯一长文本的 y 当锚点，点完读回文字 + 看行为日志双确认 |
| 音频入库 | `Movies not allowed for audio` | 音频用 `Recordings/目-MU/` |
| 时间窗统计 | 永远 0 次 | 窗口起点用"开始时刻"，不是"入库时刻" |

## 九、怎么验证（这套方法很有效，建议沿用）

1. **设备端跑通**：看日志（会话就绪、每帧耗时、结论被消费）
2. **电脑端复刻**：用同一张图/同一段音频在 Python 里跑同一套解析，证明"数学是对的"
3. **阈值/分布**：拿真实信道的分数分布定阈值（不要只用理想文件）
4. **构造数据验证 UI**：`adb push` 一份手写 `events.json` 进 `files/`，重启看列表/筛选/分组
5. **截图对比**：滚动/交互前后 `screencap` + SHA256 不同 = 界面真的变了

常用命令：

```powershell
adb -s &lt;你的设备序列号&gt; shell uiautomator dump /sdcard/u.xml; adb -s &lt;你的设备序列号&gt; shell cat /sdcard/u.xml
adb -s &lt;你的设备序列号&gt; shell run-as com.mumu.collector cat files/events.json
adb -s &lt;你的设备序列号&gt; logcat -d | Select-String "AI 分析|声纹|人脸|SnnMotion"
```

## 十、电脑侧工具（都在装机包）

| 文件 | 用途 |
|---|---|
| `查看手机.cmd` | 双击看手机状态（优先 Python 版，没有 Python 才用 ps1） |
| `工具-查看手机.py` | 同上；`--ai 配对码` 顺便看推理结果 |
| `工具-监听识别结果.py` | 增量拉结果、存 `识别结果.jsonl`（游标在 `游标.txt`） |
| `工具-接收识别结果.py` | 电脑端接收手机主动推送（监听 8930） |
| `工具-看画面.py` | `--once` 取一帧；不带参数连续收帧并统计帧率 |
| `工具-生成人脸白名单.py` / `工具-生成声纹白名单.py` | 照片/语音样本 → 白名单 JSON |

## 十一、接下来可以做什么（按价值排序）

1. **声音实时共享**（现在只有录音文件与声纹结论）
2. **低延迟 30fps 视频推流**（要重编码，工作量大；MJPEG 对 CV 够用）
3. **多机自动发现**（mDNS/UDP 广播，现在要手填 IP）
4. **在线学习在真实场景标定**：让用户对着有纹理的场景跑一轮，看"熟悉 N%"的分布，再定阈值
5. 让 assistant 真正读 `/api/v1/ai/recent`（协议已写好，assistant 侧还没接）

## 十二、v2.0 之后的增量（2026-12-11 傍晚）

- **分析中心**（`ui/AiScreen.kt`，路由 `AppScreen.AI`）：分析器清单 / 白名单人数 / 模型文件（可删）/ 导入 / 画面比较 / 结果给谁看 / 声音分析。**任何新能力都要在这里或首页有可点入口**（上一版把「画面分析」做成灰卡片被用户批评过）。
- **画面比较方式**（`settings/CompareMethod.kt`）：`PIXEL`（默认，像素差）/ `SNN`（在线学习）/ `BOTH`（两者都判）；阈值与方法都在分析中心，设置页只读并跳转。
- **降级链**：`EventController.snnNoveltyVerdict()` 读 `aiSummary` 的「熟悉/新画面/无纹理」；拿不到结论时打日志并退回像素差，保证"选错方法也不会永不录像"。
- **设计文档**：`docs/设计-相似度与声音分析.md`（要不要算 / 用什么算 / 算出来给谁 / 出错怎么办，画面与声音各一套）。
- **首页四组**：录制 / 看记录 / 智能 / 设置。
- **待验**：SNN、BOTH 的正向触发需要在明亮有结构的场景跑；声纹认人需要用户开口说话后登记。
## 十三、白名单双向通道（2026-12-11 收尾）

- **手机 → assistant**：分析中心「白名单」→「导出（assistant 兼容）」生成 `mu-whitelist-v1` JSON；电脑侧 `python 工具-导入白名单到assistant.py <json>` 会把**声纹**写进 `Assistant\data\asr_data\persistent\speaker\speakers.db` + `embeddings/spk_XXXX.npy`（`--dry-run` 可先预览），**人脸**先另存 `faces_from_mu.json`（assistant 的人脸库格式不同，要它自己接）。
- **assistant → 手机**：`python 工具-从assistant同步声纹.py` 读同一个库，转成手机 `voice_whitelist.json`（注：assistant 库当前为空，需先有人登记）。
- 实测：合成一条 192 维声纹 → 导入后 `rows=[(1,'合成甲','spk_0001.npy',1)]`、`npy=['spk_0001.npy']`；验证完已把测试行与文件删干净，assistant 恢复为空库。
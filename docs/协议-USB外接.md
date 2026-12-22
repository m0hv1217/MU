# 协议：USB 外接（手机当电脑麦克风 / 摄像头 / 扬声器）v1

> 适用版本：MU 2.12（versionCode 14）。本协议只覆盖「第一层」：手机通过 USB 线连电脑，电脑上的「家庭助手」经 adb forward 使用手机的麦克风、摄像头与扬声器。不做系统级虚拟麦克风/摄像头（微信 / Zoom / 浏览器暂不可选）。

## 1. 安全边界

- **只绑回环**：手机端 `AttachServer` 用 `ServerSocket` 绑定 `127.0.0.1:8935`，不监听 Wi-Fi / 局域网 / 热点地址；从电脑访问手机 Wi-Fi IP 的 8935 不通。
- **只走 USB**：电脑侧通过 `adb -s <serial> forward tcp:<local> tcp:8935` 把手机回环端口转到 PC 回环，再由 Assistant 的 `127.0.0.1:<local>` 访问。
- **默认只读，唯一写入型端点**：麦克风 / 摄像头端点全部是 `GET`，没有文件访问与配置修改；唯一写入型端点是 `POST /attach/speaker`——把请求体 PCM 直接播到本机喇叭，不落盘、不写手机数据、不改配置。方法不对返回 `405`（带对应 `Allow`），未知路径返回 `404`。
- **默认关、不落盘**：USB 外接状态只在进程内（`MuApplication.usbAttachActive`），不写 DataStore；App 重启后不会自动开。
- **前台可见、可停止**：开启后 `AttachService` 以 `microphone|camera` 前台服务运行（通知 ID `9202`），通知标题「USB 外接中：麦克风 / 摄像头」，带「停止外接」按钮（`PendingIntent.getService` → `ACTION_STOP`）。点按钮 / 关闭设置页开关 / 收 `--es attach off` / Activity 销毁都会停服务、停监听并释放 8935。
- **权限**：`RECORD_AUDIO` 缺失时不置 active，中文提示「未授予麦克风权限」并发起系统权限请求；`CAMERA` 缺失或相机被录制/值守占用时，外接仍可开（麦克风可用），`hello` 中 `camera.available=false` 并带中文 `error`。

## 2. 唤起与开关

```bash
# 开（幂等；Activity 为 singleTop，冷启动/热启动都生效）
adb shell am start -n com.mumu.collector/com.example.visualrecorder.MainActivity --es attach on

# 关（幂等）
adb shell am start -n com.mumu.collector/com.example.visualrecorder.MainActivity --es attach off
```

设置页路径：「设置 → USB 外接（给电脑当麦克风/摄像头）」（位于「屏幕常亮」卡之后、「电量守护」卡之前）。

## 3. 端口

- 手机端监听：`127.0.0.1:8935`（TCP，HTTP/1.1，最简请求解析，所有响应 `Connection: close`）。
- 电脑侧转发示例：

```bash
adb -s R5CT60T1HLK forward tcp:8995 tcp:8935
# 之后访问 http://127.0.0.1:8995/attach/hello
# 收尾：adb forward --remove tcp:8995（不要 --remove-all）
```

- 反向探测通道（手机 `127.0.0.1:9100` → 电脑助手 WebUI）：
  `adb -s <serial> reverse tcp:9100 tcp:<助手WebUI端口>`
## 4. 端点

### 4.1 `GET /attach/hello`

返回设备与外接能力。`hello` 会真的试一次 `LiveAudioSource.ensureRunning()`（成功 → `mic.available=true`，采集交给 30 秒空闲看门狗；失败 → `false` + `mic.error`），并按需尝试绑定外接相机（成功 → `camera.available=true`；失败给出中文原因）。

响应：`200 OK`，`Content-Type: application/json; charset=utf-8`，`Cache-Control: no-store`，`Connection: close`。

```json
{
  "ok": true,
  "app": "2.12",
  "model": "SM-S908U",
  "name": "SM-S908U",
  "androidSdk": 34,
  "mic": {
    "available": true,
    "sampleRate": 16000,
    "channels": 1,
    "bits": 16,
    "error": ""
  },
  "camera": {
    "available": true,
    "cameraId": "0",
    "label": "后置主摄（≈23mm）",
    "width": 640,
    "height": 480,
    "error": ""
  },
  "speaker": {
    "available": true,
    "sampleRate": 48000,
    "channels": 1,
    "bits": 16
  }
}
```

字段说明：

| 字段 | 类型 | 说明 |
|---|---|---|
| `ok` | bool | 固定 `true`（端点可用） |
| `app` | string | MU `versionName`，v2.12 为 `"2.12"` |
| `model` / `name` | string | `Build.MODEL` |
| `androidSdk` | int | `Build.VERSION.SDK_INT` |
| `mic.available` | bool | 本次 `ensureRunning()` 是否成功 |
| `mic.sampleRate/channels/bits` | int | 固定 `16000 / 1 / 16` |
| `mic.error` | string | 失败原因（如「未授予麦克风权限」「麦克风被占用（可能正在录音）」），成功为空串 |
| `camera.available` | bool | 相机权限具备且 `ensureAttachCamera()` 成功 |
| `camera.cameraId` | string | MU 当前选中摄像头 id（空选择时为默认后置的 id） |
| `camera.label` | string | 摄像头可读名称（`CameraCatalog` 规则） |
| `camera.width/height` | int | 最近一帧 JPEG 的 SOF 实测宽高；还没出帧时为 `0` |
| `camera.error` | string | 失败原因（如「未授予相机权限」「手机正在录制/值守，相机被占用」「手机界面已关闭」），成功为空串 |
| `speaker.available` | bool | 固定 `true`（支持 `POST /attach/speaker`） |
| `speaker.sampleRate/channels/bits` | int | 固定 `48000 / 1 / 16`（s16le mono） |

### 4.2 `GET /attach/mic.pcm`

连续输出 16 kHz / 单声道 / 16-bit 小端 PCM（s16le），无 `Content-Length`，客户端读到断开为止。

响应头：

```
HTTP/1.1 200 OK
Content-Type: application/octet-stream
X-Audio-Format: pcm-s16le-16000-mono
Cache-Control: no-store
X-Content-Type-Options: nosniff
Connection: close
```

行为：

- 每个连接是一个独立订阅（fan-out），和共享页 `/api/v1/live.pcm`、`/api/v1/live.wav` 互不抢数据；
- 每轮循环 `touch()` 刷新空闲看门狗；`!isRunning()` 时尝试 `ensureRunning()`；
- 客户端断开即结束并注销自己的订阅；无客户端时只停自己的订阅；仅当共享服务没在运行且没有任何其它订阅者时才真正 `LiveAudioSource.stop()`；
- 启动失败返回 `503` JSON：`{"error":"<中文原因>"}`。

### 4.3 `GET /attach/camera.jpg`

每次请求先调用 `EventController.ensureAttachCamera()`（幂等、复用唯一 `LiveSnapshotSource`），等待最新一帧后返回 JPEG。

- 成功：`200 OK`，`Content-Type: image/jpeg`，`Content-Length: <n>`，`Cache-Control: no-store`，`Connection: close`；JPEG 以 `FF D8` 开头。
- 失败：`503` JSON，`{"error":"..."}`，常见文案：
  - 「手机正在录制/值守，相机被占用」
  - 「手机界面已关闭」
  - 「未授予相机权限」
  - 「无画面」
  - 「USB 外接已关闭」

### 4.4 `GET /attach/camera.mjpg`

连续 MJPEG 流。先 `ensureAttachCamera()` 并等到首帧，再发送：

```
HTTP/1.1 200 OK
Content-Type: multipart/x-mixed-replace; boundary=frameboundary
Cache-Control: no-store, no-cache, must-revalidate
Pragma: no-cache
X-Content-Type-Options: nosniff
Connection: close
```

每帧格式：

```
--frameboundary\r\n
Content-Type: image/jpeg\r\n
Content-Length: <n>\r\n\r\n
<jpeg bytes>\r\n
```

- 帧间隔约 120 ms（100–150 ms 范围内）；
- 若相机中途被停掉（如用户停止直播/值守），每秒最多重试一次 `ensureAttachCamera()` 自动恢复；
- 客户端断开 / 关闭外接立刻结束。

## 5. 错误码

| 状态码 | 场景 |
|---|---|
| `200` | 成功 |
| `400` | 请求行格式错误；或请求带 `Transfer-Encoding: chunked`（JSON `{"error":"不支持分块请求体"}`） |
| `404` | 未知路径（JSON `{"error":"未知路径"}`） |
| `405` | 方法不对（GET 端点带 `Allow: GET`；`/attach/speaker` 带 `Allow: POST`） |
| `409` | 已有扬声器流在播（JSON `{"error":"扬声器占用中"}`） |
| `414` | 请求地址过长 |
| `431` | 请求头过大 |
| `503` | 外接已关闭 / 麦克风或相机不可用 / 无画面 / 手机无法创建播放器（JSON 中文 `error`） |

## 6. 限制（第一层）

- 手机麦克风 / 摄像头 / 扬声器目前只在「家庭助手」内可用；微信 / Zoom / 浏览器里还选不到（需要下一块安装虚拟声卡 / OBS 虚拟摄像头）。
- 只允许一台电脑接入（由 Assistant 侧保证）；手机端 `AttachServer` 本身不限制并发连接数，但每个 PCM/MJPEG/扬声器连接占用一个线程，扬声器同一时间只允许一路（第二路 `409`）。
- 不支持远程切镜头：切镜头要在手机「设置 → 摄像头」里操作；切换成功后外接画面跟着变，`hello.cameraId/label` 也会更新。
- 录音（带声音录像）或值守录制期间相机被占用，`camera.jpg/mjpg` 会返回 503 中文错误；麦克风可能也受 `AudioOnlyRecorder` 等本机录音影响，`hello.mic.available=false` 并给出原因。
- 手机扬声器：播放大小由手机媒体音量决定，媒体音量为 0 时无声；不申请 AudioFocus，来电或系统其它音频可能使其静音/暂停；只播放发送端送来的 PCM 混音流，不按软件抓取、不写音频文件；只输出到手机当前默认播放设备；手机麦克风与手机扬声器同时开启会自激回声，语音对话时请二选一或改用电脑麦克风/扬声器。
- 手机扬声器按连接 EOF 收尾，并沿用 `AttachServer` 的 10 秒读超时（发送端停顿超过 10 秒会结束本路并释放播放器，需重连）；请求体不可使用 `Transfer-Encoding: chunked`，不需要 `Content-Length`。
- 锁屏 / 未解锁时 Android 14 可能拒绝启动 `microphone|camera` 前台服务；此时返回中文错误（不会留下无 FGS 的服务），需解锁后重试。

## 7. 推流测试 & 反向探测（9100 /api/streamtest/ping）

MU 2.11 新增「推流测试」页（首页「数据与连接」→「推流测试」）。USB 连接测试通过手机回环 `127.0.0.1:9100` 访问电脑端助手；该通道由电脑端建立：

```bash
adb -s <serial> reverse tcp:9100 tcp:<助手WebUI端口>
```

与 8935 的 `adb forward tcp:<local> tcp:8935` 方向相反：`forward` 让电脑访问手机，`reverse` 让手机访问电脑。

### 7.1 反向探测端点

- 请求：`GET http://127.0.0.1:9100/api/streamtest/ping`（经 adb reverse 到电脑助手 WebUI）。
- 成功响应：`200 OK`，JSON：

```json
{"ok":true,"app":"assistant","name":"Windows 家庭助手","version":"2026.12.20","platform":"windows"}
```

- MU 仅在 `HTTP 200 && app=="assistant"` 时判定识别到电脑端助手；`name` / `version` / `platform` 任一缺失时降级显示已有字段，不因可选字段缺失判失败。
- 助手端探测路由只允许回环请求；跨源 Origin 或非回环访问返回 403。
- 助手断开外接连接（`disconnect`）时不删除 `tcp:9100`；只在助手退出清理本进程建立过的 reverse 记录，避免把正在探测的通道误删。

### 7.2 MU 端 USB 测试摘要顺序（固定 5 行 + 结论）

1. `设备连接：已检测到 USB 连接（USB 供电）` / `设备连接：未检测到 USB 连接`（sticky `ACTION_BATTERY_CHANGED` 的 `EXTRA_PLUGGED == BATTERY_PLUGGED_USB`；部分充电器也可能上报 USB）
2. `连接对象：<助手名>（<platform>，助手 v<version>）` / `连接对象：未识别到电脑端助手（可能接的是充电器，或电脑上助手没开/未接入）`
3. `连接状态：USB 外接服务 8935 已开启/未开启；探测通道 127.0.0.1:9100 通/不通（X ms）`（8935 读 `MuApplication.usbAttachActive` 与 `attachServer.isRunning`）
4. `支持的软件：Windows 家庭助手（vX）` / `支持的软件：未检测到支持的软件`
5. `结论：USB 推流：可用` / `结论：USB 推流：不可用（原因：…）`

### 7.3 文件与日志

- 测试文件根目录：`Android/data/com.mumu.collector/files/streamtest/`（`getExternalFilesDir("streamtest")`），前缀 `streamtest_`：
  - 拍照：`streamtest_photo_<yyyyMMdd_HHmmss>.jpg`
  - 录像：`streamtest_video_<yyyyMMdd_HHmmss>.mp4`
  - 录音：`streamtest_audio_<yyyyMMdd_HHmmss>.wav`（16 kHz / 单声道 / 16-bit PCM）
- 详细日志：`.../streamtest/logs/streamtest_log_<yyyyMMdd_HHmmss>.txt`（同秒重名加 `_2`，不覆盖），内容比终端摘要多记录原始结果、设备、端口、地址、耗时 ms、错误、`app=2.11`、机型、Android 版本和本页选择 cameraId 等。
- 视频/音频播放与日志分享使用 `FileProvider`（`content://com.mumu.collector.fileprovider/...`）+ `FLAG_GRANT_READ_URI_PERMISSION`，不使用 `file://`。

## 8. 手机扬声器（`POST /attach/speaker`）

MU 2.12 新增「手机当电脑扬声器」：复用 USB 外接（`127.0.0.1:8935`），随 USB 外接一起启停，不新增开关与通知。电脑端把声音混成 48 kHz / 单声道 / 16-bit LE PCM，经 `adb forward` 推到手机端，由手机 `AudioTrack` 直接播放；不落盘、不写手机数据、不改配置。

### 8.1 请求

```http
POST /attach/speaker HTTP/1.1
Host: 127.0.0.1
Connection: close
X-Audio-Format: pcm-s16le-48000-mono

<裸 PCM 字节流：s16le，48000 Hz，单声道，16-bit，直到 EOF>
```

- 唯一写入型端点；`GET /attach/speaker` 返回 `405` + `Allow: POST`，JSON `{"error":"只支持 POST"}`。
- 请求体是裸 PCM 流，**不需要 `Content-Length`**（可为空），不接受 `Transfer-Encoding: chunked`；带分块传输头直接返回 `400` JSON `{"error":"不支持分块请求体"}`。
- 按 2 字节一帧处理：服务端保留 1 字节 carry，保证每次写入 `AudioTrack` 的都是偶数长度；请求体以 EOF（发送端 `shutdown(SHUT_WR)` / 关闭连接）结束。
- 空 body / 立即 EOF：已发 `200 OK` 后正常收尾，停止并释放播放器，日志 `bytes=0`，不是错误。

### 8.2 响应与播放

- 建 `AudioTrack` **成功后才写** `200 OK`，响应头立即 flush，**不带 `Content-Length`**，无响应体：

```http
HTTP/1.1 200 OK
Content-Type: text/plain; charset=utf-8
Cache-Control: no-store
Connection: close
```

- `AudioTrack` 参数：`AudioAttributes.USAGE_MEDIA` + `CONTENT_TYPE_MUSIC`；`AudioFormat(48000, CHANNEL_OUT_MONO, ENCODING_PCM_16BIT)`；`MODE_STREAM`；缓冲区 `max(minBufferSize * 2, 48000 * 2 / 5)` 字节（≥200 ms）；不设低延迟模式，不申请 AudioFocus。
- 收到一段就调用 `AudioTrack.write(buf, 0, n)` 边收边播；返回负值记录日志并结束本路。
- 同一时间只允许一路：已有流在播时，第二路 `POST /attach/speaker` 立即返回 `409` JSON `{"error":"扬声器占用中"}`。
- 建轨失败返回 `503` JSON `{"error":"手机无法创建播放器"}` 并复位占用标记；`/attach/speaker` 未开启外接时返回 `503` JSON `{"error":"USB 外接已关闭"}`。
- 结束 / 断流 / 异常 / 服务停止时统一执行 `pause() → flush() → stop() → release()`，并复位占用标记。

### 8.3 停止链与超时

- 客户端关闭连接（EOF）或 10 秒没有新字节（沿用 `soTimeout = 10s`）→ 本路结束并释放 `AudioTrack`；发送端遇到超时应重连。
- `--es attach off`、通知栏「停止外接」、Activity 销毁 → 既有链路调用 `AttachServer.stop()`；`stop()` 复位 `speakerActive` 并关闭全部活动 socket（含扬声器长连接），阻塞在读取 body 的线程随之退出，在 `finally` 里释放 `AudioTrack`。
- 不申请 AudioFocus：手机来电或系统其它音频可能使本路静音/暂停；挂断后若无声，关闭再打开外接即可恢复。

### 8.4 日志与验收标记

`logcat` tag `AttachServer` 会输出：

- `speaker start 48000/1/16 buffer=<n>`：开始播放；
- `speaker end bytes=<n> reason=<eof|write_error|service_stopped|...>`：结束并已释放（`bytes` 为写入 `AudioTrack` 的字节数）；
- `speaker busy`：已有扬声器流时返回 409。

可用 `adb -s <serial> logcat -d -t 300 -s AttachServer` 核对开始/结束成对；辅以 `dumpsys media.audio_flinger` 观察 48000 / 单声道 / 16-bit 活跃 track。

### 8.5 限制

- 手机媒体音量决定外放大小；媒体音量为 0 时无声；只输出到手机当前默认播放设备；不抓取单个软件声音，也不写音频文件。
- 手机麦克风与手机扬声器同时开启（如同时使用 USB 麦克风与扬声器做语音对话）会自激回声；建议二选一或改用电脑麦克风/扬声器。
- 本协议不包含电脑端实现；助手端按 `X-Audio-Format: pcm-s16le-48000-mono` 发送，并使用无 `Content-Length`、无 `Transfer-Encoding` 的裸 socket 流。

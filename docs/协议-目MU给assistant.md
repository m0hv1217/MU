# 协议：目-MU → 家庭助手（assistant）· 只读识别结果

版本：v1（2026-12-11，2026-12-16 增补 v2.2：faceScore、/status、token 持久语义）
目的：**assistant 开着的时候，可以直接读目-MU 手机算出来的识别结果，省掉一份 CV 计算。**
约束：只读、局域网、手机侧开关说了算（关掉共享立刻失效）；**不改 assistant 现有任何代码**，它只要"多读一个来源"。

## 一、手机上要做什么

1. 打开 App →「互联」→ 打开共享开关
2. 页面显示 `http://<手机IP>:端口`（默认 8899，被占用时自动往后找空闲端口）和一个 **6 位配对码**（每次开共享随机生成；v2.2 起共享常驻，切页/回桌面/锁屏都不会断）
3. 手机开着「守候」或「连续录制/只听」，识别结果才会持续产生

## 二、assistant 要读的三个接口

都在同一个端口上。鉴权二选一：`?code=配对码`（简单）或先换 `token`（更规范）。

| 接口 | 用途 | 返回要点 |
|---|---|---|
| `GET /api/v1/hello` | 这台手机现在能提供什么 | `caps.ai.provides`：`video/audio/personCount/faceCount/faceName/speakerPrint/speakerName`；`models`、`whitelist`、`events` |
| `GET /api/v1/ai?code=` | **当前这一刻**的结论（适合实时叠加显示） | `summary`、`personCount`、`faceCount`、`faceName`、`faceScore`、`speakerName`、`captureMode`、`aiEnabled`、`updatedAt`；`faceScore` 键一定存在（无人脸/未匹配为 `null`，认出人时为 0~1 数字） |
| `GET /api/v1/ai/recent?code=&since=N` | **增量**取走每条录制/录音的识别结论 | `latest`（新游标）、`count`、`items[]`（见下） |

### token 持久语义（v2.2）

- 用配对码 `POST /api/v1/pair` 换到的 token 会持久化在手机 `files/share_paired.json`，**关闭共享再开启、或杀进程重启 App 后旧 token 仍然有效**（`GET /api/v1/ai?token=<旧token>` 仍返回 200）。
- 在 App 点「清空配对」后，所有旧 token 立即作废（返回 401/403）。
- 配对码仍**每次开启共享随机生成**；只有 token 会跨重启保留。
- 安全提示：共享常驻期间配对码长期有效，用完建议关掉共享开关。

### 手机主动上报共享状态：POST /status（v2.2）

设置里填了 `push_url`（例如 `http://192.168.x.x:8930`）后，手机会向 `<push_url>/status` POST JSON：

```json
{"t":"mu-status","share":true,"port":8899,"code":"123456","id":"节点id","name":"节点名","ts":1734300000000}
```

关闭共享时发送：

```json
{"t":"mu-status","share":false,"ts":1734300005000}
```

- 共享开启期间每 30 秒重发一次 `share:true`。
- 该上报走独立线程，不阻塞识别结果推送 `/ai`。
- 识别结果 POST `/ai` 失败会自动重试（最多 3 次，间隔 1s、2s）。

`items[]` 每条字段：

| 字段 | 含义 |
|---|---|
| `seq` | 递增序号，下次把 `since` 设成返回的 `latest` 就不会重复 |
| `time` | 毫秒时间戳 |
| `kind` | `video` / `audio` |
| `fileName` | 文件名（可选，便于和文件下载对账） |
| `durationMs` | 时长 |
| `aiLabel` | 画面分析原文，例如「画面静止 0%；人 2 个 85%；脸 1 张 0.62 · 认识：张三（0.62）」 |
| `personCount` | 人数（没有检测能力时为 `null`） |
| `faceCount` | 人脸数（同上） |
| `faceName` | 认出来的人名；`"陌生人"`=有脸但不在白名单；缺省=没结论（认人开关关闭时不写） |
| `faceScore` | 人脸识别相似度（0~1 数字）；只匹配成功时出现/有值，无人脸或未匹配时为 `null`/缺省 |
| `speakerName` | 声纹认出来的人名；`"陌生人"`=有声音但不在白名单；缺省=没算/太安静 |

## 三、推荐的读法（伪代码）

```python
since = 0
while True:
    data = get(f"http://{phone}:8899/api/v1/ai/recent?code={code}&since={since}")
    for item in data["items"]:
        assistant.cv.ingest_external(item)   # 把手机的结果当"外部 CV 结果"用
    since = data["latest"]
    sleep(2)
```

要点：
- **只在 `hello.caps.ai.provides` 含 `personCount`/`faceName` 时才跳过本地 CV**；手机没装模型时它会如实说"没有"，别盲信。
- 手机可能离线（关共享、切后台被系统杀）：**请求失败就退回本地 CV**，不要卡住。
- 手机算的是"当前白名单"的人名：白名单在电脑生成、推进手机，所以人名的口径由电脑决定。
- 隐私：这些接口只返回"结论"，不返回人脸/声纹特征值，也不返回视频内容（视频要另外 `/api/v1/file`）。

## 四、验证方法（谁都能自测）

```bash
# 1) 看能力
curl "http://192.168.x.x:8899/api/v1/hello" | python -m json.tool
# 2) 看实时结论
curl "http://192.168.x.x:8899/api/v1/ai?code=123456"
# 3) 取增量（先在手机上录一条）
curl "http://192.168.x.x:8899/api/v1/ai/recent?code=123456&since=0"
```

电脑侧现成工具：双击 `查看手机.cmd`（状态）、`python 工具-监听识别结果.py`（把增量写进 `识别结果.jsonl`）。

## 五、还没做（后续）

- ~~手机**主动** POST 给电脑~~（v2.2 已做：识别结果推 `/ai` 失败重试 3 次；共享状态推 `/status`，开启期间每 30 秒重发；电脑侧仍需监听器接收）
- 视频/声音的**低延迟推流**（现在是 MJPEG 快照流约 5 帧/秒；30fps 视频与声音推流还没做）
- 多机自动发现（现在要手填 IP）

## 六、看画面（实时，MJPEG 快照流）

手机开着「实时查看」+「共享」时，assistant 可以直接把画面读走，**不用等录像落地**。

| 接口 | 用途 | 说明 |
|---|---|---|
| `GET /api/v1/live.jpg?code=` | 取**一帧** JPEG | 最适合"隔几秒抓一张送 CV" |
| `GET /api/v1/live.mjpg?code=` | 连续帧流（`multipart/x-mixed-replace`） | 适合人眼监看；实测 **约 5.3 帧/秒、640×480、单帧约 5.4 KB（≈230 kbps）** |

鉴权：`?token=` 或 `?code=配对码` 都行（2026-12-11 起两条路都通）。
`GET /api/v1/hello` 里可先看 `caps.camera.canStream` 和 `caps.stream`：

```json
"canStream": true,
"stream": {
  "kind": "mjpeg", "available": true,
  "pathStill": "/api/v1/live.jpg", "pathStream": "/api/v1/live.mjpg",
  "approxFps": 5, "maxWidth": 640, "maxHeight": 480,
  "auth": "token 或 6 位配对码",
  "note": "快照流；要低延迟 30fps 视频需要后续推流链路（尚未实现）"
}
```

注意三点：
1. **没开「实时查看」时返回 503**，`stream.available` 也会是 `false`——先问再看。
2. 这是**快照流**，不是 30fps 视频；帧率约 5，画面有轻微顿感，做 CV 够用、做"顺滑监看"不够。
3. 暗光环境下画面可能偏黑（手机摄像头限制），别以为是传输坏了。

电脑侧现成工具：`python 工具-看画面.py --once`（取一帧存 `画面_最新.jpg`）、`python 工具-看画面.py`（持续收帧并统计帧率）。
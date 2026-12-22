# 协议：目-MU → 家庭助手（assistant）· 只读识别结果

版本：v1（2026-12-11，2026-12-16 增补 v2.2：faceScore、/status、token 持久语义；v2.3：/status 追加 battery 对象）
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

### 手机主动上报共享状态：POST /status（v2.2；v2.3 追加 battery）

设置里填了 `push_url`（例如 `http://192.168.x.x:8930`）后，手机会向 `<push_url>/status` POST JSON。v2.3 起两种载荷都追加 `battery` 对象，**旧字段一个不改**：

```json
{"t":"mu-status","share":true,"port":8899,"code":"123456","id":"节点id","name":"节点名","ts":1734300000000,"battery":{"level":87,"charging":true,"pause_reason":null}}
```

关闭共享时发送（旧字段只有 `t/share/ts`，不补 `port/code/id/name`）：

```json
{"t":"mu-status","share":false,"ts":1734300005000,"battery":{"level":18,"charging":false,"pause_reason":"电量低于 20%"}}
```

`battery` 字段（v2.3）：

| 字段 | 类型 | 含义 |
|---|---|---|
| `level` | int | 电量百分比，0–100 |
| `charging` | bool | 是否插电/充电中（`true` 插电，`false` 未插电） |
| `pause_reason` | string \| null | 电量守护暂停原因：`电量低于 20%` / `只在充电时共享` / `电池温度过高`；未暂停时为 `null` |

- 共享开启期间每 30 秒重发一次 `share:true`（带最新 `battery`）。
- 电量守护暂停时会立即补发一次 `share:false`（带 `battery.pause_reason`）。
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

## 七、蜂群 HiveLink v0（v2.5）

蜂群底座**独立于旧共享**（`/api/v1/*` 与 `mu-announce` 保持原样；旧 16 位 MU id 只用于旧协议，写入 `files/hive/identity.json` 的 `legacy_id`）。跨端口径以 Assistant 已通过 QA 的 hive 实现为准。

### 7.1 端口与数据

- 主端口：`8950–8959`（先读 `files/hive/port.json` 复用上次端口，失败再扫）；**TLS 1.3 双向 mTLS**，只信任 `trust/<node_id>.json` 中的证书/SPKI 指纹。
- 配对端口：配对窗口打开时由系统分配（120 秒），**TLS 1.3 单向**，只挂 `/hive/v0/pair/begin|accept|cancel`（其它路径/非 POST → 404）。
- 发现：UDP `8931`，每 4 秒广播 `hive-announce`；与旧 `mu-announce` 共存在同一端口，各收各的。
- 数据目录：`files/hive/`（`identity.json`、`identity_cert.pem`、`identity.key`（仅软件密钥）、`trust/<node_id>.json`、`counter.json(+bak)`、`caps_state.json`、`port.json`、`nodes.json`（节点表持久化）、`audit.jsonl`）。`nodes.json` 原子写（tmp+fsync+rename），只存公开字段不含私钥；重启恢复行保留 statement/source/observed_at/local_expiry/accepted_counter/last_statement_hops/conflict/caps 摘要，但 `link_status=unknown`、`session_status=none`、`link_down=false`、`last_auth_ms=0`（链路计时清零，不会 90 秒内又算 up）；`now >= local_expiry` 读视图置 `node_status=unknown`；读路径不写盘、变更即落盘；重置本机身份时删除 `nodes.json`。

### 7.2 身份、指纹与发现

- `node_id`：标准小写 UUIDv4；`boot_id`：每次进程启动随机 32 hex，不落盘；`key_version=1`。
- 密钥：EC P-256（优先 AndroidKeyStore，失败退软件密钥文件）；`key_storage` 如实记录 `keystore_hardware` / `keystore_software` / `software_file`。
- 自签 X.509 v3：CN=`node_id`，CA=FALSE，KeyUsage=digitalSignature，EKU=serverAuth+clientAuth，20 年；证书字节落盘复用，启动不重签；主端口与配对端口用同一张证书。
- `key_fingerprint = "sha256:" + hex(SHA-256(DER SPKI))`；界面显示前 16 hex 大写 4-4。
- `hive-announce` 白名单字段：`t="hive-announce" / v=0 / proto="hive/0.1" / node_id / boot_id / name / port / pairing / caps_schema_version / caps_revision / caps_digest / ts`；`pairing=true` 时才带 `pair_port`，`pairing=false` 时删除 `pair_port`。不含私钥/配对码/token/生物特征。

### 7.3 报文信封与错误码

- 成功响应：`{proto:"hive/0.1", message_id, created_at, body}`；错误：`{proto, message_id, created_at, error:{code, message, retryable}}`（无 `body`）。请求可为裸 body。
- 错误码→HTTP：`bad_request 400 / unauthorized 401 / forbidden 403 / not_found 404 / conflict 409 / expired 410 / rate_limited 429 / internal 500 / unavailable 503`。
- 所有响应带 `Content-Length`（UTF-8 字节数）；关闭型响应读完正文后关连接。
- 先鉴权再路由：未信任/已撤销 → 403 并关连接；`/hive/v0/key/rotate`、`/hive/v0/pair*` → 404；`POST /hive/v0/ops` 自 v2.7 起支持授权只读 op（v2.8 起含 `events.file`，v2.13 起含媒体 op `mic.chunk` / `camera.snapshot`，v2.14 起含 `screen.show`，见 7.7 / 7.8 / 7.9）。

### 7.4 主端口接口（mTLS）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/hive/v0/whoami` | `node_id, boot_id, proto, name, key_version, key_fingerprint, identity_public_key, key_storage, created_at, node_status, status{node_status,since,battery{level,charging,pause_reason},temperature_c,storage_free_bytes,busy,pause_reason}, caps_schema_version, caps_revision, caps_digest` |
| GET | `/hive/v0/ping` | `{ok:true, ts, node_status}` |
| GET | `/hive/v0/caps` | 顶层直接 `{caps_schema_version:1, caps_revision, services{…}, limits{…}, caps_digest}`（不套第二层） |
| POST | `/hive/v0/ops` | 事件清单 / 缩略图 / 原文件分块下载 + 媒体 op `mic.chunk`（听手机麦克风）/ `camera.snapshot`（看手机摄像头）+ 屏幕提示 op `screen.show`（把一句话显示到手机「提示屏」）（需 `allowed_ops` 授权；详见 7.7 / 7.8 / 7.9） |
| GET | `/hive/v0/table` | `{nodes, table, seen, updated_at}` |
| POST | `/hive/v0/table/sync` | 请求 `{since:{node_id:int}, statements:[{statement, relayed_by, hops:int, observed_at:int, source_node_id}]}`（可选 `seen`）；响应 `{statements:[…], seen:{node_id:int}}`；`hops` 0..2，>2 丢弃，单次 ≤500 |
| POST | `/hive/v0/bye` | `{reason:"shutdown"}`；响应后关连接，对端 `link_status=down` |
| POST | `/hive/v0/revoke` | `{"target_node_id":"<收件人自己或发送者>"}`；响应 `{ok, revoked}` 后关连接；接收方按发送者对称撤销 |

### 7.5 配对接口（配对端口，TLS 1.3 单向）

- `pair/begin` 请求字段：`code, proto, node_id, name, identity_public_key, key_fingerprint, key_version, nonce_a, identity_certificate(PEM), main_port`。
- `pair/begin` 响应：`{pair_id, expires_in, expires_at, nonce_b, peer:{node_id,name,identity_public_key,identity_certificate,key_fingerprint,key_version,main_port}, a:{node_id,name,identity_public_key,key_fingerprint,key_version}, b:{同 peer}}`。
- `pair/accept` 请求 `{pair_id, sig_a, confirmed:true}` → 成功 `{accepted:true, sig_b}`。
- `pair/cancel` 请求 `{pair_id}` → `{cancelled:true}`。
- 状态码：窗口过期/已开窗关闭 410；码错/非 6 位 400（计错次）；锁定期/超 IP 10 次/分/超全局 60 次/分 429；码已用 410；`sig_a` 验不过 403；**本机用户还没点确认 → 409 conflict(retryable)，不消耗 `pair_id`**；`pair_id` 不存在/已用/过期 410；成功 200。6 位码一次性；错 5 次锁 60 秒；B 只认 UI 确认，不把请求 `confirmed:true` 当本机确认。
- 上下文 `ctx={proto,pair_id,a_node_id,b_node_id,a_key_fingerprint,b_key_fingerprint,nonce_a,nonce_b}`（JCS）；`SAS=SHA-256(JCS(ctx))` 前 8 hex 大写 4-4；`sig=SHA256withECDSA(PAIR_DOMAIN + JCS(ctx))`，`PAIR_DOMAIN="hivelink-pair-confirm-v0\n"`。
- A（MU 发起）收到 `pair/begin` 响应后必须校 TLS 证书 SPKI == `peer.key_fingerprint`；收到 409 每 0.5 秒重试到过期；400/403 停止；410 过期停止；验过 `sig_b` 才写信任。

### 7.6 能力表、节点状态与声明

- `caps` 只按稳定项（权限、模型是否在位、设备能力）算；动态值（电量/温度/存储/忙闲/暂停原因）不进 caps；caps 内无浮点数；`caps_digest="sha256:"+hex(SHA-256(JCS(去掉 caps_digest 的对象)))`；`caps_state.json` 存 `{caps_revision,caps_digest}`，同 digest 重启沿用，变化先落盘再 +1。
- 对端能力表版本合并（§5.1）：收到某 origin 声明 `caps_revision` 更大（或首次无记录）→ 记入待取队列，引擎后台（异步、失败退避 2/5/10/30 秒，不阻塞 table/sync）用已信任 mTLS 连该 origin 主端口 `GET /hive/v0/caps` → 四项校验：① 重算 `caps_digest == 取回 caps 的 caps_digest`；② 取回 digest == 该 origin 已接受声明的 `caps_digest`；③ 取回 `caps_revision` == 声明的 `caps_revision`；④ 取回 `caps_schema_version` == 声明的 `caps_schema_version`。全过 → 更新本地对端 caps 摘要（`caps_verified_*`）并清 `caps_conflict`，日志 `[hive] caps 更新 <peer> rev=N`；任一不符 → 不更新、保留旧值、`caps_conflict=true` 并日志；更小 revision → 丢弃；同 revision 同 digest → 忽略；同 revision 异 digest（声明间）→ `caps_conflict=true`，未来合法更高 revision 校验通过可清；对端取不到 → 保留旧值+日志+退避重试。
- `node_status` 优先级：① counter 回滚 → `maintenance`(`pause_reason="counter_rollback"`) ② 电量守护暂停 → `maintenance`（PowerGuard 中文原因）③ 启动 ≤10 秒 → `restarting` ④ `vision.camera`/`audio.mic` 任一非 available → `degraded` ⑤ `ready`。暂停期间停 UDP 广播、禁止开配对窗并关掉已开窗口。
- 签名声明 11 字段：`origin_node_id, boot_id, counter, name, node_status, key_version, caps_schema_version, caps_revision, caps_digest, issued_at, expires_at`；外层 `identity_public_key, signature_alg="ecdsa-p256-sha256", signature`，另带非签名 `key_fingerprint` 供自洽校验；签名输入=`b"hivelink-node-statement-v0\n"+JCS(11 字段)`。声明 TTL 默认 300000ms，本机 `local_expiry=received_at+min(expires-issued,300000)`。
- `table/sync` 的 MU 自身声明用 `hops:0` + `relayed_by`/`observed_at`/`source_node_id`=自己；不回发给来源；同 `(origin,counter)` 去重，同 counter 异内容标 `conflict` 不选边；`seen[自己] > 自己 counter` → 停签 + `maintenance` + 审计。
- 节点行字段：`node_id, name, addrs, trust, trust_status, signature_valid, identity_verified, node_status, link_status, session_status, source, statement, observed_at, local_expiry, local_ttl, accepted_counter, conflict, caps_revision, caps_digest, caps_schema_version, caps_conflict, caps_verified_revision, caps_verified_digest, caps_verified_schema_version`（未知节点只 `signature_valid=true`，其余 false/unknown）；落盘 `nodes.json` 见 7.1。
- 中继掉线：直连邻居 `link_status` 变 suspect/down（含 `bye`/撤销）时，经它转发的 relayed 行（`source.kind=relayed` 且 `source.via` 含该邻居）立刻置 `node_status=unknown`、`link_status=unknown`、`session_status=none`；恢复后需等新声明/同步再更新。
- 会话：连接空闲 10 分钟关连接；最长 4 小时后下一请求返回 401 后关连接；心跳/同步 30 秒；链路 90s suspect、180s down、`bye`→down、收到已认证请求→up；重连退避 1→2→4→8→16→30 秒封顶，`bye` 后先等 2 秒；超时：普通 5s、`table/sync` 10s、`pair/begin|accept` 10s、`pair/cancel` 5s。
- 撤销顺序：先尽力 `POST /hive/v0/revoke` → 本地 `revoked`+审计 → 立刻关闭该 `node_id` 的所有活动连接 → 重建 TLS 信任表（新握手失败）；每请求复核信任表；关蜂群/重置身份前尽力 `bye`。

### 7.7 ops（v1；v2.7 起 events.list/events.thumb，v2.8 起 events.file，v2.13 起 mic.chunk/camera.snapshot，v2.14 起 screen.show）

手机端（MU）在 mTLS 主端口实现只读 `POST /hive/v0/ops`；Assistant 目前只做客户端，PC 侧 `/hive/v0/ops` 仍为 404（`integration_test` 的 404 断言保持不动）。

- **请求**：`{"op":"events.list|events.thumb|events.file|mic.chunk|camera.snapshot|screen.show","args":{…}}`（可包轻信封，也可裸 JSON；`args` 必须存在且为对象，缺 args / 类型不对 → 400 `bad_request`，这一步早于授权/限速）。未知 op（如 `events.nope`）→ 400。
- **授权**：每台已信任设备的 `trust/<node_id>.json` 有 `allowed_ops`（默认空；白名单 `events.list`、`events.thumb`、`events.file`、`mic.chunk`、`camera.snapshot`、`screen.show`，可任意组合，含只开 `events.file` 或只开媒体/提示屏 op）。**逐请求复读**：切换立即生效（缩小立即生效、扩大对下一请求生效）；撤销信任后下一次请求 403/连接断；重新配对后 `allowed_ops` 清空；**单向授权**（手机给电脑开了权限 ≠ 电脑给手机开）。缺授权 → 403 `forbidden`（message「缺少授权：<op>」）。`events.file` 单开可通（list/thumb 仍各自 403）。
- **成功（JSON）**：`events.list` 为轻信封 `{proto:"hive/0.1",message_id,created_at,body:{ok:true,op,result:{…}}}`。
- **错误（JSON 信封）**：`{proto,message_id,created_at,error:{code,message,retryable}}`，无 `body`；HTTP：`bad_request 400 / forbidden 403 / not_found 404 / rate_limited 429 / internal 500 / unavailable 503`。
- **二进制响应（无信封）**：`events.thumb` 成功 = HTTP 200 + `Content-Type: image/jpeg` + 原始 JPEG 字节（`Content-Length` 为字节数）；`events.file` 成功 = HTTP 200 + `Content-Type: video/mp4` 或 `audio/mp4` + 原始分块字节 + 响应头 `X-File-Size / X-Offset / X-Length`（`Content-Length` 为本次返回字节数）；`mic.chunk` 成功 = HTTP 200 + `Content-Type: application/octet-stream` + `X-Audio-Format: pcm-s16le-16000-mono` + 恰好 `32×ms` 字节 PCM；`camera.snapshot` 成功 = HTTP 200 + `Content-Type: image/jpeg` + 原始 JPEG 字节。除这四类二进制 op 外均返回 JSON 信封。
- **`events.list`**（需 `allowed_ops` 含 `events.list`）：
  - `args.limit`：只收整数（bool/浮点/字符串/null 均 400），1..50，缺省 20；越界或非整数 → 400。
  - `args.before_ms`：只收整数（缺省不过滤），严格 `createdAtMs < before_ms`；非法 → 400。
  - 未知 args 字段忽略；结果按 `createdAtMs` 倒序并截断 `limit`。
  - `result = {items:[…], count}`；item 字段：`id, createdAtMs, kind, durationMs, sizeBytes, trigger, faceCount?, faceName?, speakerName?, personCount?, aiLabel?, hasThumb`，**不含 uri/fileName/路径**。
  - `kind` 规则写死：`videoWidth>0 && videoHeight>0 → "video"`，否则 `"audio"`（photo 预留）；`hasThumb = (kind=="video")`；音频无缩略图。
- **`events.thumb`**（需 `allowed_ops` 含 `events.thumb`）：
  - `args.id` 必须非空字符串（缺失/空/非字符串 → 400）。
  - 视频且缓存/首帧解码成功 → 200 JPEG（缓存 `cacheDir/thumbs/<fileName>.jpg`，不依赖旧共享 ShareServer 是否开着，也不依赖 `/api/v1`）。
  - 未知 id / 音频 / 生成失败 → 404 `not_found`（message「无缩略图」）。
- **`events.file`**（需 `allowed_ops` 含 `events.file`；v2.8 启用）：
  - 判定顺序写死：未知 op 400 → `args` 对象 400 → 授权 403（message「缺少授权：events.file」）→ 限速 429 → 参数 400 → 无文件 404 → 大小/offset 400 → 读取失败 500 → 200。
  - 参数：`args.id` 必须非空字符串；`args.offset` 只收整数（bool/浮点/字符串/null 均 400）且 ≥0，缺省 0；`args.length` 只收整数且 1..4194304（4 MiB），缺省 4194304；未知 args 忽略。
  - 大小来源（MU）：`storage.sizeOf(uri)` 主 → ContentResolver 查 `OpenableColumns.SIZE` 次 → `openAssetFileDescriptor.length`（>0 才用）再次 → `EventRecord.sizeBytes` 兜底；无记录/无 uri/size<=0 → 404 `not_found`（message「无对应事件文件」）。
  - 上限与边界：单文件 > 209715200 B（200 MiB）→ 400 `bad_request`（message「文件超过 200 MB 上限」）；`offset >= size` → 400 `bad_request`（message「offset 超出文件大小」）；本次读取长度 = `min(length, size-offset)`，末尾块可短；`fileRead` 返回 null/空或异常 → 500 `internal`（message「读取文件失败」）。
  - 读取：只走 `contentResolver.openInputStream(content://…)`；offset 定位循环 skip + read 丢弃（不能只 skip 一次）；只读 `[offset, min(offset+length,size))`，不把整文件读入内存（≤4 MiB 逐块）。
  - 成功：HTTP 200 原始字节，`Content-Type: video/mp4`（`videoWidth>0 && videoHeight>0`；若 `fileName` 以 `.mp4` 结尾且宽高为 0 也按 video 兜底）或 `audio/mp4`；响应头 `X-File-Size: <size>`、`X-Offset: <offset>`、`X-Length: <本次返回字节数>`；`Content-Length` = 本次返回字节数。
  - 错误：非 200 一律 JSON 错误信封（400/403/404/429/500）。
  - 容量：默认每块 4 MiB，200 MiB = 50 块 + 1 次 check = 51 次 < 120；2 个 200 MiB 并行 = 102 次 < 120；3 个并行会触发 429。建议下载端固定 4 MiB 块。
- **限速**（每 peer、每 op 分开，滑动窗口 60 秒）：`events.list` 30 次/60s、`events.thumb` 300 次/60s、`events.file` 120 次/60s、`mic.chunk` 600 次/60s、`camera.snapshot` 600 次/60s、`screen.show` 30 次/60s；超 → 429 `rate_limited`（429 不计入窗口）。
- **审计**：`events.*` 每次调用（含 400/403/404/429/500）在 `files/hive/audit.jsonl` 追加一条：`event="ops"`、`peer_node_id`、`op`、`ok`、错误时 `error`（错误码字面量）、`events.list` 成功时 `count`（返回条数）、`events.file` 成功时 `count`（本次返回字节数）。**events.file 每块一条**：200 MiB（4 MiB 块）会产生 50 条；手机端「访问记录」只取最近 20 条，一次下载会占满（设计取舍）。`events.file` 在访问记录显示为「取原文件（events.file）」。**v2.13 媒体 op 例外**：`mic.chunk`/`camera.snapshot` 成功审计 60 秒 1 条（`count`=本次返回字节数）、失败按 (peer, op, code) 10 秒 1 条（内存 map 计时，不每请求 fsync）；`/hive/v0/ops` 的节点表落盘节流 5 秒（内存仍每请求更新）。访问记录里分别显示「听手机麦克风（mic.chunk）」「看手机摄像头（camera.snapshot）」。**v2.14 屏幕提示 op**：`screen.show` 每次调用（成功/失败）逐次一条、**不进**媒体节流，成功不带 `count`，访问记录显示「手机提示屏（screen.show）」。
- **手机 UI**：节点表已信任直连行可点开「能力详情」（实时 `GET /hive/v0/caps` + 四项核对；未收到签名声明显示「尚未收到签名声明，暂无法核对」；离线/校验不过显示「取不到（离线/校验不过）」）；信任列表「授权」弹层（v2.13 起标题为「设备授权」）六开关：`看事件清单（events.list）`、`看缩略图（events.thumb）`、`取原文件（events.file）`、`听手机麦克风（mic.chunk）`、`看手机摄像头（camera.snapshot）`、`手机提示屏（screen.show）`（均默认关、启用），切换立即持久化并审计 `allowed_ops_changed`（before/after 含全部允许项）；「访问记录」弹层；蜂群关闭时授权禁用并提示「先开启蜂群」。

### 7.8 媒体 op（v2.13：mic.chunk / camera.snapshot）

无线蜂群版手机麦克风 / 摄像头：助手经已有 mTLS 主端口 `POST /hive/v0/ops` 轮询取 PCM / JPEG（不新增端口、不改 `/api/v1`；PC 主动出站）。两项授权默认关，逐设备写入 `trust/<node_id>.json` 的 `allowed_ops`，逐请求复读。

- **前置**：
  - 手机与电脑已在同一 Wi‑Fi 且蜂群已配对互信，手机端蜂群网络开启，并在「蜂群网络 → 信任列表 → 授权（设备授权）」里给电脑打开对应开关。
  - `mic.chunk`：只复用 `LiveAudioSource` 单例（16 kHz 单声道 s16le，30 秒无人取自动停）；要求 MU 在前台或已打开设置里的「USB 外接（给电脑当麦克风/摄像头）」。Android 14 后台无前台服务时录不到 → 503 中文原因（如「未授予麦克风权限」「麦克风被占用（可能正在录音）」「手机在后台，请解锁并回到 MU（或打开设置里的「USB 外接」）」）。
  - `camera.snapshot`：复用 USB 外接同一拍照路径（当前选中摄像头，`ensureAttachCamera()` + 最多等 2000 ms 取帧）；**不用插线，但必须先在 MU 设置页打开「USB 外接」开关**（否则 503「手机上请先在设置里打开「USB 外接」开关（不用插线）」）。录制/值守占用相机时 503「手机正在录制/值守，相机被占用」。
  - 预期延迟：mic 端到端约 0.5–1.0 秒（0.4 秒块 + 网络 + 拼帧）；画面 ≤1 秒。
- **请求**：`{"op":"mic.chunk","args":{…}}` 或 `{"op":"camera.snapshot","args":{}}`；`args` 必须存在且为对象。
  - `mic.chunk`：`args.ms` 只收整数 100..1000（缺省 400；bool/浮点/字符串/null/越界 → 400 `bad_request`「ms 必须是 100..1000 的整数」）；未知 args 忽略。
  - `camera.snapshot`：args 全部忽略。
  - 校验顺序同 7.7：未知 op 400 → args 对象 400 → 未授权 403（message「缺少授权：<op>」）→ 限速 429 → 参数 400 → 媒体提供服务。
- **成功响应（二进制，无信封）**：
  - `mic.chunk`：HTTP 200，`Content-Type: application/octet-stream`，`X-Audio-Format: pcm-s16le-16000-mono`，`Content-Length` = 恰好 `2×16000×ms/1000`（即 `32×ms`）字节（`ms=400` → 12800 字节；`ms=100` → 3200；`ms=1000` → 32000）。
  - `camera.snapshot`：HTTP 200，`Content-Type: image/jpeg`，`Content-Length` = JPEG 字节数，响应体为原始 JPEG（`FF D8 …`）。
- **错误**：一律 JSON 错误信封（同 7.3）：媒体不可用 → 503 `unavailable`（`message` 为中文原因、`retryable=true`；未注入 media 时 503「手机端不支持（请升级 MU）」`retryable=false`）；未授权 403；限速 429；参数 400。
- **限速**：`mic.chunk` 600 次/60 秒、`camera.snapshot` 600 次/60 秒，按 peer+op 独立，滑动窗口同 7.7。
- **审计与落盘节流**：两个媒体 op 成功审计 60 秒 1 条（`count`=本次字节数）、失败按 `(peer, op, code)` 10 秒 1 条；其它 op 仍每次调用一条。`/hive/v0/ops` 请求的节点表 `nodes.json` 落盘节流 5 秒（内存 `last_auth_ms`/`link_status` 仍每请求更新）；其它路径照旧。
- **授权 UI**：弹层标题「设备授权」，`events.list` / `events.thumb` / `events.file` / `mic.chunk` / `camera.snapshot` / `screen.show` 六开关，默认全关；切换即时写盘并审计 `allowed_ops_changed`。
- **安全与边界**：走蜂群 mTLS（TLS 1.3 双向 + SPKI 固定）；仅回环/局域网已有信任关系；媒体数据不落盘；不做跨网段/互联网穿透/蓝牙/多台同时接入；手机发热与耗电主要来自相机与屏幕常亮，不用时可在手机端关闭「USB 外接」或关蜂群。

### 7.9 屏幕提示 op（v2.14：screen.show）

手机提示屏：电脑把一句话发到手机上当前前台打开的 MU「提示屏」页面，全屏黑底大字显示并自动倒计时关闭。走无线蜂群 mTLS 主端口 `POST /hive/v0/ops`，**不新增端口、不改 `/api/v1`**；不做后台弹窗（Android 14 后台应用不能随便弹界面），只在手机前台开着「提示屏」页面时受理。

- **前置**：
  - 手机与电脑已在同一 Wi‑Fi、蜂群已配对互信、手机端蜂群网络开启，并在「蜂群网络 → 信任列表 → 授权（设备授权）」里给电脑打开「手机提示屏（screen.show）」开关（默认关，逐请求复读）。
  - 手机必须在前台打开 MU 的「提示屏」页面（首页 →「数据与连接」→「📺 提示屏」）；页面在后台（Home/切到别的应用）、锁屏或退出后即视为未打开 → 503 `unavailable`「手机未打开提示屏页面」。
  - 提示屏页面保持亮屏（`FLAG_KEEP_SCREEN_ON`，仅页面期间生效，退出恢复原规则）；不发声、不震动、不改亮度。
- **请求**：`{"op":"screen.show","args":{"text":"水开了！关火","duration_ms":30000}}`；`args` 必须存在且为对象。
  - `text`：必须是字符串；去首尾空白（`trim`）后按 **Unicode 码点** 计 1–200 个字符（emoji 算 1 个，不是按 UTF‑16 码元或字节）；空白/非字符串/超 200 → 400 `bad_request`「text 必须是 1..200 个字符的字符串（去掉首尾空白）」。传给手机页面显示的是 trim 后的文本。
  - `duration_ms`：可选；给了必须是整数（布尔/浮点/字符串/null 均 400）且 1000–600000（1 秒–10 分钟），缺省 30000；否则 400 `bad_request`「duration_ms 必须是 1000..600000 的整数」。
  - 未知 args 忽略。
  - 校验顺序同 7.7：未知 op 400 → `args` 对象 400 → 未授权 403（message「缺少授权：screen.show」）→ 限速 429 → 参数 400 → 屏幕状态。**参数错误、页面没开也会计入 30 次/60 秒限速窗口**（与其它 op 相同）。
- **成功响应（JSON 轻信封）**：HTTP 200，`body = {ok:true, op:"screen.show", result:{shown:true, duration_ms:N}}`，`duration_ms` 为本次实际使用的展示时长（缺省 30000）。
  - 手机端行为：新提示替换旧提示并重置倒计时；到点自动回到待机「等电脑发来提示…」；点屏幕可提前关闭；退出页面清空。
- **错误（JSON 错误信封，同 7.3）**：
  - 400 `bad_request`：参数不合法（文案见上）；
  - 403 `forbidden`：「缺少授权：screen.show」；
  - 429 `rate_limited`：「请求过于频繁，请稍后再试」；
  - 503 `unavailable`「手机未打开提示屏页面」（`retryable=true`）——手机没在前台打开提示屏页面（含切后台/锁屏/退出）；
  - 503 `unavailable`「手机端不支持（请升级 MU）」（`retryable=false`）——旧版 MU 未注入提示屏提供者；
  - 503 `unavailable`「显示提示失败」（`retryable=true`）——手机端显示时异常兜底。
- **限速**：`screen.show` 30 次/60 秒，按 peer+op 独立滑动窗口；与其他 op 互不影响；超限 429 不计入窗口。
- **审计**：`screen.show` **每次调用一条**（成功/失败均逐次写 `audit.jsonl`，`event:"ops"`、`op:"screen.show"`、`ok`、失败带 `error` 码、成功不带 `count`），**不进** v2.13 媒体 op 的节流；访问记录显示「手机提示屏（screen.show）」。
- **授权 UI**：设备授权弹层共六个开关（`events.list` / `events.thumb` / `events.file` / `mic.chunk` / `camera.snapshot` / `screen.show`），默认全关；切换即时写盘并审计 `allowed_ops_changed`；窄屏可滚动。
- **边界与限制**：只走无线蜂群（USB 外接没有提示屏）；不做后台弹窗/通知/悬浮窗；页面离开即失效；不落盘、不朗读、不震动、不改亮度；屏幕常亮仅本页面期间生效。

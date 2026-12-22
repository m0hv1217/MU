# 目-MU (Mu)

> Turn a spare Android phone into your home's **eyes + ears + a little bit of brain**.
> The name comes from 目 (mù, "eye") in Chinese.

English ｜ [中文](README.md)

---

## What is it

Commercial cameras either push your footage to the cloud or charge a monthly fee.
**Mu turns an idle Android phone into a local capture node.** Video and audio are processed **on the device**;
only conclusions (how many people, an unknown face, whose voice) reach *your own computer* over the LAN.
No cloud, no internet, no account.

It also works as a standalone, offline "record only when something changes" camera.

## Features

### Capture

| Mode | Description |
|---|---|
| **Watch** | Samples a frame every N seconds; records only when the scene changed enough |
| **Continuous** | Records in segments and auto-concatenates into a single file on stop |
| **Instant** | Records a clip right away (including ~10 s of pre-roll) |
| **Vision / Both / Audio-only** | Vision only, audio+video, or microphone only (camera stays off) |

- Six quality tiers: native 4K / 1080p / 720p / 480p plus post-record transcode to 360p / 240p
- Storage cap with automatic eviction of the oldest clips; low-space guard
- **Keeps recording with the screen off**: foreground service + wake lock + battery-optimization exemption
- **Continuous recording can be set to "no limit"**: one segment up to 12 hours, stops instantly on tap
- **Live view and recording run side by side** instead of kicking each other out

### On-device analysis (fully offline)

| Analyzer | Output |
|---|---|
| Frame difference | static / slight change / activity |
| Online learning (small SNN) | familiar N% / new scene (with a "no texture, don't learn" guard) |
| YOLO people count | N persons (configurable confidence) |
| Face detection + recognition | N faces; a name + similarity when recognized |
| Voiceprint (CAM++) | who is speaking (loudness + minimum-duration gates) |

**Privacy by design**: the whitelist ("who counts as known") is **generated on your computer** and copied to the phone;
the phone only does local cosine matching and exposes *names and scores*, never raw face/voice embeddings.
Nothing is uploaded to the internet.

### LAN API (read-only)

A hand-written HTTP server (no third-party web framework), paired with a 6-digit code that exchanges for a token:

- `GET /api/v1/hello` capabilities (camera tiers, models, whitelist size, what it can provide)
- `GET /api/v1/ai`, `GET /api/v1/ai/recent?since=N` current verdict / incremental records
- `GET /api/v1/events`, `/api/v1/file` (Range supported), `/api/v1/thumb`
- `GET /api/v1/live.jpg`, `live.mjpg` live view (640×480, ~15 fps, ≈640 kbps)
- `GET /api/v1/live.wav`, `live.pcm` live audio (16 kHz mono; mic opens on demand, auto-closes after 30 s idle)
- `GET /` web page: list, download, live view with an inference panel
- UDP 8931 peer discovery (announces its real port and capability summary)

See [`docs/协议-目MU给assistant.md`](docs/协议-目MU给assistant.md) (Chinese).

### Hive network (HiveLink v0, v2.8)

- **What it is**: a separate hive identity per device (`hive_node_id` + EC P-256 key + self-signed X.509 v3 cert + SPKI fingerprint), LAN UDP discovery, 6-digit mutual-confirm pairing, TLS 1.3 mutual authentication (mTLS) with SPKI pinning, identity/capability exchange and signed node statements. v0 stops at identity / trust / capabilities / signed statements; since v2.7, `POST /hive/v0/ops` exposes read-only `events.list` / `events.thumb`, and since v2.8 `events.file` for chunked original-file download (off by default; grant `allowed_ops` per trusted device; files ≤200 MB).
- **How to enable**: Home → "蜂群网络" (Hive) → turn on "开启蜂群". The page shows your name/fingerprint/node_status, discovered peers, pairing window (6-digit code + 120 s countdown), pending confirm/deny, add-device (pick a discovered peer or type `IP:pair_port` + 6-digit code), trust list with revoke, node table and reset identity. The master switch is persisted; opening the UI with it on restores the engine automatically.
- **Ports**: main `8950–8959` (reuses the last port in `files/hive/port.json` when possible); pairing port is OS-assigned only during the 120 s window; discovery UDP `8931` (`hive-announce`, coexisting with legacy `mu-announce`); legacy sharing `8899–8909` and `/api/v1/*` are untouched.
- **Data**: app-private `files/hive/`: `identity.json`, `identity_cert.pem` (exact cert bytes reused across restarts), `identity.key` (software-key fallback only), `trust/<node_id>.json`, `counter.json(+bak)`, `caps_state.json`, `port.json`, `nodes.json` (persisted node table), `audit.jsonl`. Back up this directory; uninstalling clears it (reset identity requires re-pairing).
- **Privacy boundary**: private keys, pairing codes, tokens and face/voice biometrics never appear in logs, HTTP responses, UDP announces, `identity.json` or audit entries. `hive-announce` carries whitelist fields only; announces are hints, identity is verified only by TLS + SPKI. Audit stores no media. Signed statements and the node table persist to `files/hive/nodes.json` (atomic tmp+fsync+rename; on restart rows are restored with link_status/session_status reset to unknown/none, link timers cleared, expired TTL shown as unknown; public fields only, no private keys; deleted on identity reset).
- **Known limitations**:
  - The PC side stores MU's `main_port` at pairing time and only consults discovery when host/port is absent, so PC will not auto-correct after MU changes IP/port (MU refreshes trust hints from discovery and retries once; PC-side auto-correction remains a v0 limitation).
  - Peer capability merge (§5.1): on a higher declared `caps_revision`, the engine fetches `GET /hive/v0/caps` in the background (2/5/10/30 s backoff) over trusted mTLS and updates only if all four checks pass (self-consistent digest / digest = declaration / revision = declaration / schema = declaration); mismatches or same-revision-different-digest set `caps_conflict` (shown as 能力表冲突), older revisions are dropped, same revision + same digest is ignored, fetch failures keep the old value and retry.
  - L0-L3 service calls come in the next batch (v1); 2-hop gossip forwards up to `hops=2` and drops `hops>2`; when a direct neighbour's link becomes suspect/down (including `bye`), relayed rows via it immediately become `node_status=unknown`.
  - When Power Guard pauses, `node_status=maintenance`, UDP announces stop, and opening a pairing window is blocked (an already-open one is closed).
- **Still not done (beyond v0)**: Bluetooth/mDNS/cross-subnet/internet traversal, L0-L3 service calls (v1), key rotation `key/rotate` (v0.1), `start_all.py/stop_all.py` integration, PC-side IP/port auto-correction, optional stranger announcement.
### Library

Recordings grouped by day (collapsible), filters (has people / audio only / compressed),
a 60-minute activity timeline, and long-press multi-select for delete / share / compress / merge.

## Build

Requirements:

- JDK 17+
- Android SDK with `compileSdk 35` and `build-tools 35+`
- Use the bundled Gradle wrapper (9.6.0)

```bash
echo "sdk.dir=/path/to/Android/Sdk" > local.properties
./gradlew :app:assembleDebug
```

Outputs are **debug-signed**; replace with your own release keystore before publishing.

## What's new in v2.15 (2026-12-22)

- **Stream test layout**: The functional-test and connection-test content now scrolls in its own area, while the bottom four-mode button row (USB / LAN / Bluetooth / Local) and the verdict bar stay pinned; after an audio result is shown and the log is saved, all four mode buttons remain visible on one screen.
- **Keep-screen-on flag follows lifecycle**: Pressing Home (ON_STOP) clears FLAG_KEEP_SCREEN_ON from the Activity window, and returning to the app (ON_START) re-applies it according to the effective keep-screen-on rules; the screen board page still keeps the screen on while open and restores the original rule after leaving it.
- **Version**: versionCode 17 / versionName "2.15".

## What's new in v2.14 (2026-12-21)

- **Phone screen board (wireless hive `screen.show`)**: `POST /hive/v0/ops` gains a sixth op, `screen.show` (enable it per device under Hive → trust list → Authorize → 「手机提示屏（screen.show）」 on the phone; **off by default**, disabling takes effect immediately):
  - Request `{"op":"screen.show","args":{"text":"...","duration_ms":30000}}`: `text` is trimmed and must be 1–200 characters (Unicode code points; an emoji counts as 1), `duration_ms` is an integer 1000–600000 (default 30000); unknown args are ignored.
  - Success returns the light envelope `{"ok":true,"op":"screen.show","result":{"shown":true,"duration_ms":N}}`; **when the phone does not have the 「提示屏」 page open in the foreground** it returns 503 `unavailable` 「手机未打开提示屏页面」 (`retryable=true`); when no screen provider is injected → 503 「手机端不支持（请升级 MU）」 (`retryable=false`); unauthorized 403 「缺少授权：screen.show」; bad args 400; rate limit 30 requests / 60 s per peer+op (429 when exceeded).
  - Audit: one entry per `screen.show` call (success or failure), **not** media-throttled; the access log labels it 「手机提示屏（screen.show）」.
  - **New MU page 「提示屏」**: Home → 「数据与连接」 → 「📺 提示屏」; full-screen black board with large auto-tiered text (72/52/36/26 sp, scrollable for long text), keeps the screen on while open, tap to dismiss early, countdown auto-returns to 「等电脑发来提示…」; no sound, no vibration, no brightness change; accepted only while the page is in the foreground on the phone — backgrounding, locking or leaving the page makes it unavailable (no background pop-ups).
  - The authorization dialog adds a sixth switch 「手机提示屏（screen.show）」 (off by default; dialog scrolls on narrow screens); see section 7.9 of `docs/协议-目MU给assistant.md`.
- **Version**: `versionCode 16 / versionName "2.14"`; `:app:hiveSelfTest` PASS=770 FAIL=0, `:app:powerGuardSelfTest` 34/34 and `:app:assembleDebug` all pass.
## What's new in v2.13 (2026-12-20)

- **Wireless hive phone microphone / camera**: `POST /hive/v0/ops` gains two media ops (per-device authorization under Hive → trust list → Authorize on the phone; **off by default**, disabling takes effect immediately):
  - `mic.chunk`: `args.ms` integer 100–1000 (default 400); returns HTTP 200 `application/octet-stream` with `X-Audio-Format: pcm-s16le-16000-mono` and exactly `32×ms` bytes of 16 kHz mono s16le PCM; reuses the `LiveAudioSource` singleton (auto-stops after 30 s idle). On Android 14 background/locked without a foreground service the microphone may be unavailable — keep MU in the foreground or turn on 「USB 外接」.
  - `camera.snapshot`: args ignored; returns HTTP 200 `image/jpeg` with the raw JPEG from the same capture path as USB attach (currently selected camera). **No cable is needed, but the 「USB 外接（给电脑当麦克风/摄像头）」 switch must be ON in MU settings.**
  - Failures return 503 `unavailable` with a Chinese reason; missing authorization returns 403 「缺少授权：<op>」; `mic.chunk` and `camera.snapshot` are rate-limited separately at 600 requests / 60 s per peer+op; media audit is throttled to one success per 60 s and one failure per error code per 10 s (other ops unchanged), and node-table disk writes for `/hive/v0/ops` are throttled to 5 s.
  - The authorization dialog is now titled 「设备授权」 and adds 「听手机麦克风（mic.chunk）」 and 「看手机摄像头（camera.snapshot）」 switches (off by default); access-log labels show Chinese names. See section 7.8 of `docs/协议-目MU给assistant.md`.
- **Version**: `versionCode 15 / versionName "2.13"`.

## What's new in v2.12 (2026-12-20)

- **Phone as a PC speaker (`POST /attach/speaker` via USB attach)**: `AttachServer` adds its only write endpoint, `POST /attach/speaker`. The request body is raw PCM (`X-Audio-Format: pcm-s16le-48000-mono`, 48 kHz mono 16-bit LE), sent without `Content-Length` until EOF; the phone plays it as it arrives with `AudioTrack` (`USAGE_MEDIA` + `CONTENT_TYPE_MUSIC`, `MODE_STREAM`, buffer ≥200 ms). Only one stream is allowed at a time (a second one gets `409 {"error":"扬声器占用中"}`); `GET /attach/speaker` returns `405` with `Allow: POST`, `Transfer-Encoding: chunked` returns `400`, and track-creation failure returns `503`. `GET /attach/hello` now includes `speaker`: `{"available":true,"sampleRate":48000,"channels":1,"bits":16}`. Speaker playback starts and stops with USB attach, with no new switch or notification; `--es attach off`, the notification's 「停止外接」 action, or Activity destruction closes the connection and releases the `AudioTrack`. Volume follows the phone's media volume; incoming calls or other system audio may mute/pause it; using the phone microphone and phone speaker together can cause acoustic feedback, so pick one or use the PC microphone during voice chats. See section 8 of `docs/协议-USB外接.md` for details.
- **Version**: `versionCode 14 / versionName "2.12"`.

## What's new in v2.11 (2026-12-20)

- **Stream test page**: a new 「推流测试」 card under Home 「数据与连接」 opens a page with three stacked blocks:
  - **Feature tests**: `拍照` / `录像` / `录音`. Photo shows a thumbnail, filename, width×height and bytes; video shows a `mm:ss.s` timer and, after stopping, filename/duration/size with system-player playback (auto-stops at 60 s; switching tabs, leaving the page or backgrounding stops and saves, and the next recording creates a new file); audio shows a rolling ~3 s RMS waveform with a sound/silent indicator and writes 16 kHz mono 16-bit WAV with a patched 44-byte header (zero-data recordings show 「没有录到声音」 and are deleted). All files live under `getExternalFilesDir("streamtest")` with the `streamtest_` prefix (same-second collisions get `_2`).
  - **Optional camera ID**: the top-right 「摄像头」 button lists every camera from `CameraCatalog.enumerate` (`label · ID x`, with approximate focal length) plus 「默认（后置主摄）」. The page-local choice never changes the global setting; after binding it shows the effective `Camera2CameraInfo.cameraId`; an unavailable ID shows 「所选摄像头不可用，已回退后置主摄」. Busy or missing camera/mic permissions surface Chinese prompts with retry/request actions without stealing hardware in use; the page unbinds only its own CameraX use cases and never calls `unbindAll()`.
  - **Connection tests**: a dark monospace terminal runs `USB` / `局域网` / `蓝牙` probes and appends timestamped `✓/✗` summaries (max 200 lines, auto-scroll, buttons disabled while probing). USB reports device connection, peer identity, connection status (8935 USB attach service plus `127.0.0.1:9100/api/streamtest/ping` elapsed ms), supported software (only `HTTP 200 && app=="assistant"` counts as Windows Assistant) and a conclusion; LAN reports Wi‑Fi/IP, hive nodes (each probed on its own address/port with 1500 ms timeout), local share service (8899) and a conclusion; Bluetooth reports permission/adapter/bonded devices and always notes 「蓝牙推流通道：尚未开发」.
  - **Local and logs**: the Local mode only checks writability, free space and `streamtest_` file count. `保存日志` writes `streamtest/logs/streamtest_log_<yyyyMMdd_HHmmss>.txt` without overwriting (with raw results, devices, ports, addresses, elapsed ms, errors, app=2.11, model, Android version and selected camera ID), shows the absolute path and offers FileProvider sharing; the bottom `USB` / `局域网` / `蓝牙` / `本地` buttons stay in sync with the result bar.
- **Permissions and file sharing**: `AndroidManifest.xml` adds `BLUETOOTH_CONNECT` (runtime request inside the page on API 31+) and `BLUETOOTH` (maxSdkVersion 30), and mounts `androidx.core.content.FileProvider` (`${applicationId}.fileprovider`, reusing `res/xml/file_paths.xml`). Video/audio playback and log sharing use `content://` with `FLAG_GRANT_READ_URI_PERMISSION`. See section 7 of `docs/协议-USB外接.md` for the protocol details.
- **Version**: `versionCode 13 / versionName "2.11"`.
## What's new in v2.10 (2026-12-20)

- **USB attach (phone as microphone / camera for the PC)**: Settings now has a "USB 外接（给电脑当麦克风/摄像头）" switch after "屏幕常亮" and before "电量守护" (off by default, not persisted, never auto-enabled after an app restart). When enabled, an ongoing notification "USB 外接中：麦克风 / 摄像头" with a "停止外接" action is shown, and a read-only HTTP server listens on loopback `127.0.0.1:8935` only (reachable exclusively through USB `adb forward`; LAN IP access fails):
  - `GET /attach/hello`: device and capability info (`app/model/name/androidSdk`, mic `available/sampleRate/channels/bits/error`, camera `available/cameraId/label/width/height/error`; width/height come from the latest JPEG SOF, 0 before the first frame).
  - `GET /attach/mic.pcm`: continuous 16 kHz mono 16-bit LE PCM (`X-Audio-Format: pcm-s16le-16000-mono`).
  - `GET /attach/camera.jpg`: latest JPEG frame; `GET /attach/camera.mjpg`: `multipart/x-mixed-replace; boundary=frameboundary` stream (~8 fps).
- **Trigger and safety**: `adb shell am start -n com.mumu.collector/com.example.visualrecorder.MainActivity --es attach on|off` (activity uses `launchMode="singleTop"`, idempotent); missing `RECORD_AUDIO` is requested and reported in Chinese; while recording/monitoring the camera is reported busy with a Chinese error while the mic keeps working; switching cameras updates the attach frames; turning the switch off, tapping "停止外接", or destroying the activity releases port 8935 and stops the foreground service.
- **Version and self-test**: `versionCode 12 / versionName "2.10"`; `:app:hiveSelfTest` PASS=643 FAIL=0, `:app:powerGuardSelfTest` 34/34, `:app:assembleDebug` succeeds.
- **Limitation**: the phone mic/camera are currently usable only inside the Assistant app; WeChat / Zoom / browsers cannot select them yet (a virtual audio device / OBS virtual camera is a later step). See `docs/协议-USB外接.md`.

## What's new in v2.9 (2026-12-19)

- **Camera selection**: Settings now has a "摄像头" (Camera) section with "默认（后置主摄）" plus every camera enumerated on the device (label, ID and approximate equivalent focal length). The selected camera drives preview, still capture, recording, monitor mode, pre-roll, AI frame sampling and shared snapshots/live view. The choice is persisted in DataStore as `camera_id` and survives restarts; an unavailable camera falls back to the default back camera with the notice "所选摄像头不可用，已用后置主摄". Switching is refused while recording/monitoring/live with a Chinese reason; a switch rebuilds Recorder/ImageCapture and re-probes resolution tiers for the new lens (unsupported tiers use the existing fallback notice), and a failed switch rolls back to the previous camera with a notice. The share server's capability camera resolutions are probed once from the camera selected when sharing starts; switching cameras while sharing is active does not refresh them until sharing is restarted.
- **Version and self-test**: `versionCode 11 / versionName "2.9"`; `:app:hiveSelfTest` PASS=643 FAIL=0, `:app:powerGuardSelfTest` 34/34, `:app:assembleDebug` succeeds.

## What's new in v2.8 (2026-12-19)

- **Event original-file download (`events.file`)**: the phone's `POST /hive/v0/ops` gains a third read-only op `events.file` (`args.id`, `offset` default 0, `length` 1..4194304 default 4 MiB, unknown args ignored). Success is HTTP 200 raw bytes (no envelope) with `Content-Type: video/mp4` or `audio/mp4` and headers `X-File-Size / X-Offset / X-Length`; per-file limit 200 MiB, the last chunk may be short, and `offset >= size` / over 200 MB / read failure map to 400 / 400 / 500. Reads go through `contentResolver.openInputStream(content://…)` chunk by chunk without loading the whole file into memory. Rate limits are per peer and per op: `events.file` 120/60 s (list 30 and thumb 300 unchanged). Every request is audited (success `count` = bytes returned; 200 MiB = 50 chunks = 50 rows); the phone's access log shows the latest 20 rows, so one download fills it (accepted trade-off). With 4 MiB chunks, 200 MiB = 51 calls < 120; two parallel downloads = 102 < 120; three parallel downloads hit 429.
- **Third grant switch**: in the trust list "授权" dialog, `取原文件（events.file）` is now an enabled switch instead of a disabled row (off by default; can be granted alone — with only `events.file`, file works while list/thumb stay 403). Its hint reads "允许对方下载原始录像/录音（单文件 ≤200MB）；随时可关，关掉立即生效"; toggles persist immediately to `allowed_ops` in `trust/<node_id>.json`, audit `allowed_ops_changed`, are re-read per request, and take effect immediately (revoking causes 403 on the next request); the access log shows it as "取原文件（events.file）".
- **Version and self-test**: `versionCode 10 / versionName "2.8"`; `:app:hiveSelfTest` PASS=643 FAIL=0, `:app:powerGuardSelfTest` 34/34, `:app:assembleDebug` succeeds.

## What's new in v2.7 (2026-12-19)

- **Cross-device visibility, part 1 (capability details + event list/thumbnails + per-device grants)**: tapping a trusted direct node in the hive node table fetches `GET /hive/v0/caps` over mTLS and shows a capability-details dialog (name, short fingerprint, its declared status, our observed link and session, caps_revision, the four digest checks, per-service "available | unavailable (reason)", and limits); with no signed statement yet it shows "尚未收到签名声明，暂无法核对（摘要自洽 通过/不通过）", and offline or failed checks show "取不到（离线/校验不过）"; self rows have no dialog and untrusted/relayed rows explain that details cannot be fetched directly.
- **Event grants (off by default, one-way, re-read per request)**: each trusted device in the trust list gets a "授权" dialog with switches for `events.list` and `events.thumb` (default off); `events.file` became an enabled third switch in v2.8; toggles persist immediately to `allowed_ops` in `trust/<node_id>.json`, audit `allowed_ops_changed` (`peer_node_id`/`before`/`after`), take effect without restart, are re-read on every request, are cleared on revoke/re-pair, and are disabled with "先开启蜂群" while the hive is off.
- **`POST /hive/v0/ops` on the phone (mTLS, read-only)**: `events.list` (`limit` integer 1..50 default 20; `before_ms` integer strict <; sorted by `createdAtMs` desc; no uri/fileName/path; `kind` derived as `video` when `videoWidth>0 && videoHeight>0` else `audio`, `hasThumb=(kind=="video")`) and `events.thumb` (200 + raw `image/jpeg` bytes (binary, no envelope); unknown/audio/failure → 404). Success = light envelope `body{ok,op,result}`; errors = envelope `error{code,message}` (400/403/404/429/500). `allowed_ops` defaults empty (403 when missing); rate limits per peer with a sliding window: list 30/60 s, thumb 300/60 s counted separately; every call (including 400/403/404/429) is audited to `files/hive/audit.jsonl` (`event=ops`, `peer_node_id`, `op`, `ok`, `error?`, `count?`); `events.file` is enabled in v2.8 (120/60 s, chunked binary with X-File-Size/X-Offset/X-Length).
- **Access log**: a new "访问记录" section lists the latest 20 ops accesses (time, peer, operation, success/denied/error).
- **Version and self-test**: `versionCode 9 / versionName "2.7"`; `:app:hiveSelfTest` PASS=575 FAIL=0, `:app:powerGuardSelfTest` 34/34, `:app:assembleDebug` succeeds.

## What's new in v2.6 (2026-12-18)

- **Node-table persistence normalization**: after loading `files/hive/nodes.json`, if the file still carries pre-restart `link_status`/`session_status`/`link_down`/link timers, the constructor writes the normalized values back once (unknown / none / false / 0); read paths never write, a clean file is not rewritten (mtime unchanged), and a missing directory is not created.
- **Immediate relay recovery**: when a direct neighbour returns from non-up to up (including traffic returning after the 90 s suspect window), relayed rows via it recompute `node_status` from their accepted statement while it is still within TTL (`link_status/session_status` stay unknown/none; `accepted_counter`/`conflict`/`seen` untouched; expired statements stay unknown). Outbound sync records peer traffic before merging statements so the non-up→up transition is not missed.
- **Version and self-test**: `versionCode 8 / versionName "2.6"`; `:app:hiveSelfTest` adds relay-recovery (within TTL / expired) and persistence-normalization cases (write-back / no rewrite when clean / missing directory not created) (PASS=450 FAIL=0); `:app:powerGuardSelfTest` 34/34.

## What's new in v2.5 (2026-12-17)

- **Hive v0 wrap-up (node persistence / capability merge / UI)** - node table persisted to `files/hive/nodes.json` (atomic write; rows survive force-stop, link/session timers reset, expired TTL shown as unknown); higher peer `caps_revision` triggers background `GET /hive/v0/caps` with four checks and updates the verified capability summary, conflicts shown as 能力表冲突; node rows show source (direct / relayed via name hops=N), local TTL, caps_revision and conflict markers; top message banner stays pinned (N1); runtime rows (status/battery/capability) are hidden once the engine is stopped (N2).
- **Version and self-test** - `versionCode 7 / versionName "2.5"`; `:app:hiveSelfTest` adds node persistence/restore, link timer reset, TTL expiry, capability merge branches and relay-down cases (PASS=428 FAIL=0); `:app:powerGuardSelfTest` 34/34.

## What's new in v2.4 (2026-12-17)

- **Hive network (HiveLink v0)** - new Hive page on Home; separate hive identity (EC P-256 + self-signed X.509 v3 + SPKI fingerprint, AndroidKeyStore first with honest `key_storage` fallback), UDP 8931 discovery (`hive-announce` coexists with legacy `mu-announce`), 6-digit mutual-confirm pairing, TLS 1.3 mTLS main port 8950–8959 (reuses persisted port), temporary pairing port, signed statements + `table/sync`, trust list/revoke and in-memory node table; Power Guard pause maps to `maintenance`, stops announces and blocks pairing
- **Self-test** - new `:app:hiveSelfTest` (Appendix F vectors, JCS edge cases, statements/node table/counter, persisted caps revision, pairing state machine, session/reconnect, X.509 cert); version 2.4 (versionCode 6)
## What's new in v2.3 (2026-12-16)

- **Power guard** - new "Power guard" section in Settings (master switch, Auto / Charge-only / Always modes, temperature protection; all on by default): in Auto mode while unplugged the screen is not kept on and unchanged frames skip AI analysis; sharing and capture pause below 20% and resume at 25% or when plugged in; battery at 43 C or higher pauses for 5 minutes then rechecks
- **Battery in `/status`** - `POST /status` now appends `battery:{level, charging, pause_reason}` while keeping all existing fields unchanged

## What's new in v2.2 (2026-12-16)

- **Always-on sharing** - the share server stays up when you leave the page, go home, or lock the screen; turn the switch off to stop
- **Remembered pairing** - paired devices keep their tokens across share restarts and app restarts (`files/share_paired.json`); "Clear pairings" revokes all of them
- **Hot-reload whitelist** - replacing the face/voice whitelist files takes effect without restarting the app
- **Structured results** - `/api/v1/ai`, `/api/v1/ai/recent` and local events now include `faceScore` (0-1, `null` when no face); counts and names come from structured state instead of parsing Chinese labels
- **Status push & retry** - sharing state is POSTed to `<push_url>/status` (on/off, re-sent every 30 s while on); result pushes to `/ai` retry up to 3 times (1 s, 2 s)

## What's new in v2.1 (2026-12-13)

- **Keeps working with the screen off** - sampling and recording continue while the display is dark
- **No-limit continuous recording** - one segment up to 12 hours, stops instantly on tap
- **Live view and recording at the same time** - no longer kick each other out
- **Redesigned home screen** - pick one of two capture modes (record everything / record on change), live streaming as a separate switch
## Prebuilt APKs

**Get them from the [Releases](https://github.com/m0hv1217/MU/releases) page** (binaries are no longer duplicated in the repo):

| File | For | Size |
|---|---|---|
| `mu-arm64-v8a.apk` | modern phones | 49.1 MB |
| `mu-armv7.apk` | older 32-bit ARM phones | 43.9 MB |
| `MU-v2.14-source.zip` | source code zip (tag `v2.14`) | ~1 MB |

The release also ships `SHA256SUMS.txt` (SHA-256) and `MD5SUMS.txt` (MD5).

Emulator builds (x86 / x86_64) and the universal APK (above GitHub's 100 MB per-file limit) are not shipped — run `./gradlew :app:assembleDebug` yourself.

### Verify the download (SHA-256)

| File | Size | SHA-256 |
|---|---|---|
| `mu-arm64-v8a.apk` | 51,439,439 bytes | `d3c78f89dffce005d890a63515bc573364c11746b9c0f5e5a6b54b5dde2a2372` |
| `mu-armv7.apk` | 46,031,339 bytes | `10776971838d9e7ab6e54a549b69d00b43c6242779064f7e34b47ce288c48307` |

```bash
shasum -a 256 mu-arm64-v8a.apk     # Linux / macOS
```
```powershell
Get-FileHash .\mu-arm64-v8a.apk -Algorithm SHA256   # Windows
```

See also [`releases/SHA256SUMS.txt`](releases/SHA256SUMS.txt).

## Models are NOT included

No model weights are shipped here — see [NOTICE.md](NOTICE.md)
(YOLOv8 is AGPL-3.0, InsightFace weights are non-commercial).
Drop `.onnx` files into the app's private `files/models/` directory; they are recognized by filename
(`yolo`, `det_`/`face`, `w600k`/`arcface`, `campplus`/`speaker`).

Everything except the AI analyzers works without any model.

## Desktop tools (`tools/`)

Pure standard-library Python: device discovery, status viewer, live frame grabber,
near-real-time audio monitor, incremental result listener, whitelist generators.

## Data locations

- Video: `Movies/目-MU/`, audio: `Recordings/目-MU/` on the phone
- Index, markers, outbox, models, whitelists: app-private `files/`
- Hive identity / trust / counter / node table / audit: app-private `files/hive/` (see Hive network above)

## License

Our own code is [MIT](LICENSE). Third-party components and models keep their own licenses —
see [NOTICE.md](NOTICE.md). Special thanks to **ONNX Runtime** (Microsoft, MIT),
**AndroidX / Jetpack Compose / CameraX** (Apache-2.0), **Ultralytics YOLOv8** (AGPL-3.0),
**InsightFace** (non-commercial) and **Alibaba 3D-Speaker** (Apache-2.0).

## Disclaimer

For your own devices. Recording other people may be regulated where you live — get consent and follow local law.

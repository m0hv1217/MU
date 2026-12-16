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
| `mu-arm64-v8a.apk` | modern phones | 48.1 MB |
| `mu-armv7.apk` | older 32-bit ARM phones | 42.9 MB |

Emulator builds (x86 / x86_64) and the universal APK (above GitHub's 100 MB per-file limit) are not shipped — run `./gradlew :app:assembleDebug` yourself.

### Verify the download (SHA-256)

| File | Size | SHA-256 |
|---|---|---|
| `mu-arm64-v8a.apk` | 50,411,757 bytes | `c958df467ac210a9336a890ac50a1ecdb8373c89709532844224566eaf7c1883` |
| `mu-armv7.apk` | 45,003,657 bytes | `0fb579c7bbe3316ba5dcd0a8c6d879b0d222879150c5953d9140e737c99aefa5` |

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

## License

Our own code is [MIT](LICENSE). Third-party components and models keep their own licenses —
see [NOTICE.md](NOTICE.md). Special thanks to **ONNX Runtime** (Microsoft, MIT),
**AndroidX / Jetpack Compose / CameraX** (Apache-2.0), **Ultralytics YOLOv8** (AGPL-3.0),
**InsightFace** (non-commercial) and **Alibaba 3D-Speaker** (Apache-2.0).

## Disclaimer

For your own devices. Recording other people may be regulated where you live — get consent and follow local law.

# 模型放这里（本仓库不包含模型）

因为许可证限制（见根目录 [NOTICE.md](../../NOTICE.md)），**仓库里不放任何模型文件**。
你要用「数人 / 认人 / 认声音」这些功能，得自己准备 `.onnx`，放到手机的：

```
/sdcard/Android/data/com.mumu.collector/files/models/
```

（没有 root 也能放：用应用内「分析中心 → 模型文件 → ＋ 选一个模型文件」导入最省事，
它会自动复制到应用私有目录 `files/models/`。）

## 文件名怎么起

程序**按文件名关键字**判断用途，名字里带上关键字即可：

| 文件名包含 | 会被当成 | 输出 |
|---|---|---|
| `yolo` | 人数检测（YOLOv8） | 「人 N 个」 |
| `det_` 或 `face` | 人脸检测（SCRFD） | 「脸 N 张」 |
| `w600k` / `arcface` / `embed` | 人脸特征（512 维） | 「认识：某某」 |
| `campplus` / `speaker` / `3dspeaker` | 声纹（CAM++ 192 维） | 「声音：某某」 |

例如：

```
files/models/yolov8n.onnx                        → 数人
files/models/det_500m.onnx                       → 数脸
files/models/w600k_mbf.onnx                      → 认人
files/models/3dspeaker_campplus.onnx             → 认声音
```

## 从哪来

| 模型 | 来源 | 许可证 | 注意 |
|---|---|---|---|
| YOLOv8n | [ultralytics](https://github.com/ultralytics/ultralytics) 导出 onnx | **AGPL-3.0** | 商用需购买授权；自用请遵守 AGPL |
| SCRFD `det_500m` | [InsightFace model zoo](https://github.com/deepinsight/insightface) | **仅限非商业研究** | 不可商用、不建议再分发 |
| ArcFace `w600k_mbf` | 同上 | **仅限非商业研究** | 同上 |
| CAM++ | [阿里 3D-Speaker](https://github.com/modelscope/3D-Speaker) | Apache-2.0 | 可自由使用，保留声明 |

导出 YOLOv8 的一个例子（需要 Python 环境装 ultralytics）：

```python
from ultralytics import YOLO
YOLO("yolov8n.pt").export(format="onnx", imgsz=640, opset=12, simplify=True)
```

## 没有模型会怎样

不影响主功能：守候、连续录制、即时录像、实时画面、实时声音、局域网共享、录像库管理**全部可用**。
只是分析项显示为空，记录里也不会出现「录到 N 人 / 认识：某某 / 声音：某某」。

## 白名单

"谁算认识"由电脑生成 JSON（`face_whitelist.json` / `voice_whitelist.json`），
用 `tools/工具-从录像生成人脸白名单.py`、`tools/工具-从录音生成声纹白名单.py` 制作，
放进应用的 `files/` 目录。白名单里存的是**特征向量**，属于个人信息，**不要提交到任何仓库**。

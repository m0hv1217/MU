# 第三方组件与来源声明 / Third-Party Notices

本仓库的自有代码采用 MIT 许可证。下面这些内容**不属于 MIT 范围**，各自保留原来的许可证。
本仓库**不包含任何模型权重文件**（`.onnx`），原因见第 3 节。

---

## 1. 代码依赖（构建时从 Maven 拉取，不随仓库分发）

| 组件 | 版本 | 许可证 | 说明 |
|---|---|---|---|
| **ONNX Runtime Android**（`com.microsoft.onnxruntime:onnxruntime-android`） | 1.20.0 | **MIT** | 在手机上执行 ONNX 模型；这是本项目唯一直接引用的推理引擎 |
| AndroidX Core KTX / Lifecycle / Activity Compose | 1.15.0 / 2.8.3 / 1.9.3 | Apache-2.0 | 安卓基础组件 |
| Jetpack Compose（BOM 2024.12.01：UI / Material3 / Tooling） | — | Apache-2.0 | 界面 |
| **CameraX**（core / camera2 / lifecycle / video / view） | 1.4.1 | Apache-2.0 | 相机预览、录像、图像分析、实时画面取帧 |
| DataStore Preferences | 1.1.1 | Apache-2.0 | 设置持久化 |
| JUnit | 4.13.2 | EPL-1.0 | 仅测试用（`testImplementation`） |
| Gradle / Gradle Wrapper | 9.6.0 | Apache-2.0 | 构建工具（wrapper 脚本随仓库提供） |
| Kotlin / AGP（`com.android.application`） | 2.0.21 / 8.7.3 | Apache-2.0 | 构建插件 |

> 你说"我们好像引用过一个 MIT 的仓库" —— 就是 **ONNX Runtime**（微软，MIT），手机上跑模型全靠它。

## 2. 内置协议 / 设计参考

| 来源 | 许可 | 用途 |
|---|---|---|
| [Android NSD / MdnsDiscovery](https://developer.android.com)（系统 API） | 系统 API | 未直接使用；多机发现最终采用自写 UDP 广播 |
| MediaMTX、RootEncoder、KDE Connect | MIT / Apache-2.0 / GPL-2.0 | **仅做过技术调研，未引入代码**。KDE Connect 是 GPL-2.0，只参考设计思路，未拷贝代码 |

## 3. 模型权重（**不随本仓库分发**）

模型体积大、许可证受限，请用户自行获取：

| 模型 | 用途 | 来源 | 许可证 | 能否随仓库分发 |
|---|---|---|---|---|
| YOLOv8n（`yolov8n.onnx`） | 数人 | [Ultralytics YOLOv8](https://github.com/ultralytics/ultralytics) | **AGPL-3.0** | ❌ 分发即触发 AGPL 传染性；商用需向 Ultralytics 购买许可 |
| SCRFD 人脸检测（`det_500m.onnx`） | 数脸 | [InsightFace model zoo](https://github.com/deepinsight/insightface) | **仅限非商业研究** | ❌ 公开仓库分发属于违反其条款 |
| ArcFace 人脸特征（`w600k_mbf.onnx`） | 认人 | 同上 | **仅限非商业研究** | ❌ 同上 |
| CAM++ 声纹（`3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx`） | 认声音 | [阿里 ModelScope 3D-Speaker](https://github.com/modelscope/3D-Speaker) | Apache-2.0 | ✅ 可以（需保留版权与许可声明） |

**InsightFace 的代码**是 MIT，但**其 model zoo 里的权重明确限定"仅限非商业研究用途"**——这是最容易被忽略的一条。

因此本项目的做法是：**代码 MIT、模型自备**。你在本地使用这些模型，等于你自己接受了它们各自的许可条款；
如果你要把本项目用于商业用途，**必须**替换掉 YOLOv8 与 InsightFace 的权重，或分别购买/取得授权。

## 4. 数据集 / 图片

仓库内的文档与代码**不包含**任何人脸照片、声纹样本或录像（测试资料已全部剔除）。
README 与文档中的示例只使用占位符（如 `192.168.x.x`、`<测试机>`）。

---

最后更新：2026-12-11

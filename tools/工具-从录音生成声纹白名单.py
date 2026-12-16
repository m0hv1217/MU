# -*- coding: utf-8 -*-
"""从一段录音（m4a/mp4）生成手机用的 voice_whitelist.json。

复刻手机端口径：解码到 16 kHz 单声道 → kaldi 风格 80 维 fbank（25ms/10ms、预加重 0.97、
hamming、512 FFT、80 mel、句级减均值）→ CAM++ → 192 维 L2 归一化。

用法：python make-voice-whitelist.py <音频或视频> <人名>
"""
import sys, os, json
import numpy as np
import av
import torch
import torchaudio
from torchaudio.compliance import kaldi
import onnxruntime as ort

# assistant 工程目录（放模型的地方）：用环境变量 ASSISTANT_HOME 指定
ASSISTANT = os.environ.get("ASSISTANT_HOME", r"<assistant工程目录>")
MODEL = os.path.join(ASSISTANT, "ASR", "models", "model_speaker", "3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx")
OUT = r"<工程目录>/.dsh-dev\models\voice_whitelist_live.json"

sess = ort.InferenceSession(MODEL, providers=["CPUExecutionProvider"])


def load_audio(path, target_sr=16000):
    """用 PyAV 解码（不依赖 ffmpeg 可执行文件），取第一条音频流。"""
    container = av.open(path)
    stream = next(s for s in container.streams if s.type == "audio")
    resampler = av.AudioResampler(format="s16", layout="mono", rate=target_sr)
    chunks = []
    for packet in container.demux(stream):
        for frame in packet.decode():
            for out in resampler.resample(frame):
                chunks.append(out.to_ndarray().reshape(-1))
    for out in resampler.resample(None):
        chunks.append(out.to_ndarray().reshape(-1))
    container.close()
    if not chunks:
        return None
    pcm = np.concatenate(chunks).astype(np.int16)
    return torch.from_numpy(pcm).float() / 32768.0


def fbank80(wav16):
    feats = kaldi.fbank(wav16.unsqueeze(0), num_mel_bins=80, sample_frequency=16000,
                        frame_length=25, frame_shift=10, dither=0.0,
                        window_type="hamming", use_energy=False)
    feats = feats - feats.mean(dim=0, keepdim=True)
    return feats.numpy().astype(np.float32)


def main():
    path, name = sys.argv[1], sys.argv[2]
    wav = load_audio(path)
    if wav is None or wav.numel() < 8000:
        print("这段音频太短或读不出来，换一段。")
        return 1
    duration = wav.numel() / 16000.0
    peak = float(wav.abs().max())
    rms = float(torch.sqrt((wav ** 2).mean()))
    print("解码成功：%.1f 秒 · 峰值 %.3f · RMS %.4f" % (duration, peak, rms))
    if rms < 0.005:
        print("声音太小（可能没说几句话），建议重新录一段更大的声音。")
    feats = fbank80(wav)
    out = sess.run(None, {"x": feats[None, ...]})[0][0]
    norm = np.linalg.norm(out)
    emb = out / norm if norm > 0 else out
    data = [{"name": name, "embedding": [round(float(v), 6) for v in emb]}]
    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    with open(OUT, "w", encoding="utf-8") as handle:
        json.dump(data, handle, ensure_ascii=False)
    print("已写出声纹白名单：", OUT, os.path.getsize(OUT), "字节")
    return 0


if __name__ == "__main__":
    sys.exit(main())

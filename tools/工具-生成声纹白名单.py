# 用电脑上的语音样本生成手机声纹白名单（名字 + 192 维特征）
# 用法：
#   1. 把 模型_声纹_CAM++_campplus.onnx 放在本文件同目录
#   2. 建一个「声音样本」文件夹，按人名建子文件夹放 wav/mp3（每人 3~10 句、每句 >1 秒最好）
#   3. 运行：python 工具-生成声纹白名单.py
#   4. 生成的 voice_whitelist.json 放进手机（见说明书「声纹」一节）
import os, sys, json, glob
import numpy as np

try:
    import torch, torchaudio
    from torchaudio.compliance import kaldi
except ImportError:
    print("需要 torch 与 torchaudio（在 env-ai 这类环境里跑）。"); sys.exit(1)
try:
    import onnxruntime as ort
except ImportError:
    print("需要 onnxruntime。"); sys.exit(1)

BASE = os.path.dirname(os.path.abspath(__file__))
MODEL = os.path.join(BASE, "模型_声纹_CAM++_campplus.onnx")
SAMPLES = os.path.join(BASE, "声音样本")
OUT = os.path.join(BASE, "voice_whitelist.json")
SR = 16000
MIN_SEC = 0.5

def fbank80(wav16):
    feats = kaldi.fbank(wav16.unsqueeze(0), num_mel_bins=80, sample_frequency=SR,
                        frame_length=25, frame_shift=10, dither=0.0,
                        window_type="hamming", use_energy=False)
    feats = feats - feats.mean(dim=0, keepdim=True)
    return feats.numpy().astype(np.float32)

def embed(sess, path):
    wav, sr = torchaudio.load(path)
    if wav.shape[0] > 1:
        wav = wav.mean(dim=0, keepdim=True)
    if sr != SR:
        wav = torchaudio.functional.resample(wav, sr, SR)
    wav = wav.squeeze(0)
    if wav.numel() < MIN_SEC * SR:
        return None
    f = fbank80(wav)
    out = sess.run(None, {"x": f[None, ...]})[0][0]
    n = np.linalg.norm(out)
    return out / n if n > 0 else None

def main():
    if not os.path.exists(MODEL):
        print("缺模型：", MODEL); return
    if not os.path.isdir(SAMPLES):
        print("没有「声音样本」文件夹。请按人名建子文件夹放语音，例如 声音样本/张三/*.wav"); return
    sess = ort.InferenceSession(MODEL, providers=["CPUExecutionProvider"])
    people = []
    for person in sorted(os.listdir(SAMPLES)):
        pdir = os.path.join(SAMPLES, person)
        if not os.path.isdir(pdir):
            continue
        embs = []
        for f in sorted(glob.glob(os.path.join(pdir, "*"))):
            if not f.lower().endswith((".wav", ".mp3", ".m4a", ".flac")):
                continue
            e = embed(sess, f)
            if e is None:
                print(f"  {person}/{os.path.basename(f)}：太短或读不出来，跳过")
                continue
            embs.append(e)
            print(f"  {person}/{os.path.basename(f)}：已提取")
        if not embs:
            print(f"{person}：没有可用样本，跳过"); continue
        mean = np.mean(np.stack(embs), axis=0)
        mean = mean / np.linalg.norm(mean)
        people.append({"name": person, "embedding": [round(float(v), 6) for v in mean]})
        print(f"{person}：用 {len(embs)} 段音频合成一条特征")
    if not people:
        print("没有生成任何白名单。"); return
    with open(OUT, "w", encoding="utf-8") as fp:
        json.dump(people, fp, ensure_ascii=False, indent=1)
    print(f"\n已生成 {OUT}：{len(people)} 人")
    for i in range(len(people)):
        for j in range(i + 1, len(people)):
            a = np.array(people[i]["embedding"]); b = np.array(people[j]["embedding"])
            cos = float(np.dot(a, b))
            flag = "（太像了，可能弄混）" if cos > 0.7 else ""
            print(f"  {people[i]['name']} vs {people[j]['name']} 相似度 {cos:.3f}{flag}")

if __name__ == "__main__":
    main()

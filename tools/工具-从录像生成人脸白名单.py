# -*- coding: utf-8 -*-
"""从一段 mp4 里挑出"最大最清晰的一张脸"，生成手机用的 face_whitelist.json。

复刻手机端口径：SCRFD(det_500m) 检测 → 取最大脸 → 112×112 → ArcFace(w600k_mbf) 512 维 → L2 归一化。
用法：python make-face-whitelist.py <video.mp4> <人名>
"""
import sys, os, json
import numpy as np
import cv2
import onnxruntime as ort

# assistant 工程目录（放模型的地方）：用环境变量 ASSISTANT_HOME 指定
ASSISTANT = os.environ.get("ASSISTANT_HOME", r"<assistant工程目录>")
DET = os.path.join(ASSISTANT, "CV", "models", "cheetah_s", "det_500m.onnx")
REC = os.path.join(ASSISTANT, "CV", "models", "cheetah_s", "w600k_mbf.onnx")
OUT = r"<工程目录>/.dsh-dev\models\face_whitelist_live.json"

det = ort.InferenceSession(DET, providers=["CPUExecutionProvider"])
rec = ort.InferenceSession(REC, providers=["CPUExecutionProvider"])


def letterbox(img, size=640):
    h, w = img.shape[:2]
    scale = size / max(h, w)
    nh, nw = int(round(h * scale)), int(round(w * scale))
    resized = cv2.resize(img, (nw, nh))
    canvas = np.full((size, size, 3), 114, dtype=np.uint8)
    top, left = (size - nh) // 2, (size - nw) // 2
    canvas[top:top + nh, left:left + nw] = resized
    return canvas, scale, left, top


def detect(img):
    canvas, scale, left, top = letterbox(img)
    blob = canvas[:, :, ::-1].astype(np.float32)
    blob = (blob - 127.5) / 128.0
    blob = np.transpose(blob, (2, 0, 1))[None, ...]
    outs = det.run(None, {"input.1": blob})
    # 输出按列数区分：1=分数，4=框，10=关键点；按行数反推步长
    faces = []
    for out in outs:
        arr = out[0] if out.ndim == 3 else out
        if arr.ndim != 2:
            continue
        rows, cols = arr.shape
        if cols == 1:
            scores = arr[:, 0]
            continue
        if cols == 4:
            boxes = arr
            continue
        if cols == 10:
            continue
    # 简化：直接用第一个 1 列输出和 4 列输出配对（SCRFD 每个 stride 一对）
    pairs = []
    scores_list, boxes_list = [], []
    for out in outs:
        arr = out[0] if out.ndim == 3 else out
        if arr.ndim != 2:
            continue
        rows, cols = arr.shape
        if cols == 1:
            scores_list.append(arr[:, 0])
            strides = 640 // int(round(np.sqrt(rows / 2)))
        elif cols == 4:
            boxes_list.append((arr, strides))
    for scores, (arr, stride) in zip(scores_list, boxes_list):
        keep = scores >= 0.5
        if not keep.any():
            continue
        for box, score in zip(arr[keep], scores[keep]):
            cx, cy, bw, bh = box
            x1 = (cx - bw / 2) * stride
            y1 = (cy - bh / 2) * stride
            x2 = (cx + bw / 2) * stride
            y2 = (cy + bh / 2) * stride
            # 反 letterbox
            x1 = (x1 - left) / scale
            x2 = (x2 - left) / scale
            y1 = (y1 - top) / scale
            y2 = (y2 - top) / scale
            faces.append((float(score), x1, y1, x2, y2))
    return faces


def nms(faces, iou_thr=0.4):
    if not faces:
        return []
    boxes = np.array([[f[1], f[2], f[3], f[4]] for f in faces], dtype=np.float32)
    scores = np.array([f[0] for f in faces], dtype=np.float32)
    order = scores.argsort()[::-1]
    keep = []
    while order.size > 0:
        i = order[0]
        keep.append(i)
        xx1 = np.maximum(boxes[i, 0], boxes[order[1:], 0])
        yy1 = np.maximum(boxes[i, 1], boxes[order[1:], 1])
        xx2 = np.minimum(boxes[i, 2], boxes[order[1:], 2])
        yy2 = np.minimum(boxes[i, 3], boxes[order[1:], 3])
        w = np.maximum(0.0, xx2 - xx1)
        h = np.maximum(0.0, yy2 - yy1)
        inter = w * h
        area_i = (boxes[i, 2] - boxes[i, 0]) * (boxes[i, 3] - boxes[i, 1])
        area_o = (boxes[order[1:], 2] - boxes[order[1:], 0]) * (boxes[order[1:], 3] - boxes[order[1:], 1])
        iou = inter / (area_i + area_o - inter + 1e-6)
        inds = np.where(iou <= iou_thr)[0]
        order = order[inds + 1]
    return [faces[i] for i in keep]


def embed(img, box):
    _, x1, y1, x2, y2 = box
    h, w = img.shape[:2]
    x1 = max(0, min(w - 1, int(x1))); x2 = max(1, min(w, int(x2)))
    y1 = max(0, min(h - 1, int(y1))); y2 = max(1, min(h, int(y2)))
    crop = img[y1:y2, x1:x2]
    if crop.size == 0:
        return None
    crop = cv2.resize(crop, (112, 112))
    blob = crop[:, :, ::-1].astype(np.float32)
    blob = (blob - 127.5) / 127.5
    blob = np.transpose(blob, (2, 0, 1))[None, ...]
    out = rec.run(None, {rec.get_inputs()[0].name: blob})[0][0]
    norm = np.linalg.norm(out)
    return out / norm if norm > 0 else None


def main():
    video, name = sys.argv[1], sys.argv[2]
    cap = cv2.VideoCapture(video)
    best = None   # (face_width, score, embedding)
    index = 0
    while True:
        ok, frame = cap.read()
        if not ok:
            break
        index += 1
        if index % 5 != 0:      # 每 5 帧看一次，够快
            continue
        faces = nms(detect(frame))
        if not faces:
            continue
        face = max(faces, key=lambda f: (f[3] - f[1]) * (f[4] - f[2]))
        width = face[3] - face[1]
        if best is None or width > best[0] + 2:
            embedding = embed(frame, face)
            if embedding is not None:
                best = (width, face[0], embedding)
    cap.release()
    if best is None:
        print("这段视频里没检出脸，换一段更清楚的（人或手机近一点、光线亮一点）。")
        return 1
    print("挑到的最大脸：宽 %.0f 像素，检测分 %.2f" % (best[0], best[1]))
    data = [{"name": name, "embedding": [round(float(v), 6) for v in best[2]]}]
    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    with open(OUT, "w", encoding="utf-8") as handle:
        json.dump(data, handle, ensure_ascii=False)
    print("已写出白名单：", OUT, os.path.getsize(OUT), "字节")
    return 0


if __name__ == "__main__":
    sys.exit(main())

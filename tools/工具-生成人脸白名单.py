# 用电脑上的人脸照片生成手机白名单（名字 + 512 维特征）
# 用法：
#   1. 把这个文件夹里的 det_500m.onnx / w600k_mbf.onnx 放在同一目录
#   2. 准备照片：子文件夹名就是人名，例如  照片/张三/*.jpg、照片/李四/*.jpg
#   3. 运行：python 生成人脸白名单.py
#   4. 生成的 face_whitelist.json 复制到手机（见说明书「人脸白名单」一节）
import os, sys, json, glob
import numpy as np
import cv2
import onnxruntime as ort

BASE = os.path.dirname(os.path.abspath(__file__))
DET = os.path.join(BASE, "模型_人脸检测_det_500m.onnx")
REC = os.path.join(BASE, "模型_人脸特征_w600k_mbf.onnx")
PHOTOS = os.path.join(BASE, "照片")
OUT = os.path.join(BASE, "face_whitelist.json")
THRESHOLD = 0.5

def load():
    det = ort.InferenceSession(DET, providers=["CPUExecutionProvider"])
    rec = ort.InferenceSession(REC, providers=["CPUExecutionProvider"])
    return det, rec

def detect(det, img):
    size = 640
    h, w = img.shape[:2]
    s = min(size / w, size / h)
    nw, nh = int(w * s), int(h * s)
    canvas = np.zeros((size, size, 3), np.uint8)
    canvas[:nh, :nw] = cv2.resize(img, (nw, nh))
    blob = cv2.dnn.blobFromImage(canvas, 1.0 / 128, (size, size), (127.5, 127.5, 127.5), swapRB=True)
    outs = det.run(None, {det.get_inputs()[0].name: blob})
    scores, boxes = {}, {}
    for o in outs:
        o = np.asarray(o)
        rows, cols = o.shape
        stride = int(round(size / np.sqrt(rows / 2)))
        if cols == 1:
            scores[stride] = o[:, 0]
        elif cols == 4:
            boxes[stride] = o
    best = None
    for stride, sc in scores.items():
        bb = boxes[stride]
        grid = size // stride
        for i in np.where(sc >= 0.5)[0]:
            cx, cy = (i % grid) * stride, (i // grid) * stride
            d = bb[i] * stride
            b = [cx - d[0], cy - d[1], cx + d[2], cy + d[3], float(sc[i])]
            if best is None or b[4] > best[4]:
                best = b
    return best, canvas

def embed(rec, canvas, box):
    x1, y1, x2, y2 = [int(max(0, v)) for v in box[:4]]
    crop = canvas[y1:y2, x1:x2]
    if crop.size == 0 or crop.shape[0] < 12 or crop.shape[1] < 12:
        return None
    face = cv2.resize(crop, (112, 112))
    blob = cv2.dnn.blobFromImage(face, 1.0 / 128, (112, 112), (127.5, 127.5, 127.5), swapRB=True)
    e = rec.run(None, {rec.get_inputs()[0].name: blob})[0][0]
    n = np.linalg.norm(e)
    return e / n if n > 0 else None

def main():
    det, rec = load()
    if not os.path.isdir(PHOTOS):
        print("没有找到「照片」文件夹，请在脚本旁边建一个，里面按人名建子文件夹放照片。")
        return
    people = []
    for person in sorted(os.listdir(PHOTOS)):
        pdir = os.path.join(PHOTOS, person)
        if not os.path.isdir(pdir):
            continue
        embs = []
        for f in glob.glob(os.path.join(pdir, "*")):
            if not f.lower().endswith((".jpg", ".jpeg", ".png", ".bmp", ".webp")):
                continue
            img = cv2.imread(f)
            if img is None:
                continue
            box, canvas = detect(det, img)
            if box is None:
                print(f"  {person}/{os.path.basename(f)}：没检到脸，跳过")
                continue
            e = embed(rec, canvas, box)
            if e is not None:
                embs.append(e)
                print(f"  {person}/{os.path.basename(f)}：特征已提取（{round(box[4],2)}）")
        if not embs:
            print(f"{person}：没有可用照片，跳过")
            continue
        mean = np.mean(np.stack(embs), axis=0)
        mean = mean / np.linalg.norm(mean)
        people.append({"name": person, "embedding": [round(float(v), 6) for v in mean]})
        print(f"{person}：用 {len(embs)} 张照片合成一条特征")

    if not people:
        print("没有生成任何白名单。")
        return
    with open(OUT, "w", encoding="utf-8") as fp:
        json.dump(people, fp, ensure_ascii=False, indent=1)
    print(f"\n已生成 {OUT}：{len(people)} 人")
    print("把这个文件放到手机的应用私有目录 files/ 下（或用说明书里的导入方式）。")
    # 自检：同一人不同条目之间不该重复
    for i in range(len(people)):
        for j in range(i + 1, len(people)):
            a = np.array(people[i]["embedding"]); b = np.array(people[j]["embedding"])
            cos = float(np.dot(a, b))
            print(f"  {people[i]['name']} vs {people[j]['name']} 相似度 {cos:.3f}" + ("（太像了，可能重名/弄混）" if cos > 0.6 else ""))

if __name__ == "__main__":
    main()

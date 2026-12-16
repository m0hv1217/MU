# -*- coding: utf-8 -*-
"""把手机导出的白名单（mu-whitelist-v1）导入 assistant 的声纹库。

手机侧：分析中心 →「白名单」→「导出（assistant 兼容）」
       文件在 /sdcard/Android/data/com.mumu.collector/files/导出/白名单导出_*.json
这个脚本：读该 JSON → 声纹写进 assistant 的 speakers.db + embeddings/*.npy
       → 人脸另存一份 JSON（assistant 的 CV 人脸库格式不同，先留原件）

用法：
    python 工具-导入白名单到assistant.py <导出的json>            # 导入
    python 工具-导入白名单到assistant.py <导出的json> --dry-run  # 只看会做什么
    python 工具-导入白名单到assistant.py <导出的json> --only 合成甲
"""
import argparse
import json
import os
import sqlite3
import sys
import time

import numpy as np

# assistant 工程目录：用环境变量 ASSISTANT_HOME 指定
ASSISTANT = os.environ.get("ASSISTANT_HOME", r"<assistant工程目录>")
SPEAKER_DIR = os.path.join(ASSISTANT, "data", "asr_data", "persistent", "speaker")
DB = os.path.join(SPEAKER_DIR, "speakers.db")
EMB_DIR = os.path.join(SPEAKER_DIR, "embeddings")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("json_path")
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--only", default=None, help="只导入某个名字")
    args = parser.parse_args()

    if not os.path.exists(args.json_path):
        print("找不到文件：", args.json_path)
        return 1
    with open(args.json_path, "r", encoding="utf-8") as handle:
        data = json.load(handle)
    if data.get("format") != "mu-whitelist-v1":
        print("格式不认：", data.get("format"), "（需要 mu-whitelist-v1）")
        return 1

    voices = data.get("voices") or []
    faces = data.get("faces") or []
    print("文件里：声纹 %d 人、人脸 %d 人" % (len(voices), len(faces)))

    if not os.path.exists(DB):
        print("找不到 assistant 的声纹库：", DB)
        return 1
    os.makedirs(EMB_DIR, exist_ok=True)

    con = sqlite3.connect(DB)
    cur = con.cursor()
    cols = [c[1] for c in cur.execute("PRAGMA table_info(speakers)")]
    print("speakers 列：", cols)

    imported = 0
    for entry in voices:
        name = (entry.get("name") or "").strip()
        vector = entry.get("embedding") or []
        if not name or not vector:
            continue
        if args.only and name != args.only:
            continue
        arr = np.asarray(vector, dtype=np.float32).reshape(-1)
        norm = float(np.linalg.norm(arr))
        if norm > 0:
            arr = arr / norm
        exists = cur.execute("select count(*) from speakers where name=?", (name,)).fetchone()[0]
        if exists:
            print("  已存在，跳过：", name)
            continue
        print("  导入 %s（%d 维）" % (name, arr.size))
        if args.dry_run:
            imported += 1
            continue
        cur.execute(
            "insert into speakers (name, gender, age, created_at, emb_path, num_samples) values (?,?,?,?,?,?)",
            (name, entry.get("gender", "?"), int(entry.get("age") or 0),
             int(time.time()), "", int(entry.get("num_samples") or 1))
        )
        speaker_id = cur.lastrowid
        npy_name = "spk_%04d.npy" % speaker_id
        npy_path = os.path.join(EMB_DIR, npy_name)
        np.save(npy_path, arr)
        cur.execute("update speakers set emb_path=? where id=?", (npy_name, speaker_id))
        imported += 1
    con.commit()
    total = cur.execute("select count(*) from speakers").fetchone()[0]
    con.close()

    if faces:
        side = os.path.join(SPEAKER_DIR, "faces_from_mu.json")
        with open(side, "w", encoding="utf-8") as handle:
            json.dump(faces, handle, ensure_ascii=False)
        print("人脸（%d 人）另存为：%s（assistant 的人脸库格式不同，先留原件）" % (len(faces), side))

    print("完成：本次导入 %d 人，库里现在共 %d 人%s" % (imported, total, "（dry-run，未写库）" if args.dry_run else ""))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

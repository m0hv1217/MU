# -*- coding: utf-8 -*-
"""把 assistant 里已登记的声纹，转成手机端用的 voice_whitelist.json。

assistant 的声纹库：data/asr_data/persistent/speaker/speakers.db（SQLite）+ embeddings/*.npy
手机端格式：[{"name": "...", "embedding": [192 个 float]}]

用法：
    python convert-assistant-voiceprints.py            # 列出并转换全部
    python convert-assistant-voiceprints.py --list     # 只列出
"""
import argparse
import json
import os
import sqlite3
import numpy as np

# assistant 工程目录：用环境变量 ASSISTANT_HOME 指定
ASSISTANT = os.environ.get("ASSISTANT_HOME", r"<assistant工程目录>")
DB = os.path.join(ASSISTANT, "data", "asr_data", "persistent", "speaker", "speakers.db")
OUT = r"<工程目录>/.dsh-dev\models\voice_whitelist_assistant.json"


def load_rows(db_path):
    con = sqlite3.connect(db_path)
    con.row_factory = sqlite3.Row
    cur = con.cursor()
    tables = [r[0] for r in cur.execute("select name from sqlite_master where type='table'")]
    rows = []
    for table in tables:
        try:
            data = cur.execute("select * from %s" % table).fetchall()
        except Exception:
            continue
        if data:
            print("表 %s：%d 条，字段 %s" % (table, len(data), list(data[0].keys())))
            rows.extend([dict(r) for r in data])
    con.close()
    return rows


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--list", action="store_true")
    parser.add_argument("--db", default=DB)
    parser.add_argument("--out", default=OUT)
    args = parser.parse_args()

    if not os.path.exists(args.db):
        print("找不到 assistant 的声纹库：", args.db)
        return 1
    rows = load_rows(args.db)
    if not rows:
        print("库里没有任何声纹记录（可能还没登记过）。")
        return 1

    base = os.path.dirname(args.db)
    entries = []
    for row in rows:
        name = row.get("name") or row.get("speaker") or "未知"
        emb_path = row.get("emb_path") or row.get("path") or row.get("embedding_path")
        emb = None
        if emb_path:
            candidate = emb_path if os.path.isabs(emb_path) else os.path.join(base, emb_path)
            if os.path.exists(candidate):
                emb = np.load(candidate) if candidate.endswith(".npy") else None
                if emb is None:
                    with open(candidate, "rb") as handle:
                        emb = np.frombuffer(handle.read(), dtype=np.float32)
        if emb is None:
            # 有些版本把向量直接存 blob 列
            for key, value in row.items():
                if isinstance(value, (bytes, bytearray)) and len(value) in (192 * 4, 512 * 4):
                    emb = np.frombuffer(value, dtype=np.float32)
                    break
        if emb is None:
            print("  跳过 %s：找不到特征向量" % name)
            continue
        emb = np.asarray(emb, dtype=np.float32).reshape(-1)
        norm = float(np.linalg.norm(emb))
        if norm > 0:
            emb = emb / norm
        print("  %s：%d 维，L2=%.3f %s" % (name, emb.size, norm, row.get("gender", "")))
        entries.append({"name": name, "embedding": [round(float(v), 6) for v in emb]})

    if args.list:
        return 0
    if not entries:
        print("没有可转换的条目。")
        return 1
    os.makedirs(os.path.dirname(args.out), exist_ok=True)
    with open(args.out, "w", encoding="utf-8") as handle:
        json.dump(entries, handle, ensure_ascii=False)
    print("已写出：%s（%d 人，%d 字节）" % (args.out, len(entries), os.path.getsize(args.out)))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""目-MU · 监听识别结果（电脑侧，Windows / macOS / Linux）

作用：手机每录完一条，手机把这一条的识别结论（人数/脸数/名字/声纹）记进"发件箱"；
这个小工具按游标增量取走，打印出来并追加到本目录的「识别结果.jsonl」，
方便 assistant 或别的程序直接读这份文件。

用法：
    python 工具-监听识别结果.py                 # 一直监听（Ctrl+C 退出）
    python 工具-监听识别结果.py --once          # 只取一次就退出
    python 工具-监听识别结果.py --interval 1    # 每 1 秒问一次（默认 2 秒）
    python 工具-监听识别结果.py --address http://192.168.x.x:8899 --code 123456
    python 工具-监听识别结果.py --out D:/某处/识别结果.jsonl

第一次运行会问一次手机地址与配对码，之后记在同目录「手机地址.txt」和「配对码.txt」。
只用标准库；配对码在手机「互联」页，每次开共享会变。
"""

import argparse
import json
import os
import sys
import time
import urllib.parse
import urllib.request

CONFIG_ADDR = "手机地址.txt"
CONFIG_CODE = "配对码.txt"
CONFIG_CURSOR = "游标.txt"
DEFAULT_OUT = "识别结果.jsonl"

if os.name == "nt":
    try:
        os.system("chcp 65001 >nul")
    except Exception:
        pass
if hasattr(sys.stdout, "reconfigure"):
    try:
        sys.stdout.reconfigure(encoding="utf-8")
    except Exception:
        pass

BASE = os.path.dirname(os.path.abspath(__file__))


def read_text(name):
    path = os.path.join(BASE, name)
    if not os.path.exists(path):
        return None
    try:
        # utf-8-sig：吃掉记事本/PowerShell 写入时带的 BOM，否则地址会多一个看不见的字符
        with open(path, "r", encoding="utf-8-sig") as handle:
            for line in handle:
                line = line.strip().strip("\ufeff")
                if line:
                    return line
    except Exception as error:
        print("读取 %s 失败：%s: %s" % (name, type(error).__name__, error))
    return None


def write_text(name, value):
    try:
        with open(os.path.join(BASE, name), "w", encoding="utf-8") as handle:
            handle.write(value + "\n")
    except Exception as error:
        print("写入 %s 失败：%s: %s" % (name, type(error).__name__, error))


def normalize(address):
    address = address.strip()
    if not address.startswith("http://") and not address.startswith("https://"):
        address = "http://" + address
    return address.rstrip("/")


def fetch(url, timeout=8):
    request = urllib.request.Request(url, headers={"Accept": "application/json"})
    with urllib.request.urlopen(request, timeout=timeout) as response:
        return json.loads(response.read().decode("utf-8"))


def describe(item):
    kind = "录音" if item.get("kind") == "audio" else "录像"
    seconds = (item.get("durationMs") or 0) / 1000.0
    parts = ["%s %s %.1f 秒" % (time.strftime("%H:%M:%S", time.localtime((item.get("time") or 0) / 1000.0)), kind, seconds)]
    if item.get("personCount") is not None:
        parts.append("人 %s 个" % item.get("personCount"))
    if item.get("faceCount") is not None:
        parts.append("脸 %s 张" % item.get("faceCount"))
    if item.get("faceName"):
        parts.append("认识：%s" % item.get("faceName"))
    if item.get("speakerName"):
        parts.append("声音：%s" % item.get("speakerName"))
    if item.get("aiLabel"):
        parts.append("画面：%s" % item.get("aiLabel"))
    return " · ".join(parts)


def poll(address, code, since):
    url = "%s/api/v1/ai/recent?code=%s&since=%s" % (
        address, urllib.parse.quote(str(code)), since)
    data = fetch(url)
    latest = data.get("latest") or since
    items = data.get("items") or []
    return latest, items


def main():
    parser = argparse.ArgumentParser(description="增量取走目-MU 手机上的识别结果")
    parser.add_argument("--address")
    parser.add_argument("--code")
    parser.add_argument("--interval", type=float, default=2.0)
    parser.add_argument("--once", action="store_true")
    parser.add_argument("--out", default=None)
    args = parser.parse_args()

    address = args.address or read_text(CONFIG_ADDR)
    if not address:
        print("第一次使用，请填一次手机的共享地址（在手机「互联」页能看到）。")
        address = input("手机地址> ").strip()
        if not address:
            print("没填地址，退出。")
            return 1
        write_text(CONFIG_ADDR, address)
    address = normalize(address)

    code = args.code or read_text(CONFIG_CODE)
    if not code:
        print("请输入手机「互联」页显示的 6 位配对码（每次开共享会变）。")
        code = input("配对码> ").strip()
        if not code:
            print("没填配对码，退出。")
            return 1
        write_text(CONFIG_CODE, code)

    out_path = args.out or os.path.join(BASE, DEFAULT_OUT)
    # 游标落盘：重开这个工具时不会把已经取过的结果再打印一遍
    since = 0
    saved_cursor = read_text(CONFIG_CURSOR)
    if saved_cursor and saved_cursor.isdigit():
        since = int(saved_cursor)
    printed_header = False
    print("")
    print("开始监听：%s（结果写入 %s，从第 %s 条之后开始）" % (address, out_path, since))
    print("提示：手机要开着「共享」并保持值守；关了共享会读不到。")
    print("")

    try:
        while True:
            try:
                latest, items = poll(address, code, since)
            except urllib.error.HTTPError as error:
                if error.code == 401:
                    print("配对码不对或已失效（共享关掉重开会换新码）。")
                    return 1
                print("手机回了错误码 %s。" % error.code)
                time.sleep(args.interval)
                continue
            except Exception as error:
                print("暂时读不到（%s: %s），5 秒后重试…" % (type(error).__name__, error))
                time.sleep(5)
                continue

            if items:
                with open(out_path, "a", encoding="utf-8") as sink:
                    for item in items:
                        line = describe(item)
                        print("  " + line)
                        sink.write(json.dumps(item, ensure_ascii=False) + "\n")
                since = latest
                write_text(CONFIG_CURSOR, str(since))
            elif not printed_header:
                if args.once:
                    print("  目前没有新结果（手机还没录满一条，或刚开共享）。")
                printed_header = True

            if args.once:
                return 0
            time.sleep(args.interval)
    except KeyboardInterrupt:
        print("")
        print("已停止监听。累计取到的最新序号：%s" % since)
    return 0


if __name__ == "__main__":
    import urllib.error  # 放在这里，保持启动轻量
    sys.exit(main())

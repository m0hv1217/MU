#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""目-MU · 看画面（电脑侧，Windows / macOS / Linux）

把手机共享页的"实时画面"当成一路画面读下来：
  --once    取一帧存成 画面_最新.jpg（用来快速确认能不能看）
  持续模式  连手机的快照流，逐帧落盘（每 N 帧覆盖一次 画面_最新.jpg），统计帧率

用法：
    python 工具-看画面.py --once
    python 工具-看画面.py                      # 持续收帧，Ctrl+C 退出
    python 工具-看画面.py --code 123456        # 直接给配对码（不给会问）
    python 工具-看画面.py --out D:/某处/画面_最新.jpg

前提：手机 App 里打开「实时查看」（监控直播），否则会返回 503。
只用标准库。
"""

import argparse
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

CONFIG_ADDR = "手机地址.txt"
CONFIG_CODE = "配对码.txt"
DEFAULT_OUT = "画面_最新.jpg"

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
        with open(path, "r", encoding="utf-8-sig") as handle:   # utf-8-sig 吃掉 BOM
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
    except Exception:
        pass


def normalize(address):
    address = address.strip()
    if not address.startswith("http://") and not address.startswith("https://"):
        address = "http://" + address
    return address.rstrip("/")


def build_url(address, path, code):
    return "%s%s?code=%s" % (address, path, urllib.parse.quote(str(code)))


def fetch_still(address, code):
    url = build_url(address, "/api/v1/live.jpg", code)
    with urllib.request.urlopen(url, timeout=10) as response:
        return response.read()


def stream_frames(address, code, out_path, max_frames=0):
    """连 MJPEG 流，把每帧 JPEG 拆出来落盘。"""
    url = build_url(address, "/api/v1/live.mjpg", code)
    frames = 0
    started = time.time()
    buffer = b""
    with urllib.request.urlopen(url, timeout=15) as response:
        while True:
            chunk = response.read(4096)
            if not chunk:
                break
            buffer += chunk
            while True:
                start = buffer.find(b"\xff\xd8")        # JPEG 头
                end = buffer.find(b"\xff\xd9")          # JPEG 尾
                if start < 0 or end < 0 or end <= start:
                    break
                jpeg = buffer[start:end + 2]
                buffer = buffer[end + 2:]
                with open(out_path, "wb") as handle:
                    handle.write(jpeg)
                frames += 1
                elapsed = max(time.time() - started, 0.001)
                print("  收到第 %d 帧（%d 字节）· 平均 %.1f 帧/秒 · 已存 %s"
                      % (frames, len(jpeg), frames / elapsed, os.path.basename(out_path)))
                if max_frames and frames >= max_frames:
                    return frames
    return frames


def main():
    parser = argparse.ArgumentParser(description="读目-MU 手机的实时画面")
    parser.add_argument("--address")
    parser.add_argument("--code")
    parser.add_argument("--once", action="store_true")
    parser.add_argument("--frames", type=int, default=0, help="持续模式最多收多少帧（0=不限）")
    parser.add_argument("--out", default=None)
    args = parser.parse_args()

    address = args.address or read_text(CONFIG_ADDR)
    if not address:
        print("第一次使用，请填一次手机的共享地址（手机「互联」页能看到）。")
        address = input("手机地址> ").strip()
        if not address:
            print("没填地址，退出。")
            return 1
        write_text(CONFIG_ADDR, address)
    address = normalize(address)

    code = args.code or read_text(CONFIG_CODE)
    if not code:
        print("请输入手机「互联」页显示的 6 位配对码。")
        code = input("配对码> ").strip()
        if not code:
            print("没填配对码，退出。")
            return 1
        write_text(CONFIG_CODE, code)

    out_path = args.out or os.path.join(BASE, DEFAULT_OUT)

    if args.once:
        try:
            jpeg = fetch_still(address, code)
        except urllib.error.HTTPError as error:
            if error.code == 503:
                print("手机没在推画面：请先在 App 里打开「实时查看」。")
            elif error.code in (401, 403):
                print("配对码不对或已失效（共享关掉重开会换新码）。")
            else:
                print("手机回了错误码 %s。" % error.code)
            return 1
        except Exception as error:
            print("连不上（%s: %s）。检查：共享开了吗、同一个 Wi-Fi、地址对不对。"
                  % (type(error).__name__, error))
            return 1
        with open(out_path, "wb") as handle:
            handle.write(jpeg)
        print("已保存一帧：%s（%d 字节）" % (out_path, len(jpeg)))
        return 0

    print("")
    print("开始收画面（手机需开着「实时查看」）…按 Ctrl+C 结束")
    print("")
    try:
        frames = stream_frames(address, code, out_path, args.frames)
        print("共收到 %d 帧，最新一帧在 %s" % (frames, out_path))
    except KeyboardInterrupt:
        print("")
        print("已停止。最新一帧保留在 %s" % out_path)
    except urllib.error.HTTPError as error:
        if error.code == 503:
            print("手机没在推画面：请先在 App 里打开「实时查看」。")
        else:
            print("手机回了错误码 %s。" % error.code)
        return 1
    except Exception as error:
        print("中断（%s: %s）。" % (type(error).__name__, error))
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())

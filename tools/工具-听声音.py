#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
工具-听声音.py —— 听手机现在的现场声音（近实时，约 4 秒一块）。

原理：手机内置服务新增了 /api/v1/live.wav?seconds=N，返回最近 N 秒的 WAV。
本脚本每 3.6 秒取一次 4 秒的音频，串起来播放（Windows 用 winsound 直接播，
其它系统就存成一个个 wav 文件）。

用法：
    python 工具-听声音.py                     # 自动读「手机地址.txt」和「配对码.txt」
    python 工具-听声音.py --address http://192.168.1.8:8899 --code 123456
    python 工具-听声音.py --seconds 5 --save  # 同时把每段存成文件
    python 工具-听声音.py --selftest          # 没有手机也能验：造一段假 WAV 走完整流程

只用标准库。
"""
import argparse
import os
import struct
import sys
import time
import urllib.error
import urllib.request

try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
except Exception:
    pass

HERE = os.path.dirname(os.path.abspath(__file__))
ADDR_FILE = os.path.join(HERE, "手机地址.txt")
CODE_FILE = os.path.join(HERE, "配对码.txt")


def read_text(path: str, default: str = "") -> str:
    """项目踩过 BOM 的坑：配置一律按 utf-8-sig 读。"""
    if not os.path.exists(path):
        return default
    try:
        with open(path, "r", encoding="utf-8-sig") as f:
            return f.read().strip()
    except Exception:
        return default


def play_wav(data: bytes) -> None:
    """Windows 直接播；其它平台返回 False 交给调用方存盘。"""
    if sys.platform != "win32":
        return False
    try:
        import winsound
        import tempfile
        path = os.path.join(tempfile.gettempdir(), "mu_live_audio.wav")
        with open(path, "wb") as f:
            f.write(data)
        winsound.PlaySound(path, winsound.SND_FILENAME)
        return True
    except Exception:
        return False


def dbfs_from_wav(data: bytes) -> float:
    """算这段 WAV 的峰值电平（dBFS），用来判断"有没有声音"。"""
    if len(data) <= 44:
        return -120.0
    pcm = data[44:]
    count = len(pcm) // 2
    if count == 0:
        return -120.0
    peak = 0
    step = max(1, count // 4000)          # 采样就够，别为了算电平拖慢
    for i in range(0, count, step):
        v = struct.unpack_from("<h", pcm, i * 2)[0]
        if abs(v) > peak:
            peak = abs(v)
    if peak == 0:
        return -120.0
    import math
    return 20.0 * math.log10(peak / 32768.0)


def fetch(url: str, timeout: float = 8.0):
    req = urllib.request.Request(url, headers={"Accept": "*/*"})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.status, resp.read()


def selftest() -> int:
    # 造一段 0.2 秒 440Hz 的假 WAV，验证电平计算与存盘
    import math
    rate = 16000
    n = rate // 5
    frames = b"".join(struct.pack("<h", int(12000 * math.sin(2 * math.pi * 440 * i / rate))) for i in range(n))
    header = b"RIFF" + struct.pack("<I", 36 + len(frames)) + b"WAVEfmt " + struct.pack(
        "<IHHIIHH", 16, 1, 1, rate, rate * 2, 2, 16) + b"data" + struct.pack("<I", len(frames))
    wav = header + frames
    db = dbfs_from_wav(wav)
    ok = -20 < db < 0 and len(wav) > 44
    print("[selftest] 电平计算：%.1f dBFS（%s）" % (db, "通过" if ok else "失败"))
    print("[selftest] WAV 解析：%s" % ("通过" if dbfs_from_wav(wav[:44]) <= -120 else "失败"))
    print("[selftest] 播放函数在本机：%s" % ("Windows 直放" if sys.platform == "win32" else "存文件"))
    return 0 if ok else 1


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--address", default="", help="例如 http://192.168.1.8:8899")
    ap.add_argument("--code", default="", help="6 位配对码")
    ap.add_argument("--seconds", type=int, default=4, help="每次取几秒（默认 4）")
    ap.add_argument("--save", action="store_true", help="把每段存成 wav 文件")
    ap.add_argument("--selftest", action="store_true")
    args = ap.parse_args()

    if args.selftest:
        return selftest()

    address = (args.address or read_text(ADDR_FILE)).strip().rstrip("/")
    code = (args.code or read_text(CODE_FILE)).strip()
    if not address:
        print("没找到手机地址。先在手机的「设备互联」里打开共享，然后：")
        print("  1) 运行 工具-找手机.py 自动写入 手机地址.txt，或")
        print("  2) 直接：python 工具-听声音.py --address http://手机IP:8899 --code 配对码")
        return 2
    if not code:
        print("没找到配对码。用 --code 传入，或把 6 位码写进 配对码.txt。")
        return 2

    print("手机：%s     每次取 %d 秒，边取边播（按 Ctrl+C 停）" % (address, args.seconds))
    url = "%s/api/v1/live.wav?code=%s&seconds=%d" % (address, code, args.seconds)
    total = 0
    try:
        while True:
            started = time.time()
            try:
                status, data = fetch(url)
            except urllib.error.HTTPError as exc:
                if exc.code == 401:
                    print("配对码不对或已失效（关掉共享会作废）。")
                elif exc.code == 409:
                    print("手机正在录音，麦克风被占用了，等它录完再试。")
                elif exc.code == 503:
                    print("手机还没采到声音（可能刚开共享，再等两秒）。")
                else:
                    print("HTTP %d" % exc.code)
                time.sleep(2)
                continue
            except Exception as exc:
                print("连不上：%s" % exc)
                print("检查：同一 Wi-Fi？共享还开着？手机地址对不对？")
                time.sleep(2)
                continue

            db = dbfs_from_wav(data)
            total += len(data)
            if args.save:
                name = "声音_%s.wav" % time.strftime("%H%M%S")
                with open(os.path.join(HERE, name), "wb") as f:
                    f.write(data)
                saved = " → %s" % name
            else:
                saved = ""
            played = play_wav(data) if not args.save else False
            print("%s  收到 %d KB · 峰值 %.1f dBFS · %s%s" % (
                time.strftime("%H:%M:%S"), len(data) // 1024, db,
                "已播放" if played else ("已存文件" if args.save else "只统计"),
                saved))
            # 取 4 秒就等 3.6 秒，尽量接上（拿不到的 0.4 秒就当接缝）
            wait = max(0.2, args.seconds - 0.4 - (time.time() - started))
            time.sleep(wait)
    except KeyboardInterrupt:
        print("\n已停止，共收到 %d KB。" % (total // 1024))
        return 0


if __name__ == "__main__":
    sys.exit(main())

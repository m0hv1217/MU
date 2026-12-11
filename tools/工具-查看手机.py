#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""目-MU · 查看手机（电脑侧/跨平台，Windows / macOS / Linux 通用）

用法：
    python 工具-查看手机.py                  # 看手机状态（能提供什么、录了几条）
    python 工具-查看手机.py --ai 123456      # 顺便看一次"模型推理结果"（123456=手机上的配对码）
    python 工具-查看手机.py --address http://192.168.x.x:8899
    python 工具-查看手机.py --watch          # 每 2 秒刷新一次（配合 --ai 用）

第一次运行会问一次手机地址，之后记在同目录的「手机地址.txt」里。
只用 Python 标准库，不需要装任何东西。
"""

import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.request


CONFIG_NAME = "手机地址.txt"

# 终端里让中文正常显示（老版 Windows 控制台也能认）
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


def config_path():
    return os.path.join(os.path.dirname(os.path.abspath(__file__)), CONFIG_NAME)


def load_address():
    path = config_path()
    if os.path.exists(path):
        try:
            # utf-8-sig：兼容用记事本/旧版 PowerShell 保存时带的 BOM，否则地址前面会多一个不可见字符
            with open(path, "r", encoding="utf-8-sig") as handle:
                for line in handle:
                    line = line.strip().strip("\ufeff")
                    if line:
                        return line
        except Exception:
            pass
    return None


def save_address(address):
    try:
        with open(config_path(), "w", encoding="utf-8") as handle:
            handle.write(address + "\n")
    except Exception:
        pass


def normalize(address):
    address = address.strip()
    if not address.startswith("http://") and not address.startswith("https://"):
        address = "http://" + address
    return address.rstrip("/")


def fetch_json(url, timeout=8):
    request = urllib.request.Request(url, headers={"Accept": "application/json"})
    with urllib.request.urlopen(request, timeout=timeout) as response:
        return json.loads(response.read().decode("utf-8"))


def yes_no(value):
    return "有" if value else "没有"


def human_size(num):
    num = float(num or 0)
    if num <= 0:
        return "未知"
    if num >= 1024 ** 3:
        return "%.1f GB" % (num / 1024 ** 3)
    return "%.0f MB" % (num / 1024 ** 2)


PROVIDE_ZH = {
    "video": "录像",
    "audio": "录音",
    "personCount": "数人",
    "faceCount": "数脸",
    "faceName": "认人",
    "speakerPrint": "声纹特征",
    "speakerName": "认声音",
}

MODE_ZH = {"vision": "只看（不带声音）", "audio": "只听（不拍画面）", "both": "视听（画面 + 声音）"}


def print_status(address, data):
    caps = data.get("caps") or {}
    ai = caps.get("ai") or {}
    print("")
    print("=========== 手机状态 ===========")
    print("设备        : %s   （编号 %s）" % (data.get("name", "?"), data.get("id", "?")))
    if ai:
        print("采集模式    : %s" % MODE_ZH.get(ai.get("captureMode"), ai.get("captureMode", "?")))
        print("智能分析    : %s" % ("开" if ai.get("aiEnabled") else "关"))
        models = ai.get("models") or {}
        print("模型        : 人数 %s · 人脸 %s · 声纹 %s" % (
            yes_no(models.get("yolo")), yes_no(models.get("face")), yes_no(models.get("voiceprint"))))
        white = ai.get("whitelist") or {}
        print("白名单      : 人脸 %s 人 · 声音 %s 人" % (white.get("faces", 0), white.get("voices", 0)))
        provides = "、".join(PROVIDE_ZH.get(item, item) for item in (ai.get("provides") or [])) or "（无）"
        print("能提供      : %s" % provides)
        if ai.get("events") is not None:
            print("已有记录    : %s 条" % ai.get("events"))
    else:
        print("这台手机版本较旧，没有能力声明（升级到新版就能看到）。")

    storage = caps.get("storage") or {}
    if storage.get("freeBytes"):
        print("剩余空间    : %s" % human_size(storage.get("freeBytes")))
    resolutions = (caps.get("camera") or {}).get("resolutions") or []
    if resolutions:
        first = resolutions[0]
        print("摄像头档位  : %s 种（最大 %s×%s）" % (len(resolutions), first.get("w"), first.get("h")))
    print("网页共享    : %s" % address)
    print("================================")


def print_ai(address, code):
    url = "%s/api/v1/ai?code=%s" % (address, urllib.parse.quote(str(code)))
    data = fetch_json(url)
    summary = data.get("summary") or "（还未产生分析结论）"
    people = data.get("personCount")
    faces = data.get("faceCount")
    print("模型推理结果 : %s" % summary)
    print("  人数 %s · 人脸 %s · 认人 %s · 声纹 %s · 更新 %s" % (
        "—" if people is None else "%s 个" % people,
        "—" if faces is None else "%s 张" % faces,
        data.get("faceName") or "—",
        data.get("speakerName") or "—",
        data.get("updatedAt") or "—",
    ))


def main():
    parser = argparse.ArgumentParser(add_help=True, description="查看目-MU 手机的状态与推理结果")
    parser.add_argument("--address", help="手机共享地址，例如 http://192.168.x.x:8899")
    parser.add_argument("--ai", metavar="配对码", help="顺便读一次模型推理结果（需要手机共享页的 6 位配对码）")
    parser.add_argument("--watch", action="store_true", help="每 2 秒刷新一次（Ctrl+C 退出）")
    args = parser.parse_args()

    address = args.address or load_address()
    if not address:
        print("第一次使用，请填一次手机的共享地址。")
        print("在手机 App 的「互联」页能看到，例如：http://192.168.x.x:8899")
        try:
            entered = input("手机地址> ").strip()
        except EOFError:
            entered = ""
        if not entered:
            print("没填地址，退出。")
            return 1
        address = entered
        save_address(address)
    address = normalize(address)

    def once():
        try:
            data = fetch_json(address + "/api/v1/hello")
        except urllib.error.HTTPError as error:
            print("手机回了错误码 %s（地址可能不对）。" % error.code)
            return False
        except Exception:
            print("")
            print("连不上这台手机。常见原因：")
            print("  1) 手机上的「共享」开关没开（互联页里打开）")
            print("  2) 手机和电脑不在同一个 Wi-Fi")
            print("  3) 地址或端口变了（共享关掉再开会换端口）")
            print("")
            print("想换地址：删掉本文件夹里的「%s」再运行一次。" % CONFIG_NAME)
            return False
        print_status(address, data)
        if args.ai:
            try:
                print_ai(address, args.ai)
            except Exception:
                print("模型推理结果暂时读不到（可能没开值守/直播，或配对码不对）。")
        return True

    if not args.watch:
        return 0 if once() else 1

    try:
        while True:
            once()
            time.sleep(2)
    except KeyboardInterrupt:
        print("")
        print("已停止。")
    return 0


if __name__ == "__main__":
    import urllib.parse  # 放在这里，避免影响 --watch 的启动速度
    sys.exit(main())

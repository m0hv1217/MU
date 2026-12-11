#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
工具-找手机.py —— 不用手填 IP，自动找到局域网里的「目-MU」手机。

两种打法，先听广播、听不到就扫网段（这样不怕电脑防火墙拦入站）：
  1) 监听 UDP 8931，等手机自己广播（手机每 4 秒一遍）；
  2) 3 秒内没听到，就在本机所在的 /24 网段里并发探测 8899 端口，
     认 /api/v1/hello 里带 id + caps 的那台（那就是目-MU）。

用法：
    python 工具-找手机.py              # 先听 3 秒，没有就扫网段
    python 工具-找手机.py --once       # 找到一台就退出
    python 工具-找手机.py --listen     # 只听广播，不扫网段
    python 工具-找手机.py --scan       # 直接扫网段
    python 工具-找手机.py --selftest   # 不进网络，验解析与写文件

只用标准库。
"""
import argparse
import json
import os
import socket
import sys
import urllib.request
from concurrent.futures import ThreadPoolExecutor

try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
except Exception:
    pass

DISCOVERY_PORT = 8931
HTTP_PORT = 8899
HERE = os.path.dirname(os.path.abspath(__file__))
ADDR_FILE = os.path.join(HERE, "手机地址.txt")


def save_address(addr: str) -> None:
    with open(ADDR_FILE, "w", encoding="utf-8") as f:
        f.write(addr + "\n")
    print("   已写入 %s" % ADDR_FILE)


def parse_announce(text: str):
    """把一条广播解析成 (id, name, port, ai)；不是本协议就返回 None。"""
    text = text.strip()
    if not text.startswith("{"):
        return None
    try:
        obj = json.loads(text)
    except Exception:
        return None
    if obj.get("t") != "mu-announce":
        return None
    dev_id = str(obj.get("id") or "").strip()
    if not dev_id:
        return None
    try:
        port = int(obj.get("port") or 0)
    except Exception:
        port = 0
    if port <= 0:
        return None
    return dev_id, str(obj.get("name") or "未知设备"), port, obj.get("ai") or {}


def describe_ai(ai) -> str:
    if not isinstance(ai, dict):
        return "能力未说明"
    provides = ai.get("provides") or []
    label = {
        "video": "录像", "audio": "录音", "personCount": "数人",
        "faceCount": "数脸", "faceName": "认人",
        "speakerPrint": "声纹特征", "speakerName": "认声音",
    }
    parts = [label.get(k, k) for k in provides]
    models = ai.get("models") or {}
    on = [k for k, v in models.items() if v]
    out = ("提供 %d 项：%s" % (len(parts), "、".join(parts))) if parts else "能力未说明"
    if on:
        out += "；模型：" + "、".join(on)
    if ai.get("aiEnabled") is False:
        out += "；智能分析已关"
    return out


def local_ipv4() -> str:
    """不真发包，问一下路由表就知道本机在哪个网段。"""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("8.8.8.8", 80))
        return s.getsockname()[0]
    except Exception:
        return ""
    finally:
        s.close()


def probe(host: str, port: int, timeout: float = 0.35):
    """探一台主机的 /api/v1/hello；是目-MU 就返回 (id, name, port)。"""
    url = "http://%s:%d/api/v1/hello" % (host, port)
    try:
        req = urllib.request.Request(url, headers={"Accept": "application/json"})
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            if resp.status != 200:
                return None
            obj = json.loads(resp.read().decode("utf-8", "ignore"))
    except Exception:
        return None
    if not isinstance(obj, dict) or "caps" not in obj or "id" not in obj:
        return None
    return str(obj.get("id")), str(obj.get("name") or "目-MU"), port, obj.get("caps", {}).get("ai") or {}, host


def scan_subnet(timeout_s: float = 0.35, workers: int = 48):
    """在本机 /24 网段里找开着 8899 的目-MU。"""
    ip = local_ipv4()
    if not ip or ip.count(".") != 3:
        print("拿不到本机 IP，跳过扫描。")
        return []
    prefix = ip.rsplit(".", 1)[0]
    print("扫描网段 %s.1-254 的 %d 端口（约 3-6 秒）……" % (prefix, HTTP_PORT))
    hosts = ["%s.%d" % (prefix, i) for i in range(1, 255)]
    found = []
    with ThreadPoolExecutor(max_workers=workers) as pool:
        for result in pool.map(lambda h: probe(h, HTTP_PORT), hosts):
            if result:
                found.append(result)
                print("   命中 %s（%s）" % (result[1], result[0]))
    return found


def listen_once(seconds: float):
    """监听广播，返回第一台设备或 None。"""
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        sock.bind(("", DISCOVERY_PORT))
    except OSError as exc:
        print("（打不开 UDP %d：%s，改走扫描）" % (DISCOVERY_PORT, exc))
        return None
    sock.settimeout(seconds)
    print("先听广播（UDP %d，最多 %.0f 秒）……" % (DISCOVERY_PORT, seconds))
    try:
        data, addr = sock.recvfrom(4096)
    except socket.timeout:
        return None
    finally:
        sock.close()
    got = parse_announce(data.decode("utf-8", "ignore"))
    if not got:
        return None
    dev_id, name, port, ai = got
    return dev_id, name, port, ai, addr[0]


def selftest() -> int:
    fake = json.dumps({
        "t": "mu-announce", "id": "TESTID1234567890", "name": "自测手机",
        "port": 8899,
        "ai": {"aiEnabled": True, "provides": ["video", "personCount", "faceName"],
               "models": {"yolo": True, "face": True, "voiceprint": False}},
        "ts": 0,
    })
    got = parse_announce(fake)
    ok = got is not None and got[0] == "TESTID1234567890" and got[2] == 8899
    print("[selftest] 广播解析：%s" % ("通过" if ok else "失败"))
    if got:
        print("[selftest] 能力翻译：%s" % describe_ai(got[3]))
    print("[selftest] 非本协议应忽略：%s" % ("通过" if parse_announce('{"t":"other"}') is None else "失败"))
    print("[selftest] 缺端口应忽略：%s" % (
        "通过" if parse_announce('{"t":"mu-announce","id":"x","port":0}') is None else "失败"))
    print("[selftest] 本机网段：%s" % (local_ipv4() or "取不到"))
    return 0 if ok else 1


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--once", action="store_true", help="找到一台就退出")
    ap.add_argument("--listen", action="store_true", help="只听广播，不扫网段")
    ap.add_argument("--scan", action="store_true", help="直接扫网段")
    ap.add_argument("--selftest", action="store_true")
    args = ap.parse_args()

    if args.selftest:
        return selftest()

    result = None
    if not args.scan:
        hit = listen_once(3.0)
        if hit:
            dev_id, name, port, ai, ip = hit
            url = "http://%s:%d" % (ip, port)
            print("\n发现（广播）：%s（%s）" % (name, dev_id))
            print("   地址：%s" % url)
            print("   %s" % describe_ai(ai))
            save_address(url)
            result = url

    if result is None and not args.listen:
        found = scan_subnet()
        if found:
            dev_id, name, port, ai, host = found[0]
            url = "http://%s:%d" % (host, port)
            print("\n发现（扫描）：%s（%s）" % (name, dev_id))
            print("   地址：%s" % url)
            print("   %s" % describe_ai(ai))
            save_address(url)
            result = url

    if result is None:
        print("\n没找到手机。排查顺序：")
        print("  1) 手机「互联」页的共享开关是否打开（开着才有 8899 端口）")
        print("  2) 手机和电脑是否连同一个 Wi-Fi（不要一个连热点一个连路由器）")
        print("  3) 路由器是否开启了「AP 隔离/客户端隔离」（开了会导致互相看不到）")
        print("  4) 已知手机 IP 时直接指定：python 工具-找手机.py --address http://192.168.x.x:8899")
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())

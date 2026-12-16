#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""目-MU · 接收识别结果（电脑侧，Windows / macOS / Linux）

手机在设置页填了「推送到电脑」的地址（例如 http://192.168.x.x:8930）之后，
每录完一条就会把识别结果 POST 到本机这个程序；这里收到就打印并存进「识别结果.jsonl」。

用法：
    python 工具-接收识别结果.py                 # 默认监听 8930
    python 工具-接收识别结果.py --port 8930
    python 工具-接收识别结果.py --out D:/某处/识别结果.jsonl

手机上填的地址要用**本机在这个 Wi-Fi 下的 IP**（不是 127.0.0.1），
程序启动时会把它打印出来，照着填即可。只用标准库。
"""

import argparse
import json
import os
import socket
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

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
DEFAULT_OUT = "识别结果.jsonl"
OUT_PATH = os.path.join(BASE, DEFAULT_OUT)


def local_ip():
    """猜本机在局域网里的地址（不联网，只是让系统告诉我们出口网卡）。"""
    try:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.connect(("8.8.8.8", 80))
        ip = sock.getsockname()[0]
        sock.close()
        return ip
    except Exception:
        return "127.0.0.1"


def describe(item):
    kind = "录音" if item.get("kind") == "audio" else "录像"
    seconds = (item.get("durationMs") or 0) / 1000.0
    stamp = time.strftime("%H:%M:%S", time.localtime((item.get("time") or 0) / 1000.0))
    parts = ["%s %s %.1f 秒" % (stamp, kind, seconds)]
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


class Handler(BaseHTTPRequestHandler):
    server_version = "MuReceiver/1"

    def _reply(self, code, payload):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path.startswith("/health"):
            self._reply(200, {"ok": True, "app": "MuReceiver"})
        else:
            self._reply(404, {"ok": False})

    def do_POST(self):
        length = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(length) if length else b"{}"
        try:
            item = json.loads(raw.decode("utf-8"))
        except Exception as error:
            print("收到一段读不懂的内容：%s: %s" % (type(error).__name__, error))
            self._reply(400, {"ok": False})
            return
        if self.path.startswith("/status"):
            if item.get("share"):
                print("  [状态] 共享开启 · 端口 %s · 配对码 %s · %s（%s）" % (
                    item.get("port"), item.get("code"), item.get("name"), item.get("id")))
            else:
                print("  [状态] 共享关闭")
            self._reply(200, {"ok": True})
        elif self.path.startswith("/ai"):
            print("  " + describe(item))
            try:
                with open(OUT_PATH, "a", encoding="utf-8") as sink:
                    sink.write(json.dumps(item, ensure_ascii=False) + "\n")
            except Exception as error:
                print("写入 %s 失败：%s: %s" % (OUT_PATH, type(error).__name__, error))
            self._reply(200, {"ok": True})
        else:
            self._reply(404, {"ok": False})

    def log_message(self, fmt, *args):
        pass  # 少打噪声，只打真正收到的东西


def main():
    global OUT_PATH
    parser = argparse.ArgumentParser(description="接收目-MU 手机主动推来的识别结果")
    parser.add_argument("--port", type=int, default=8930)
    parser.add_argument("--out", default=None)
    args = parser.parse_args()
    if args.out:
        OUT_PATH = args.out

    ip = local_ip()
    print("")
    print("监听中：0.0.0.0:%s" % args.port)
    print("请在手机 App →「采集设置」→「推送到电脑」里填：")
    print("    http://%s:%s" % (ip, args.port))
    print("收到就打印，并存进：%s" % OUT_PATH)
    print("（Ctrl+C 退出）")
    print("")
    server = ThreadingHTTPServer(("0.0.0.0", args.port), Handler)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("")
        print("已停止。")
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    sys.exit(main())

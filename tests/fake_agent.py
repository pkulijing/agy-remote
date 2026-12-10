"""测试用假 agent：说 stdio 上按行 JSON-RPC 的最小子集，行为由方法名控制。"""

import json
import os
import sys
import threading
import time


def out(obj):
    sys.stdout.write(json.dumps(obj) + "\n")
    sys.stdout.flush()


def notify_later(delay, text):
    def run():
        time.sleep(delay)
        out({"jsonrpc": "2.0", "method": "session/update", "params": {"text": text}})

    threading.Thread(target=run, daemon=True).start()


for line in sys.stdin:
    try:
        msg = json.loads(line)
    except json.JSONDecodeError:
        continue
    method, mid, params = msg.get("method"), msg.get("id"), msg.get("params", {})
    if method is None:
        # 对 agent→客户端请求的回复：把它变成一条通知，便于测试观察
        out(
            {
                "jsonrpc": "2.0",
                "method": "answered",
                "params": {"id": mid, "result": msg.get("result")},
            }
        )
    elif method == "echo":
        out({"jsonrpc": "2.0", "id": mid, "result": params})
    elif method == "garbage":
        sys.stdout.write("this is not json\n")
        sys.stdout.flush()
        out({"jsonrpc": "2.0", "id": mid, "result": "ok"})
    elif method == "big":
        out({"jsonrpc": "2.0", "id": mid, "result": "x" * params["n"]})
    elif method == "notify_after":
        notify_later(params["delay"], params["text"])
        out({"jsonrpc": "2.0", "id": mid, "result": "scheduled"})
    elif method == "ask":
        # agent→客户端的请求（类似权限请求），不阻塞后续消息
        out(
            {"jsonrpc": "2.0", "id": "perm-1", "method": "session/request_permission", "params": {}}
        )
        out({"jsonrpc": "2.0", "id": mid, "result": "asked"})
    elif method == "badbytes":
        # 非 UTF-8 的一行，之后仍正常应答
        sys.stdout.buffer.write(b"\xff\xfe not utf8\n")
        sys.stdout.buffer.flush()
        out({"jsonrpc": "2.0", "id": mid, "result": "after-bad-bytes"})
    elif method == "freeze":
        # 不再读 stdin，让写入方的管道写满
        time.sleep(3600)
    elif method == "crash":
        os._exit(3)
    elif method == "pid":
        out({"jsonrpc": "2.0", "id": mid, "result": os.getpid()})

"""命令行入口：agy-remote serve / token。"""

import argparse
import asyncio
import ipaddress
import logging
import signal
import socket
import sys
from pathlib import Path

from agy_remote.bridge import Bridge
from agy_remote.token_store import TokenStore

DEFAULT_TOKEN_FILE = Path.home() / ".config" / "agy-remote" / "token"


def is_unspecified_address(host: str) -> bool:
    """host 是否等价于 0.0.0.0 / ::（含 `0`、`::0` 等写法）；主机名不算。"""
    if host == "":
        return True
    try:
        infos = socket.getaddrinfo(host, None, flags=socket.AI_NUMERICHOST)
    except socket.gaierror:
        return False
    return any(ipaddress.ip_address(info[4][0]).is_unspecified for info in infos)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="agy-remote")
    sub = parser.add_subparsers(dest="command", required=True)

    serve = sub.add_parser("serve", help="启动桥接服务")
    serve.add_argument("--host", default="127.0.0.1", help="监听地址，建议填 tailnet IP")
    serve.add_argument("--port", type=int, default=8765)
    serve.add_argument("--agy-path", default="agy", help="agy 可执行文件的路径")
    serve.add_argument("--token-file", type=Path, default=DEFAULT_TOKEN_FILE)
    serve.add_argument(
        "--allow-all-interfaces",
        action="store_true",
        help="允许监听 0.0.0.0 / ::（会暴露到所有网卡，仅在确有防火墙保护时使用）",
    )
    serve.add_argument(
        "--log-level",
        default="INFO",
        type=str.upper,
        choices=["DEBUG", "INFO", "WARNING", "ERROR", "CRITICAL"],
    )

    token = sub.add_parser("token", help="打印访问 token，不存在则生成")
    token.add_argument("--token-file", type=Path, default=DEFAULT_TOKEN_FILE)
    return parser


async def _serve(args: argparse.Namespace) -> None:
    store = TokenStore(args.token_file)
    store.load_or_create()
    bridge = Bridge([args.agy_path, "acp"], store, host=args.host, port=args.port)
    await bridge.start()
    print(f"listening on ws://{args.host}:{bridge.port}", flush=True)

    stop = asyncio.Event()
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGINT, signal.SIGTERM):
        loop.add_signal_handler(sig, stop.set)
    try:
        await stop.wait()
    finally:
        await bridge.stop()


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)

    if args.command == "token":
        print(TokenStore(args.token_file).load_or_create())
        return 0

    if is_unspecified_address(args.host) and not args.allow_all_interfaces:
        print(
            f"refusing to listen on {args.host or '<all>'}: this exposes the bridge on every "
            "network interface. Bind to the tailnet IP, or pass --allow-all-interfaces.",
            file=sys.stderr,
        )
        return 2

    logging.basicConfig(
        level=args.log_level, format="%(asctime)s %(levelname)s %(name)s: %(message)s"
    )
    asyncio.run(_serve(args))
    return 0


if __name__ == "__main__":
    sys.exit(main())

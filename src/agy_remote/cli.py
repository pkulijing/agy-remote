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

    service = sub.add_parser("service", help="把桥接服务托管给 launchd（仅 macOS）")
    service_sub = service.add_subparsers(dest="service_command", required=True)
    install = service_sub.add_parser("install", help="安装并启动（重复执行会覆盖旧配置）")
    install.add_argument("--host", required=True, help="监听地址，填 tailnet IP")
    install.add_argument("--port", type=int, default=8765)
    install.add_argument("--agy-path", default="agy", help="agy 可执行文件；安装时解析为绝对路径")
    install.add_argument("--allow-all-interfaces", action="store_true")
    install.add_argument(
        "--proxy",
        help="常驻进程访问外网用的代理 URL（如 http://localhost:7897）；"
        "不给则继承当前环境里的 HTTP(S)_PROXY / ALL_PROXY / NO_PROXY",
    )
    service_sub.add_parser("status", help="查看是否在运行")
    service_sub.add_parser("uninstall", help="停止并移除（token 保留）")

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


def _service_main(args: argparse.Namespace) -> int:
    from agy_remote.service import LaunchdService, ServiceError

    svc = LaunchdService()
    try:
        if args.service_command == "install":
            info = svc.install(
                host=args.host,
                port=args.port,
                agy_path=args.agy_path,
                allow_all_interfaces=args.allow_all_interfaces,
                proxy=args.proxy,
            )
            print(f"已安装并启动：{info.plist}")
            print(f"日志：{info.log}")
            if info.proxy_vars:
                print(f"已写入 {info.proxy_vars} 个代理环境变量（plist 权限 0600，不在此回显）")
            print(f"客户端填写：主机 {args.host}，端口 {args.port}")
            print(f"token（保存在 {info.token_file}）：{info.token}")
        elif args.service_command == "uninstall":
            print("已移除（token 保留）" if svc.uninstall() else "没有安装，无需移除")
        else:
            st = svc.status()
            if not st.loaded:
                print("未安装或未加载")
                return 1
            print(f"运行中（pid {st.pid}）" if st.running else "已加载，但当前没有在运行（见日志）")
            return 0 if st.running else 1
    except ServiceError as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    return 0


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)

    if args.command == "service":
        return _service_main(args)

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

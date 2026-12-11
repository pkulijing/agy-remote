"""把桥接服务托管给 macOS launchd：登录后自启、崩溃自动拉起。

只支持 macOS 的 LaunchAgent（用户域）。agy 的登录凭据在用户目录里，必须以用户身份运行，
所以不用 LaunchDaemon；代价是重启后要登录桌面才会启动。
"""

from __future__ import annotations

import os
import plistlib
import re
import shutil
import subprocess
import sys
import time
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path

from agy_remote.token_store import TokenStore

LABEL = "dev.agyremote.bridge"
THROTTLE_SECONDS = 10
# 旧进程收到 SIGTERM 后最多要 5 秒才关完 agy 子进程，launchd 自己的强杀超时是 20 秒
UNLOAD_POLLS = 100
UNLOAD_POLL_SECONDS = 0.2

Runner = Callable[[list[str]], subprocess.CompletedProcess]


class ServiceError(Exception):
    pass


@dataclass(frozen=True)
class InstallInfo:
    plist: Path
    log: Path
    token_file: Path
    token: str


@dataclass(frozen=True)
class Status:
    loaded: bool
    running: bool
    pid: int | None


def current_python() -> str:
    return sys.executable


def build_plist(
    *,
    python: str,
    host: str,
    port: int,
    agy_path: str,
    token_file: Path,
    log_path: Path,
    allow_all_interfaces: bool,
    working_dir: Path,
) -> dict:
    # 只写 token 文件的路径，不写 token 本身：plist 对同机其他进程可读
    args = [
        python, "-m", "agy_remote.cli", "serve",
        "--host", host, "--port", str(port),
        "--agy-path", agy_path,
        "--token-file", str(token_file),
    ]  # fmt: skip
    if allow_all_interfaces:
        args.append("--allow-all-interfaces")
    return {
        "Label": LABEL,
        "ProgramArguments": args,
        "WorkingDirectory": str(working_dir),
        "RunAtLoad": True,
        "KeepAlive": True,
        # tailnet 地址在 Tailscale 起来之前绑定会失败；节流后重试，避免空转
        "ThrottleInterval": THROTTLE_SECONDS,
        "StandardOutPath": str(log_path),
        "StandardErrorPath": str(log_path),
    }


def _run(argv: list[str]) -> subprocess.CompletedProcess:
    return subprocess.run(argv, capture_output=True, text=True, check=False)


class LaunchdService:
    def __init__(
        self,
        run: Runner = _run,
        uid: int | None = None,
        home: Path | None = None,
        platform: str = sys.platform,
        sleep: Callable[[float], None] = time.sleep,
    ) -> None:
        self._run = run
        self._uid = os.getuid() if uid is None else uid
        self._home = Path.home() if home is None else Path(home)
        self._platform = platform
        self._sleep = sleep

    @property
    def plist_path(self) -> Path:
        return self._home / "Library" / "LaunchAgents" / f"{LABEL}.plist"

    @property
    def log_path(self) -> Path:
        return self._home / "Library" / "Logs" / "agy-remote.log"

    @property
    def token_file(self) -> Path:
        return self._home / ".config" / "agy-remote" / "token"

    @property
    def _target(self) -> str:
        return f"gui/{self._uid}/{LABEL}"

    def _require_macos(self) -> None:
        if self._platform != "darwin":
            raise ServiceError(
                "service 子命令只支持 macOS（launchd）；其他系统请自行托管 `agy-remote serve`"
            )

    def install(
        self,
        *,
        host: str,
        port: int,
        agy_path: str,
        allow_all_interfaces: bool = False,
    ) -> InstallInfo:
        from agy_remote.cli import is_unspecified_address  # 延迟导入：cli 也会导入本模块

        self._require_macos()
        host = host.strip()
        if is_unspecified_address(host) and not allow_all_interfaces:
            raise ServiceError(
                f"refusing host {host!r}: 会监听所有网卡。请填 tailnet IP，"
                "或显式加 --allow-all-interfaces。"
            )
        if not 1 <= port <= 65535:
            raise ServiceError(f"invalid port {port}: 需要 1–65535")
        agy = self._resolve_agy(agy_path)

        token = TokenStore(self.token_file).load_or_create()
        self.log_path.parent.mkdir(parents=True, exist_ok=True)
        plist = build_plist(
            python=current_python(),
            host=host,
            port=port,
            agy_path=agy,
            token_file=self.token_file,
            log_path=self.log_path,
            allow_all_interfaces=allow_all_interfaces,
            working_dir=self._home,
        )
        self.plist_path.parent.mkdir(parents=True, exist_ok=True)
        previous = self.plist_path.read_bytes() if self.plist_path.exists() else None
        self.plist_path.write_bytes(plistlib.dumps(plist))

        # 重复安装：先卸掉旧的（没装过时 bootout 会失败，忽略）
        self._run(["launchctl", "bootout", self._target])
        self._wait_until_unloaded()
        result = self._run(["launchctl", "bootstrap", f"gui/{self._uid}", str(self.plist_path)])
        if result.returncode != 0:
            self._rollback(previous)
            raise ServiceError(
                f"launchctl bootstrap 失败（{result.returncode}）："
                f"{(result.stderr or result.stdout).strip()}"
            )
        return InstallInfo(self.plist_path, self.log_path, self.token_file, token)

    def _rollback(self, previous: bytes | None) -> None:
        """安装失败：不能留下下次登录会被自启的新 plist；重装失败则把旧配置恢复并尽量拉回来。"""
        if previous is None:
            self.plist_path.unlink(missing_ok=True)
            return
        self.plist_path.write_bytes(previous)
        self._run(["launchctl", "bootstrap", f"gui/{self._uid}", str(self.plist_path)])

    def _wait_until_unloaded(self) -> None:
        """bootout 返回时服务可能还在卸载；这时立刻 bootstrap 会报 5: Input/output error。"""
        for _ in range(UNLOAD_POLLS):
            if self._run(["launchctl", "print", self._target]).returncode != 0:
                return
            self._sleep(UNLOAD_POLL_SECONDS)

    def uninstall(self) -> bool:
        """返回是否有东西被移除。token 保留，重装后客户端不用重新配置。"""
        self._require_macos()
        booted_out = self._run(["launchctl", "bootout", self._target]).returncode == 0
        self._wait_until_unloaded()
        had_plist = self.plist_path.exists()
        self.plist_path.unlink(missing_ok=True)
        return booted_out or had_plist

    def status(self) -> Status:
        self._require_macos()
        result = self._run(["launchctl", "print", self._target])
        if result.returncode != 0:
            return Status(False, False, None)
        out = result.stdout
        pid_match = re.search(r"^\s*pid = (\d+)", out, re.MULTILINE)
        running = re.search(r"^\s*state = running\s*$", out, re.MULTILINE) is not None
        return Status(True, running, int(pid_match.group(1)) if pid_match else None)

    @staticmethod
    def _resolve_agy(agy_path: str) -> str:
        found = shutil.which(agy_path)
        if found is None:
            raise ServiceError(f"找不到可执行的 agy：{agy_path!r}（用 --agy-path 指定绝对路径）")
        return os.path.abspath(found)  # launchd 的 PATH 没有 ~/.local/bin，必须是绝对路径

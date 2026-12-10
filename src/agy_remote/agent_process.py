"""持有一个 agent 子进程（`agy acp`）：按需拉起，按行收发 JSON，崩溃后可再次拉起。"""

import asyncio
import contextlib
import json
import logging
import uuid
from collections.abc import Callable, Sequence
from typing import Any

log = logging.getLogger(__name__)

# 单行 JSON 的上限；agent 的 diff、文件内容可能很大
_LINE_LIMIT = 64 * 1024 * 1024


class AgentStopped(RuntimeError):
    """AgentProcess 已被 stop()，不会再拉起进程。"""


def _new_epoch() -> str:
    return uuid.uuid4().hex


class AgentProcess:
    def __init__(
        self,
        argv: Sequence[str],
        on_message: Callable[[dict[str, Any]], None],
        on_exit: Callable[[], None],
    ) -> None:
        self._argv = list(argv)
        self._on_message = on_message
        self._on_exit = on_exit
        self._proc: asyncio.subprocess.Process | None = None
        self._reader: asyncio.Task | None = None
        self._spawn_lock = asyncio.Lock()
        self._closed = False
        self.epoch = _new_epoch()

    @property
    def running(self) -> bool:
        return self._proc is not None and self._proc.returncode is None

    async def send(self, line: str | bytes) -> None:
        """写一行到 agent 的 stdin；进程不在就先拉起。stop() 之后抛 AgentStopped。"""
        data = line.encode() if isinstance(line, str) else line
        if not data.endswith(b"\n"):
            data += b"\n"
        for attempt in (1, 2):
            await self._ensure_running()
            proc = self._proc
            assert proc is not None and proc.stdin is not None
            try:
                proc.stdin.write(data)
                await proc.stdin.drain()
                return
            except (BrokenPipeError, ConnectionResetError):
                if attempt == 2:
                    raise
                # stdin 已坏：这个进程没用了。杀掉并等读循环收尾（触发 on_exit），再换新进程重试
                await self._discard(proc)
        # 不可达：for 循环要么 return 要么 raise

    async def stop(self) -> None:
        """主动结束进程并永久关闭；不触发 on_exit，之后 send() 抛 AgentStopped。"""
        async with self._spawn_lock:
            self._closed = True
            proc, reader = self._proc, self._reader
        if proc is not None:
            await self._terminate(proc)
        if reader is not None:
            await asyncio.gather(reader, return_exceptions=True)

    async def _ensure_running(self) -> None:
        async with self._spawn_lock:
            if self._closed:
                raise AgentStopped("agent process has been stopped")
            if self.running:
                return
            # 上一个进程已退出但读循环可能还没收尾：等它跑完 on_exit（换 epoch、清日志），
            # 否则新进程的事件会被它迟到的收尾清掉。
            if self._reader is not None:
                await asyncio.gather(self._reader, return_exceptions=True)
            if self._closed:
                raise AgentStopped("agent process has been stopped")
            self._proc = await asyncio.create_subprocess_exec(
                *self._argv,
                stdin=asyncio.subprocess.PIPE,
                stdout=asyncio.subprocess.PIPE,
                limit=_LINE_LIMIT,
            )
            self._reader = asyncio.create_task(self._read_loop(self._proc))
            log.info("agent started pid=%s epoch=%s", self._proc.pid, self.epoch)

    async def _discard(self, proc: asyncio.subprocess.Process) -> None:
        await self._terminate(proc)
        reader = self._reader
        if reader is not None:
            await asyncio.gather(reader, return_exceptions=True)

    @staticmethod
    async def _terminate(proc: asyncio.subprocess.Process) -> None:
        if proc.returncode is None:
            with contextlib.suppress(ProcessLookupError):
                proc.terminate()
            try:
                await asyncio.wait_for(proc.wait(), 5)
            except TimeoutError:
                with contextlib.suppress(ProcessLookupError):
                    proc.kill()
                await proc.wait()

    async def _read_loop(self, proc: asyncio.subprocess.Process) -> None:
        assert proc.stdout is not None
        while True:
            try:
                line = await proc.stdout.readline()
            except ValueError:
                log.warning("agent line exceeded limit; dropped")
                continue
            if not line:
                break
            try:
                msg = json.loads(line)
            except ValueError:  # JSONDecodeError 与非 UTF-8 的 UnicodeDecodeError 都是它的子类
                log.debug("ignoring non-JSON agent output: %r", line[:200])
                continue
            try:
                self._on_message(msg)
            except Exception:
                log.exception("on_message callback failed")
        await proc.wait()
        if self._closed:
            return
        log.warning("agent exited code=%s", proc.returncode)
        self.epoch = _new_epoch()
        try:
            self._on_exit()
        except Exception:
            log.exception("on_exit callback failed")

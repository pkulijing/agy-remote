"""WebSocket 桥接：把一个常驻的 agent 进程暴露给（同一时刻至多一个）远程客户端。

线协议（均为 JSON 文本帧）：
  客户端首帧  {"hello": {"token": str, "since": int?, "epoch": str?}}
              since 与 epoch 都给出才会补发；缺任一个视为全新客户端，只收实时事件。
  服务端首帧  {"welcome": {"epoch": str, "head": int}}
  之后        {"seq": int, "msg": <agent 输出的 JSON-RPC 对象>}
              {"resync_required": {"reason": str, "epoch": str, "head": int}}
  客户端首帧之后发送的每一帧是一个 JSON-RPC 对象，转发给 agent。
关闭码：4401 认证失败；4001 被新连接顶替；4400 帧不是合法 JSON。
"""

import asyncio
import contextlib
import json
import logging
from collections.abc import Sequence
from typing import Any

from websockets.asyncio.server import ServerConnection, serve
from websockets.exceptions import ConnectionClosed
from websockets.protocol import State

from agy_remote.agent_process import AgentProcess, AgentStopped
from agy_remote.event_log import EventLog, EventsLost
from agy_remote.token_store import TokenStore

log = logging.getLogger(__name__)

_HELLO_TIMEOUT = 10.0
CLOSE_UNAUTHORIZED = 4401
CLOSE_SUPERSEDED = 4001
CLOSE_BAD_FRAME = 4400
CLOSE_GOING_AWAY = 1001


class _Client:
    """一个已认证连接：待发送帧队列 + 对应的 websocket。"""

    def __init__(self, ws: ServerConnection) -> None:
        self.ws = ws
        self.queue: asyncio.Queue[dict[str, Any]] = asyncio.Queue()


class Bridge:
    def __init__(
        self,
        agent_argv: Sequence[str],
        token_store: TokenStore,
        host: str,
        port: int,
        log_capacity: int = 50_000,
    ) -> None:
        self._token_store = token_store
        self._host = host
        self._port = port
        self._capacity = log_capacity
        self._log = EventLog(log_capacity)
        self._client: _Client | None = None
        self._agent = AgentProcess(
            agent_argv, on_message=self._on_agent_message, on_exit=self._on_agent_exit
        )
        self._server = None
        self._background: set[asyncio.Task] = set()

    @property
    def port(self) -> int:
        assert self._server is not None
        return self._server.sockets[0].getsockname()[1]

    async def start(self) -> None:
        self._server = await serve(self._handle, self._host, self._port, max_size=None)

    async def stop(self) -> None:
        if self._server is not None:
            self._server.close()  # 不再接受新连接；先不等 handler 退出
        # 先停 agent：handler 可能正卡在向一个不再读 stdin 的 agent 写入，
        # 只有 agent 被终止、管道断开它们才会返回。
        await self._agent.stop()
        if self._server is not None:
            await self._server.wait_closed()
        for task in list(self._background):
            task.cancel()

    # ---- agent 事件（同步回调，运行在事件循环里）----

    def _on_agent_message(self, msg: dict[str, Any]) -> None:
        seq = self._log.append(msg)
        if self._client is not None:
            self._client.queue.put_nowait({"seq": seq, "msg": msg})

    def _on_agent_exit(self) -> None:
        self._log = EventLog(self._capacity)
        if self._client is not None:
            self._client.queue.put_nowait({"resync_required": self._resync("agent_restarted")})

    def _resync(self, reason: str) -> dict[str, Any]:
        return {"reason": reason, "epoch": self._agent.epoch, "head": self._log.head}

    # ---- 连接处理 ----

    async def _handle(self, ws: ServerConnection) -> None:
        hello = await self._read_hello(ws)
        if hello is None:
            await ws.close(CLOSE_UNAUTHORIZED, "unauthorized")
            return
        if ws.state is not State.OPEN:
            return  # 发完 hello 就断开的连接不能顶替在线客户端

        client = self._attach(ws, hello)
        sender = asyncio.create_task(self._pump(client))
        try:
            async for raw in ws:
                if self._client is not client:
                    return  # 已被新连接顶替，不能再向 agent 转发
                try:
                    msg = json.loads(raw)
                except ValueError:
                    await ws.close(CLOSE_BAD_FRAME, "invalid json")
                    return
                # 重新序列化为单行，避免带换行的 JSON 破坏按行协议
                await self._agent.send(json.dumps(msg, separators=(",", ":")))
        except ConnectionClosed:
            pass
        except AgentStopped:
            await ws.close(CLOSE_GOING_AWAY, "server shutting down")
        finally:
            sender.cancel()
            with contextlib.suppress(asyncio.CancelledError, ConnectionClosed):
                await sender
            if self._client is client:
                self._client = None

    async def _read_hello(self, ws: ServerConnection) -> dict[str, Any] | None:
        try:
            raw = await asyncio.wait_for(ws.recv(), _HELLO_TIMEOUT)
            hello = json.loads(raw)["hello"]
        except (TimeoutError, ConnectionClosed, ValueError, KeyError, TypeError):
            return None
        if not isinstance(hello, dict) or not self._token_store.verify(hello.get("token")):
            return None
        return hello

    def _attach(self, ws: ServerConnection, hello: dict[str, Any]) -> _Client:
        """同步完成：顶替旧连接、取日志快照、预填队列、登记为当前客户端。

        这里没有 await，所以快照之后的新事件只会进入新队列，不会丢也不会重。
        """
        if self._client is not None:
            closing = asyncio.ensure_future(self._client.ws.close(CLOSE_SUPERSEDED, "superseded"))
            self._background.add(closing)
            closing.add_done_callback(self._background.discard)
        client = _Client(ws)
        client.queue.put_nowait({"welcome": {"epoch": self._agent.epoch, "head": self._log.head}})
        since, epoch = hello.get("since"), hello.get("epoch")
        if epoch is not None and since is not None:
            if epoch != self._agent.epoch:
                client.queue.put_nowait({"resync_required": self._resync("epoch_mismatch")})
            else:
                try:
                    for seq, msg in self._log.since(int(since)):
                        client.queue.put_nowait({"seq": seq, "msg": msg})
                except (EventsLost, ValueError, TypeError):
                    client.queue.put_nowait({"resync_required": self._resync("events_lost")})
        self._client = client
        return client

    async def _pump(self, client: _Client) -> None:
        while True:
            frame = await client.queue.get()
            await client.ws.send(json.dumps(frame))

"""带序号的事件环形缓冲，支持按 seq 断点续传。"""

from collections import deque
from typing import Any


class EventsLost(Exception):
    """请求的 since 对不上缓冲区：事件已被挤掉，或客户端比服务端还"新"。"""


class EventLog:
    def __init__(self, capacity: int = 50_000) -> None:
        if capacity <= 0:
            raise ValueError("capacity must be positive")
        self._events: deque[tuple[int, Any]] = deque(maxlen=capacity)
        self._head = 0

    @property
    def head(self) -> int:
        """最后一条事件的序号；还没有事件时为 0。"""
        return self._head

    def append(self, msg: Any) -> int:
        self._head += 1
        self._events.append((self._head, msg))
        return self._head

    def since(self, seq: int) -> list[tuple[int, Any]]:
        """返回序号大于 seq 的全部事件；对不上缓冲区时抛 EventsLost。"""
        if seq > self._head:
            raise EventsLost(f"since={seq} is ahead of head={self._head}")
        oldest = self._events[0][0] if self._events else self._head + 1
        if seq < oldest - 1:
            raise EventsLost(f"since={seq} is older than oldest retained seq={oldest}")
        return [(s, m) for s, m in self._events if s > seq]

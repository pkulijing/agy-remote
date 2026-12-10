import asyncio
import json
import os
import sys
from pathlib import Path

import pytest

from agy_remote.agent_process import AgentProcess, AgentStopped

FAKE_AGENT = [sys.executable, str(Path(__file__).parent / "fake_agent.py")]


class Collector:
    def __init__(self):
        self.messages: asyncio.Queue = asyncio.Queue()
        self.exits: asyncio.Queue = asyncio.Queue()

    def on_message(self, msg):
        self.messages.put_nowait(msg)

    def on_exit(self):
        self.exits.put_nowait(True)

    async def next_message(self, timeout=5):
        return await asyncio.wait_for(self.messages.get(), timeout)

    async def next_exit(self, timeout=5):
        return await asyncio.wait_for(self.exits.get(), timeout)


@pytest.fixture
async def agent():
    c = Collector()
    a = AgentProcess(FAKE_AGENT, on_message=c.on_message, on_exit=c.on_exit)
    yield a, c
    await a.stop()


def req(mid, method, **params):
    return json.dumps({"jsonrpc": "2.0", "id": mid, "method": method, "params": params})


async def test_not_running_until_first_send(agent):
    a, _ = agent
    assert a.running is False
    await a.send(req(1, "echo", x=1))
    assert a.running is True


async def test_send_and_receive_response(agent):
    a, c = agent
    await a.send(req(1, "echo", x=1))
    msg = await c.next_message()
    assert msg == {"jsonrpc": "2.0", "id": 1, "result": {"x": 1}}


async def test_non_json_agent_output_is_ignored(agent):
    a, c = agent
    await a.send(req(1, "garbage"))
    msg = await c.next_message()
    assert msg["result"] == "ok"


async def test_large_line_passes_through(agent):
    a, c = agent
    n = 4 * 1024 * 1024
    await a.send(req(1, "big", n=n))
    msg = await c.next_message(timeout=10)
    assert len(msg["result"]) == n


async def test_crash_reports_exit_and_changes_epoch(agent):
    a, c = agent
    await a.send(req(1, "echo"))
    await c.next_message()
    epoch_before = a.epoch
    await a.send(req(2, "crash"))
    await c.next_exit()
    assert a.running is False
    assert a.epoch != epoch_before


async def test_respawns_lazily_after_crash(agent):
    a, c = agent
    await a.send(req(1, "pid"))
    first_pid = (await c.next_message())["result"]
    await a.send(req(2, "crash"))
    await c.next_exit()
    await a.send(req(3, "pid"))
    second_pid = (await c.next_message())["result"]
    assert second_pid != first_pid


async def test_non_utf8_agent_output_does_not_kill_reader(agent):
    a, c = agent
    await a.send(req(1, "badbytes"))
    msg = await c.next_message()
    assert msg["result"] == "after-bad-bytes"
    # 读循环还活着：后续消息照常收发
    await a.send(req(2, "echo", x=2))
    assert (await c.next_message())["result"] == {"x": 2}


async def test_send_after_stop_raises(agent):
    a, _ = agent
    await a.send(req(1, "echo"))
    await a.stop()
    with pytest.raises(AgentStopped):
        await a.send(req(2, "echo"))
    assert a.running is False


async def test_stop_during_blocked_send_leaves_no_orphan(agent):
    a, c = agent
    await a.send(req(1, "pid"))
    pid = (await c.next_message())["result"]
    await a.send(req(2, "freeze"))
    big = req(3, "echo", pad="x" * (1024 * 1024))

    async def flood():
        for _ in range(8):
            await a.send(big)

    flooder = asyncio.create_task(flood())
    await asyncio.sleep(0.5)  # 管道写满，flood 卡在 drain
    assert not flooder.done()
    await asyncio.wait_for(a.stop(), 10)
    with pytest.raises(AgentStopped):
        await asyncio.wait_for(flooder, 10)
    # 进程确实没了，也没有被 send 的重试拉起新进程
    assert a.running is False
    for _ in range(50):
        try:
            os.kill(pid, 0)
        except ProcessLookupError:
            break
        await asyncio.sleep(0.05)
    else:
        pytest.fail("agent process still alive after stop")


async def test_message_callback_exception_does_not_kill_reader():
    seen = []

    def on_message(msg):
        seen.append(msg)
        if len(seen) == 1:
            raise RuntimeError("boom")

    a = AgentProcess(FAKE_AGENT, on_message=on_message, on_exit=lambda: None)
    try:
        await a.send(req(1, "echo", x=1))
        await a.send(req(2, "echo", x=2))
        for _ in range(100):
            if len(seen) >= 2:
                break
            await asyncio.sleep(0.05)
        assert len(seen) == 2
    finally:
        await a.stop()


async def test_stop_terminates_process_without_reporting_crash(agent):
    a, c = agent
    await a.send(req(1, "pid"))
    pid = (await c.next_message())["result"]
    await a.stop()
    assert a.running is False
    assert c.exits.empty()
    with pytest.raises(ProcessLookupError):
        for _ in range(50):
            os.kill(pid, 0)
            await asyncio.sleep(0.05)
        os.kill(pid, 0)

import asyncio
import json
import sys
from pathlib import Path

import pytest
from websockets.asyncio.client import connect
from websockets.exceptions import ConnectionClosed

from agy_remote.bridge import Bridge
from agy_remote.token_store import TokenStore

FAKE_AGENT = [sys.executable, str(Path(__file__).parent / "fake_agent.py")]


@pytest.fixture
async def make_bridge(tmp_path):
    bridges = []

    async def factory(**kwargs):
        store = TokenStore(tmp_path / f"token{len(bridges)}")
        store.load_or_create()
        b = Bridge(FAKE_AGENT, store, host="127.0.0.1", port=0, **kwargs)
        await b.start()
        b.token = store.load_or_create()
        bridges.append(b)
        return b

    yield factory
    for b in bridges:
        await b.stop()


@pytest.fixture
async def bridge(make_bridge):
    return await make_bridge()


class Client:
    def __init__(self, ws):
        self.ws = ws

    @classmethod
    async def open(cls, bridge, token=None, since=None, epoch=None, hello=True):
        ws = await connect(f"ws://127.0.0.1:{bridge.port}", max_size=None)
        c = cls(ws)
        if hello:
            h = {"token": bridge.token if token is None else token}
            if since is not None:
                h["since"] = since
            if epoch is not None:
                h["epoch"] = epoch
            await c.send({"hello": h})
        return c

    async def send(self, obj):
        await self.ws.send(json.dumps(obj))

    async def request(self, mid, method, **params):
        await self.send({"jsonrpc": "2.0", "id": mid, "method": method, "params": params})

    async def recv(self, timeout=5):
        return json.loads(await asyncio.wait_for(self.ws.recv(), timeout))

    async def close(self):
        await self.ws.close()


async def connected(bridge, **kw):
    c = await Client.open(bridge, **kw)
    welcome = await c.recv()
    return c, welcome["welcome"]


async def test_wrong_token_is_rejected(bridge):
    c = await Client.open(bridge, token="nope")
    with pytest.raises(ConnectionClosed) as e:
        await c.recv()
    assert e.value.rcvd.code == 4401


async def test_missing_hello_is_rejected(bridge):
    c = await Client.open(bridge, hello=False)
    await c.send({"jsonrpc": "2.0", "id": 1, "method": "echo"})
    with pytest.raises(ConnectionClosed) as e:
        await c.recv()
    assert e.value.rcvd.code == 4401


async def test_welcome_then_forwarding_with_seq(bridge):
    c, welcome = await connected(bridge)
    assert welcome["head"] == 0
    assert welcome["epoch"]
    await c.request(1, "echo", x=1)
    frame = await c.recv()
    assert frame == {"seq": 1, "msg": {"jsonrpc": "2.0", "id": 1, "result": {"x": 1}}}
    await c.request(2, "echo", x=2)
    assert (await c.recv())["seq"] == 2
    await c.close()


async def test_fresh_client_gets_no_replay(bridge):
    a, _ = await connected(bridge)
    await a.request(1, "echo", x=1)
    await a.recv()
    await a.close()

    b, welcome = await connected(bridge)  # 没带 epoch：全新客户端
    assert welcome["head"] == 1
    await b.request(2, "echo", x=2)
    frame = await b.recv()
    assert frame["seq"] == 2  # 第一条就是新结果，没有重放旧事件
    await b.close()


async def test_reconnect_replays_events_missed_while_disconnected(bridge):
    a, welcome = await connected(bridge)
    epoch = welcome["epoch"]
    await a.request(1, "notify_after", delay=0.5, text="late")
    last = (await a.recv())["seq"]
    await a.close()  # 断线；agent 里的线程仍会在 0.5s 后发出通知
    await asyncio.sleep(1.0)

    b, welcome2 = await connected(bridge, since=last, epoch=epoch)
    assert welcome2["epoch"] == epoch
    assert welcome2["head"] == last + 1
    frame = await b.recv()
    assert frame["seq"] == last + 1
    assert frame["msg"]["params"]["text"] == "late"
    await b.close()


async def test_pending_agent_request_survives_disconnect_and_can_be_answered(bridge):
    a, welcome = await connected(bridge)
    epoch = welcome["epoch"]
    await a.request(1, "ask")
    first = await a.recv()
    assert first["msg"]["method"] == "session/request_permission"
    await a.close()  # 权限请求还没回复就断线

    b, _ = await connected(bridge, since=0, epoch=epoch)
    replayed = [await b.recv(), await b.recv()]
    perm = next(
        f["msg"] for f in replayed if f["msg"].get("method") == "session/request_permission"
    )
    assert perm["id"] == "perm-1"
    await b.send({"jsonrpc": "2.0", "id": perm["id"], "result": {"outcome": "allow"}})
    answered = await b.recv()
    assert answered["msg"]["method"] == "answered"
    assert answered["msg"]["params"]["id"] == "perm-1"
    await b.close()


async def test_new_connection_supersedes_old(bridge):
    a, _ = await connected(bridge)
    b, _ = await connected(bridge)
    with pytest.raises(ConnectionClosed) as e:
        await a.recv()
    assert e.value.rcvd.code == 4001
    await b.request(1, "echo", x=1)
    assert (await b.recv())["seq"] == 1
    await b.close()


async def test_epoch_mismatch_requires_resync(bridge):
    c, welcome = await connected(bridge, since=0, epoch="stale-epoch")
    assert (await c.recv())["resync_required"]["reason"] == "epoch_mismatch"
    await c.request(1, "echo", x=1)
    assert (await c.recv())["seq"] == 1  # resync 后实时流照常
    await c.close()


async def test_since_ahead_of_head_requires_resync(bridge):
    a, welcome = await connected(bridge)
    epoch = welcome["epoch"]
    await a.close()
    b, _ = await connected(bridge, since=99, epoch=epoch)
    assert (await b.recv())["resync_required"]["reason"] == "events_lost"
    await b.close()


async def test_since_older_than_buffer_requires_resync(make_bridge):
    bridge = await make_bridge(log_capacity=3)
    a, welcome = await connected(bridge)
    epoch = welcome["epoch"]
    for i in range(1, 6):
        await a.request(i, "echo", n=i)
        await a.recv()
    await a.close()
    b, _ = await connected(bridge, since=0, epoch=epoch)
    assert (await b.recv())["resync_required"]["reason"] == "events_lost"
    await b.close()


async def test_agent_crash_notifies_client_and_next_request_respawns(bridge):
    c, welcome = await connected(bridge)
    epoch = welcome["epoch"]
    await c.request(1, "echo", x=1)
    await c.recv()
    await c.request(2, "crash")
    frame = await c.recv()
    assert frame["resync_required"]["reason"] == "agent_restarted"
    assert frame["resync_required"]["epoch"] != epoch
    await c.request(3, "echo", x=3)
    frame = await c.recv()
    assert frame["seq"] == 1  # 新进程、新日志，序号重新开始
    assert frame["msg"]["result"] == {"x": 3}
    await c.close()


async def test_large_frame_passes_through(bridge):
    c, _ = await connected(bridge)
    n = 4 * 1024 * 1024
    await c.request(1, "big", n=n)
    frame = await c.recv(timeout=15)
    assert len(frame["msg"]["result"]) == n
    await c.close()


async def test_superseded_connection_cannot_forward_to_agent(bridge):
    a, _ = await connected(bridge)
    a.ws.transport.pause_reading()  # a 收不到 4001，客户端侧仍认为连接是开的
    b, _ = await connected(bridge)
    await a.request(1, "echo", x="from-old")
    # 旧连接在被顶替后发来的请求不能进到 agent
    with pytest.raises(TimeoutError):
        await b.recv(timeout=1.0)
    await b.request(2, "echo", x="from-new")
    frame = await b.recv()
    assert frame["msg"]["result"] == {"x": "from-new"}
    assert frame["seq"] == 1  # 旧连接的请求没有产生过任何事件
    await b.close()


async def test_connection_that_closes_right_after_hello_does_not_evict_current_client(bridge):
    a, _ = await connected(bridge)
    ghost = await Client.open(bridge)  # 发出 hello
    await ghost.ws.close()  # 立刻断开，不等 welcome
    await asyncio.sleep(0.5)
    await a.request(1, "echo", x=1)
    assert (await a.recv())["seq"] == 1  # a 没被顶替，仍可用
    await a.close()


async def test_malformed_since_requires_resync_instead_of_crashing(bridge):
    a, welcome = await connected(bridge)
    epoch = welcome["epoch"]
    await a.close()
    b, _ = await connected(bridge, since=[1], epoch=epoch)
    assert (await b.recv())["resync_required"]["reason"] == "events_lost"
    await b.request(1, "echo", x=1)
    assert (await b.recv())["seq"] == 1
    await b.close()


async def test_binary_non_utf8_frame_before_hello_is_unauthorized(bridge):
    ws = await connect(f"ws://127.0.0.1:{bridge.port}", max_size=None)
    await ws.send(b"\xff\xfe")
    with pytest.raises(ConnectionClosed) as e:
        await asyncio.wait_for(ws.recv(), 5)
    assert e.value.rcvd.code == 4401


async def test_binary_non_utf8_frame_after_hello_closes_with_bad_frame(bridge):
    c, _ = await connected(bridge)
    await c.ws.send(b"\xff\xfe")
    with pytest.raises(ConnectionClosed) as e:
        await c.recv()
    assert e.value.rcvd.code == 4400


async def test_stop_completes_even_if_agent_stops_reading_stdin(make_bridge):
    bridge = await make_bridge()
    c, _ = await connected(bridge)
    await c.request(1, "freeze")
    big = {"jsonrpc": "2.0", "id": 2, "method": "echo", "params": {"pad": "x" * (1024 * 1024)}}
    for _ in range(6):
        await c.send(big)
    await asyncio.sleep(0.5)  # 管道写满，桥接的 handler 卡在向 agent 写入
    await asyncio.wait_for(bridge.stop(), 15)

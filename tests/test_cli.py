import asyncio
import json
import os
import stat
import subprocess
import sys
from pathlib import Path

import pytest
from websockets.asyncio.client import connect

FAKE_AGENT = Path(__file__).parent / "fake_agent.py"


@pytest.fixture
def fake_agy(tmp_path):
    """伪造的 `agy` 可执行文件：忽略 `acp` 参数，直接跑假 agent。"""
    script = tmp_path / "fake-agy"
    script.write_text(f'#!/bin/sh\nexec "{sys.executable}" "{FAKE_AGENT}"\n')
    script.chmod(script.stat().st_mode | stat.S_IXUSR)
    return script


def run_cli(*args, **kw):
    return subprocess.Popen(
        [sys.executable, "-m", "agy_remote.cli", *args],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        **kw,
    )


def test_token_command_prints_token_and_creates_file(tmp_path):
    token_file = tmp_path / "cfg" / "token"
    result = subprocess.run(
        [sys.executable, "-m", "agy_remote.cli", "token", "--token-file", str(token_file)],
        capture_output=True,
        text=True,
        check=True,
    )
    printed = result.stdout.strip()
    assert printed == token_file.read_text().strip()
    assert stat.S_IMODE(os.stat(token_file).st_mode) == 0o600


async def test_serve_end_to_end(tmp_path, fake_agy):
    token_file = tmp_path / "token"
    proc = run_cli(
        "serve",
        "--host", "127.0.0.1",
        "--port", "0",
        "--agy-path", str(fake_agy),
        "--token-file", str(token_file),
    )  # fmt: skip
    try:
        line = await asyncio.get_running_loop().run_in_executor(None, proc.stdout.readline)
        assert line.startswith("listening on ws://127.0.0.1:"), line
        port = int(line.strip().rsplit(":", 1)[1])
        token = token_file.read_text().strip()

        async with connect(f"ws://127.0.0.1:{port}") as ws:
            await ws.send(json.dumps({"hello": {"token": token}}))
            assert "welcome" in json.loads(await ws.recv())
            await ws.send(
                json.dumps({"jsonrpc": "2.0", "id": 1, "method": "echo", "params": {"a": 1}})
            )
            frame = json.loads(await asyncio.wait_for(ws.recv(), 10))
            assert frame["msg"]["result"] == {"a": 1}
    finally:
        proc.terminate()
        proc.wait(timeout=10)


@pytest.mark.parametrize("host", ["0.0.0.0", "0", "::", "::0", "0:0:0:0:0:0:0:0"])
def test_serve_refuses_unspecified_address_without_flag(tmp_path, fake_agy, host):
    proc = run_cli(
        "serve",
        "--host", host,
        "--port", "0",
        "--agy-path", str(fake_agy),
        "--token-file", str(tmp_path / "token"),
    )  # fmt: skip
    _, err = proc.communicate(timeout=10)
    assert proc.returncode != 0
    assert "refusing to listen" in err


def test_invalid_log_level_is_a_usage_error(tmp_path, fake_agy):
    proc = run_cli(
        "serve",
        "--log-level", "nonsense",
        "--agy-path", str(fake_agy),
        "--token-file", str(tmp_path / "token"),
    )  # fmt: skip
    _, err = proc.communicate(timeout=10)
    assert proc.returncode == 2
    assert "Traceback" not in err

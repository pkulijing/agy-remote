# agy-remote

Antigravity 的原生 Android 远程客户端，附带开发机端的桥接服务（常驻 `agy acp`，断线续传）。

## 目录结构

| 路径 | 内容 |
| --- | --- |
| `src/agy_remote/` | 开发机端桥接服务 |
| `tests/` | 单元与集成测试；`fake_agent.py` 是说最小 ACP 子集的假 agent |
| `docs/<N>-<主题>/PLAN.md` | 每一轮开发的批准版计划 |

Android 客户端后续单独建目录。

## 桥接服务

开发机上常驻一个进程，持有 `agy acp`，通过 WebSocket 把它的 stdio 暴露给手机。客户端断线（锁屏、切网）期间 agent 继续工作，重连后按序号补发错过的事件，包括挂起的权限请求。线协议见 [bridge.py](src/agy_remote/bridge.py) 顶部说明。

```bash
uv run agy-remote token                       # 查看（首次会生成）访问 token
uv run agy-remote serve --host <tailnet-ip> --port 8765 --agy-path /path/to/agy
```

- 只监听你指定的地址，建议填 tailnet IP；绑定 `0.0.0.0` 需要显式加 `--allow-all-interfaces`。
- token 保存在 `~/.config/agy-remote/token`（权限 0600），不通过命令行参数传递。
- launchd 的 PATH 里没有 `~/.local/bin`，所以常驻时 `--agy-path` 请写绝对路径。
- 同一时刻只有一个客户端，新连接会顶替旧连接。

## 开发

```bash
uv run pytest        # 测试；桥接的集成测试会连接本机回环端口
uv run ruff check .
```

## 开发流程

本项目遵循 [全局 Constitution](https://github.com/pkulijing/coding-agent-config/blob/master/GLOBAL_AGENTS.md) 的开发流程。正式轮次先在当前模式中调查和审计划，无需切换原生 Plan 模式，批准后在 `docs/<N>-<中文主题>/PLAN.md` 保存完整计划。轻量改动由 `/quick` 自主验证并提交。

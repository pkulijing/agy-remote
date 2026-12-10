# agy-remote

Antigravity 的原生 Android 远程客户端，附带开发机端的桥接服务（常驻 `agy acp`，断线续传）。

## 目录结构

- `src/agy_remote/`：桥接服务。`EventLog`（带序号的环形缓冲）、`TokenStore`、`AgentProcess`（持有 `agy acp` 子进程）、`Bridge`（WebSocket 服务与握手）、`cli.py`（入口）。
- `tests/`：`fake_agent.py` 是测试用假 agent，按方法名控制行为；桥接测试连真实 WebSocket 的回环端口。
- `docs/<N>-<主题>/PLAN.md`：各轮批准版计划。

## 开发注意事项

- 桥接不解析 ACP 内容，只转发 JSON-RPC 并给 agent 输出编号；不要在桥接里依赖具体 ACP 方法。
- 事件日志只放内存。agent 进程重启即换 `epoch` 并清空日志，客户端必须走 `session/load` 重建，不要为此引入落盘。
- 同一时刻只允许一个客户端，新连接顶替旧连接；不要引入多客户端而不处理 JSON-RPC id 冲突和权限仲裁。
- 涉及真实 `agy` 或 tailnet 的验证只能在开发机上做；沙箱内跑测试，桥接集成测试需要放行本机回环连接。
- 协议实测依据：`session/load` 会回放历史，`session/resume` 不回放；同一个 `agy acp` 进程可以并发多个会话。

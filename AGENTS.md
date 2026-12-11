# agy-remote

Antigravity 的原生 Android 远程客户端，附带开发机端的桥接服务（常驻 `agy acp`，断线续传）。

## 目录结构

- `src/agy_remote/`：桥接服务（Python）。`EventLog`（带序号的环形缓冲）、`TokenStore`、`AgentProcess`（持有 `agy acp` 子进程）、`Bridge`（WebSocket 服务与握手）、`service.py`（macOS launchd 常驻，`agy-remote service`）、`cli.py`（入口）。
- `tests/`：桥接服务的测试。`fake_agent.py` 是测试用假 agent，按方法名控制行为；桥接测试连真实 WebSocket 的回环端口。
- `android/`：Android 客户端（Kotlin、Jetpack Compose，包名 `dev.agyremote.app`）。
  - `app/src/main/java/dev/agyremote/app/`：`protocol/`（桥接帧与 ACP 的解析和构造）、`client/`（`BridgeClient` 连接循环与重连、`OkHttpTransport`、`HostPolicy`）、`session/`（`RemoteController` 把连接与界面状态串起来、`SessionReducer` 把 ACP 事件归并成界面状态）、`ui/`（Compose 界面）、`data/`（Keystore 加密的设置存储）。
  - `app/src/test/`：JVM 单元测试；`resources/fixtures/` 是从真实桥接抓取并脱敏的 ACP 流量，测试靠它回放。
  - `app/src/androidTest/`：设备上的组件测试和端到端测试（后者默认跳过）。
- `docs/<N>-<主题>/PLAN.md`：各轮批准版计划。

## 开发注意事项

### 桥接服务

- 桥接不解析 ACP 内容，只转发 JSON-RPC 并给 agent 输出编号；不要在桥接里依赖具体 ACP 方法。
- 事件日志只放内存。agent 进程重启即换 `epoch` 并清空日志，客户端必须走 `session/load` 重建，不要为此引入落盘。
- 同一时刻只允许一个客户端，新连接顶替旧连接；不要引入多客户端而不处理 JSON-RPC id 冲突和权限仲裁。
- 涉及真实 `agy`、tailnet 或 launchd（`service`）的验证只能在 macOS 开发机上做；沙箱内跑测试，桥接集成测试需要放行本机回环连接。
- 协议实测依据：`session/load` 会回放历史，`session/resume` 不回放；同一个 `agy acp` 进程可以并发多个会话。

### Android 客户端

- 构建需要 JDK 17 和 Android SDK（`compileSdk` 37.2），用环境变量 `JAVA_HOME`、`ANDROID_HOME` 指定；命令见 README。
- 桥接是明文 `ws://`，网络安全配置整体放行明文（它的 `<domain>` 不支持 CIDR），所以**目标地址必须由代码里的 `HostPolicy` 限制**为 tailnet（`100.64.0.0/10`）、`*.ts.net`、回环；不要放宽它，也不要绕过它去连别的地址。
- 握手（`hello`/`welcome`）完成之前不能发任何别的帧：桥接把首帧不是 `hello` 的连接当作认证失败并永久关闭，客户端会进入不再重试的终态。`BridgeClient.request/notify/respond` 都要求已连接。
- 被顶替（关闭码 4001）和认证失败（4401）是终态，不自动重试，否则两个客户端会互相抢占。
- 已发出的请求在重连后保持挂起（响应会随补发到达），所以控制类请求必须带超时（`RemoteController.RPC_TIMEOUT_MS`），否则丢了一个响应就会永久占住初始化锁。`session/prompt` 一轮可能很久，不设超时。
- 一次连接对应一个连接级协程作用域，断开即整体取消；异步结果写回界面状态前要核对「还是不是当前连接、当前会话」。
- 桌面 App 创建的会话 `session/load` 会报 `Session not found`（两个会话仓库互相独立），`RemoteController` 回退到 `session/resume` 并提示历史不可见；这是 `agy acp` 的行为，不是客户端 bug。
- 取消一轮（`session/cancel`）时，要同时用 `cancelled` 结论答复所有挂起的权限请求。
- 测试夹具来自真实流量，提交前必须脱敏（会话标题、路径、用户名、skill 列表、token）。不要把真实 token 写进测试或文档。
- 设备测试（`connectedDebugAndroidTest`）结束后会卸载 App，设备上保存的连接信息会丢失。

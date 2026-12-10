# 桥接服务（round 0）

> 读者：agy-remote 的开发者与后续 Android 客户端作者 · 开发机端桥接服务做什么、协议长什么样、为什么这么取舍
> 来源：与用户对话（Antigravity 原生 Android 远程客户端，M0 协议验证结论）

## 目标

在开发机上常驻一个桥接服务，持有 `agy acp` 进程，通过 tailnet 上的 WebSocket 把它的 stdio 暴露给手机。客户端断线（锁屏、切网）期间 agent 继续工作，重连后按序号补发错过的事件，包括挂起的权限请求。

M0 实测依据：

- 经 SSH 直连 `agy acp`，硬断连接后任务被杀，直连不可行。
- 原型桥接下，客户端断线后 60 秒任务跑完，14 个事件按序号补发，挂起的权限请求在重连后应答成功。
- 不声明 `fs` / `terminal` 客户端能力，agent 正常在远端工作。
- `session/list` 能列出桌面 App 和 CLI 创建的会话。

## 关键决策

1. **WebSocket + JSON 文本帧**。握手：客户端首帧 `{"hello": {"token", "since", "epoch"}}`，服务端回 `{"welcome": {"epoch", "head"}}`，之后每帧 `{"seq": N, "msg": <agent 输出的 JSON-RPC>}`。客户端首帧之后发来的每一帧原样转给 agent。理由：Android 的 OkHttp 原生支持 WebSocket；桥接不解析 ACP 内容，ACP 升级时不用跟着改。
2. **`epoch`**：桥接进程（以及 agent 进程重启）时生成的随机 ID。客户端带来的 epoch 不匹配，或 `since` 早于环形缓冲的最小序号，服务端回 `{"resync_required": {...}}` 并重置 `since`，客户端改走 `session/load`。理由：让"桥接重启"和"断线太久"有明确处理，不静默丢事件。
3. **事件日志只放内存**（环形缓冲，默认 5 万条），不落盘。桥接重启意味着 agent 进程重启，落盘事件对应的进程已不存在，续传没有意义，重启后客户端用 `session/load` 重建。
4. **单客户端，新连接顶替旧连接**。多客户端会撞 JSON-RPC id，需要 id 改写和审批仲裁，复杂度不划算；手机换平板接着用，顶替已够。
5. **只监听 tailnet 地址，`ws://` + token，不自签 TLS**。Tailscale 链路已加密；Android 9+ 默认禁明文，客户端用网络安全配置只放行 `100.64.0.0/10`。需要 https 时可用 `tailscale serve` 反代，桥接不变。
6. **token** 存 `~/.config/agy-remote/token`（权限 0600），首次启动生成，`agy-remote token` 查看；不走命令行参数，避免出现在 `ps`；比较用常数时间。
7. **agent 进程按需拉起，崩溃自动重启并换 epoch**；`--agy-path` 指定可执行文件，因为 launchd 的 PATH 里没有 `~/.local/bin`。
8. 依赖只新增 `websockets`，其余标准库。
9. **绑定"所有网卡"需显式开关**：`serve` 的 `--host` 解析为 `0.0.0.0` / `::`（含 `0`、`::0` 等等价写法）时默认拒绝，需要 `--allow-all-interfaces`。理由：这个服务能驱动开发机上的 agent，不应因手滑暴露到公网网卡；这是计划外追加的安全默认值，按防手滑处理，不是安全边界。
10. **补发条件**：`since` 与 `epoch` 都给出才补发，缺任一个按全新客户端处理（只收实时事件）；`since` 类型不对按 `events_lost` 处理，让客户端重新同步。
11. **停机顺序**：先终止 agent，再等 WebSocket handler 退出。handler 可能正阻塞在向不再读 stdin 的 agent 写入，只有终止 agent 才能解除。`AgentProcess.stop()` 之后永久关闭，`send` 抛 `AgentStopped`。

## 实施提纲

代码结构（src 布局，一个核心类一个文件）：

- `event_log.py`：`EventLog`，环形缓冲、递增序号、`since` 查询。
- `token_store.py`：`TokenStore`，生成、读取、校验。
- `agent_process.py`：`AgentProcess`，拉起、按行读写 stdio、崩溃重启、epoch。
- `bridge.py`：`Bridge`，WebSocket 服务、握手、顶替旧连接、重放。
- `cli.py`：`serve`、`token` 子命令。

顺序（TDD，先写测试并看到失败）：

1. `EventLog`：序号递增、`since` 边界、溢出后 `since` 过旧。
2. `TokenStore`：首次生成、重复读取一致、权限 0600、错误 token 被拒。
3. `AgentProcess`：用假 agent（最小 ACP 子集的脚本）做夹具：启动、收发、崩溃重启、epoch 变化。
4. `Bridge` 集成测试（真实 WebSocket 连 `127.0.0.1` 随机端口）：错 token 被拒；断线后带 `since` 补发；断线期间 agent 仍在运行；新连接顶替旧连接；epoch 不匹配返回 `resync_required`；几 MB 的单行能通过。
5. 通过 `cli serve` 真实入口的 happy-path 编排测试。
6. 真机验证（开发机 100.100.34.127，uv 部署）：重跑 M0 的"断线 60 秒任务"和"离线权限请求"，实测 `session/load` 与 `resume` 的区别、一个 `agy acp` 进程能否同时服务多个会话。
7. 提交前走 review-loop，用 `/commit` 提交。

不在本轮范围：launchd / systemd 安装脚本与示例（README 目前只提示常驻时 `--agy-path` 要写绝对路径；示例待在开发机上实测后再写，不放未验证的配置）、推送通知、多客户端、Android 端。

## 验收

- `uv run pytest` 全绿，`uv run ruff check .` 干净。
- 真机：断线 60 秒后重连，事件完整补发，挂起的权限请求能应答，任务正常结束，与 M0 原型结果一致。
- 真实 `agy` 的验证本轮在开发机上用一次性脚本手动执行（断线续传、权限请求应答、`session/load` 与 `resume`、一进程多会话、SIGTERM 无孤儿进程），脚本未入库；仓库内的自动化测试全部使用假 agent。后续若要把真实 `agy` 验证入库，需做成默认跳过、设置环境变量才运行的测试。

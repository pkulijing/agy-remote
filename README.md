# agy-remote

Antigravity 的原生 Android 远程客户端，附带开发机端的桥接服务（常驻 `agy acp`，断线续传）。

## 目录结构

| 路径 | 内容 |
| --- | --- |
| `src/agy_remote/` | 开发机端桥接服务（Python） |
| `tests/` | 桥接服务的单元与集成测试；`fake_agent.py` 是说最小 ACP 子集的假 agent |
| `android/` | Android 客户端（Kotlin、Jetpack Compose） |
| `docs/<N>-<主题>/PLAN.md` | 每一轮开发的批准版计划 |

## 桥接服务

开发机上常驻一个进程，持有 `agy acp`，通过 WebSocket 把它的 stdio 暴露给手机。客户端断线（锁屏、切网）期间 agent 继续工作，重连后按序号补发错过的事件，包括挂起的权限请求。线协议见 [bridge.py](src/agy_remote/bridge.py) 顶部说明。

```bash
uv run agy-remote token                       # 查看（首次会生成）访问 token
uv run agy-remote serve --host <tailnet-ip> --port 8765 --agy-path /path/to/agy
```

- 只监听你指定的地址，建议填 tailnet IP；绑定 `0.0.0.0` 需要显式加 `--allow-all-interfaces`。
- token 保存在 `~/.config/agy-remote/token`（权限 0600），不通过命令行参数传递。
- 手动运行时 `--agy-path` 请写绝对路径：launchd 的 PATH 里没有 `~/.local/bin`。
- 同一时刻只有一个客户端，新连接会顶替旧连接。

### 常驻（macOS launchd）

```bash
uv tool install git+https://github.com/pkulijing/agy-remote   # 装到开发机，得到固定路径的 agy-remote
agy-remote service install --host <tailnet-ip> --agy-path /path/to/agy
agy-remote service status      # 运行中返回 0，否则 1
agy-remote service uninstall   # 停止并移除；token 保留
```

- `install` 会写 `~/Library/LaunchAgents/dev.agyremote.bridge.plist` 并启动，日志在 `~/Library/Logs/agy-remote.log`，完成后打印客户端要填的主机、端口和 token。重复执行会覆盖旧配置。
- 崩溃会自动拉起；启动时 Tailscale 还没就绪导致绑定失败，会每 10 秒重试。
- 这是 LaunchAgent（用户域）：agy 的登录凭据在你的用户目录里，必须以你的身份运行。所以**重启后要登录桌面才会启动**，需要无人值守的话请开自动登录。
- **靠代理上网的机器**：launchd 起的进程不继承终端里的 `HTTPS_PROXY` 等环境变量，`agy` 会因访问不到 Google 而报 `Authentication required`。`install` 会把代理写进 plist：给 `--proxy http://localhost:7897`（支持 `http`、`https`、`socks5`、`socks5h`），或在已设置了 `HTTP(S)_PROXY` / `ALL_PROXY` / `NO_PROXY` 的终端里直接运行（会继承）。通过 ssh 非交互执行时环境里没有代理，需要显式 `--proxy`。带代理的 plist 权限是 0600（代理 URL 可能含用户名密码），安装输出不回显代理地址；改代理就重新 `install`。
- 默认端口 8765；`--host` 必填，不会自动探测 tailnet 地址。plist 里只记录 token 文件的路径，不含 token 本身。
- 只支持 macOS。Linux 的 systemd 没有真机验证过，没有提供。
- 「重启后登录自启」只依赖 launchd 的 `RunAtLoad`，没有实际重启验证过。

## Android 客户端

连接桥接服务，查看会话、发提示词、批准或拒绝权限请求。平板横屏是「左会话列表、右对话」的双栏，竖屏和手机是单栏。

构建需要 JDK 17 和 Android SDK（`compileSdk` 37.2）。环境变量按你的安装位置设置：

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
export ANDROID_HOME=/opt/homebrew/share/android-commandlinetools
cd android
./gradlew :app:testDebugUnitTest        # JVM 单元测试
./gradlew :app:lintDebug
./gradlew :app:installDebug             # 装到已连接的设备
./gradlew :app:connectedDebugAndroidTest  # 设备上的组件测试（会在结束后卸载 App）
```

首次打开填桥接的主机、端口和 token。主机只接受 tailnet 地址（`100.64.0.0/10`）、`*.ts.net` 和 `localhost`；token 用 Android Keystore 加密保存。开发时设备连不到 tailnet，可以用 `adb reverse tcp:<端口> tcp:<端口>` 加本机转发，主机填 `localhost`。

端到端测试连接真实桥接，默认跳过，传参数才运行：

```bash
./gradlew :app:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=dev.agyremote.app.EndToEndTest \
  -Pandroid.testInstrumentationRunnerArguments.agyHost=<host> \
  -Pandroid.testInstrumentationRunnerArguments.agyPort=<port> \
  -Pandroid.testInstrumentationRunnerArguments.agyToken=<token>
```

测试夹具 `android/app/src/test/resources/fixtures/` 是从真实桥接抓取并脱敏的 ACP 流量。

### 后台与通知

app 配置好连接后会启动一个前台服务（常驻一条低打扰的「已连接」通知，带「断开」按钮），让连接在切到后台、锁屏后继续保持：

- agent 请求权限时弹通知，直接点「允许 / 拒绝」答复，不用打开 app；任何会话的请求都会通知，不只是当前打开的。点通知本体会打开对应会话。
- 一轮结束（完成、取消、出错）时弹一条通知。app 在前台时不弹，回到前台会撤掉权限通知。
- 切换网络（WiFi 与移动网络互切）后立刻重连，不等退避。
- 首次启动会请求通知权限（Android 13+）。设置页会显示通知是否开启，以及是否在电池优化白名单内：不在白名单时，息屏一段时间后系统可能冻结网络，连接会断，建议加入。
- 「断开」按钮只停止连接和服务，已保存的配置保留，下次打开 app 会自动重连；设置页的「清除已保存的连接信息」才会清掉配置。

已验证（Teclast T60Mini，Android 17，Tailscale 直连）：在 app 里发任务后回桌面，通知上点「允许」，开发机上文件被创建；点「拒绝」则不创建，并收到「已完成」通知；用 `adb shell dumpsys deviceidle force-idle` 强制进入深度休眠并息屏，后续权限请求的通知仍能到达。**没有验证**：厂商（Teclast）的杀后台策略、数小时级的真实 Doze、没有加白名单时的表现。

### 已知限制

- **桌面端创建的会话看不到历史**。开发机上有两个互相独立的会话仓库：`~/.gemini/antigravity-cli/`（`agy` 与 `agy acp` 使用）和 `~/.gemini/antigravity/`（桌面 App 使用）。`session/list` 会把两边合并列出，但 `session/load` 只在命令行那一侧找，所以桌面会话会报 `Session not found`（`agy acp` 日志：`trajectory … not found in any store`）。App 会自动回退到 `session/resume`：可以续接并继续发指令，只是没有历史，界面上有提示。通过手机新建的会话两者都支持。
- 把 `--app-data-dir` 指向桌面仓库会因为缺少登录凭据直接失败（`Authentication required`），要继续试需要改动桌面 App 的数据目录，本项目没有这样做。

## 桥接服务开发

```bash
uv run pytest        # 测试；桥接的集成测试会连接本机回环端口
uv run ruff check .
```

## 开发流程

本项目遵循 [全局 Constitution](https://github.com/pkulijing/coding-agent-config/blob/master/GLOBAL_AGENTS.md) 的开发流程。正式轮次先在当前模式中调查和审计划，无需切换原生 Plan 模式，批准后在 `docs/<N>-<中文主题>/PLAN.md` 保存完整计划。轻量改动由 `/quick` 自主验证并提交。

## 许可证

pkulijing 的原创代码、配置和文档采用 [MIT + NO CLAUDE (MITNC-1.0)](LICENSE)。第三方内容沿用各自的许可。Gradle Wrapper 等第三方工具保留其原有许可。

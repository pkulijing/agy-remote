# 安卓客户端核心切片（round 1）

> 读者：agy-remote 的开发者 · 安卓客户端第一轮做什么、为什么这么取舍、怎样验收
> 来源：与用户对话（继续 round 0 的桥接服务，开始做 Android 客户端）

## 目标

做一条端到端打通的纵向切片：安卓 App 连上开发机上的桥接服务，能看会话列表、打开已有会话并看到历史、发提示词并看到流式输出、批准或拒绝权限请求，断线后按序号补发。不求完整，求每一环都真实跑通。

调研依据：

- 验证设备：Teclast T60Mini 平板，Android 17（API 37），arm64，1600×2560、420dpi，折算竖屏约 609dp 宽、横屏约 976dp 宽，横屏适合双栏，竖屏单栏。
- 这台 Mac 起初没有 JDK 和 Android SDK，只有 `adb`；`dl.google.com`、`maven.google.com`、Gradle、Maven Central 都能直连，不需要镜像。
- 平板起初没有 Tailscale，开发初期用 `ssh -L` 加 `adb reverse` 把桥接端口转给平板的 `localhost`；后来平板装了 Tailscale，端到端与断网测试都直连开发机的 tailnet 地址。
- 桥接线协议见 `src/agy_remote/bridge.py` 顶部：`hello` / `welcome` / `{seq, msg}` / `resync_required`。
- Android 网络安全配置的 `<domain>` 只接受主机名和单个 IP，官方文档没有 CIDR，所以不能用它限制到 `100.64.0.0/10`。

## 关键决策

1. **技术栈**：Kotlin、Jetpack Compose、Material 3、OkHttp WebSocket、kotlinx.serialization、协程与 Flow。applicationId 用 `dev.agyremote.app`，minSdk 26。理由：标准、生态成熟。双栏用窗口宽度判断（≥ 840dp 时左列表右对话），不引入 material3-adaptive（实验性 API，这一轮用不到它的导航能力）。
2. **工程位置**：仓库的 `android/` 目录，与桥接服务同仓，协议改动可以一起提交。
3. **明文 ws:// 的处理**：`base-config` 允许明文，由 App 在代码里限制只连 `100.64.0.0/10`、`*.ts.net` 和回环地址，其他地址拒绝并提示。理由：网络安全配置无法表达 CIDR，Tailscale 链路本身加密。
4. **token 存储**：用 Android Keystore 加密后保存，不明文落盘。
5. **前台才连接**：后台保活和通知另开一轮。理由：它依赖前台服务和通知渠道，与协议核心是两件事，混在一起这一轮过大。
6. **事件解析宽松**：不认识的 `sessionUpdate` 类型保留原文并忽略，不崩溃，因为 ACP 会演进。
7. **先抓真实夹具再写解析**：在开发机上通过桥接跑几个典型任务（改已有文件、跑 shell 命令、读文件），抓下真实帧作为测试夹具，因为目前只见过「新建文件」的 diff。
8. **重连语义**：重连带 `since` 与 `epoch`；收到 `resync_required` 就对当前会话走 `session/load` 重建；指数退避。
9. **diff 先用带颜色的简单文本**，精细的 diff 查看器后续再做。
10. **桌面端创建的会话：`load` 找不到就回退到 `resume`**，界面提示「历史不能在这里查看，但可以继续对话」。理由：开发机上命令行与桌面 App 的会话仓库是两个目录，`session/list` 合并列出，`session/load` 只查命令行一侧（见 README「已知限制」）；尝试把 `--app-data-dir` 指向桌面仓库会因缺少登录凭据失败，继续试需要改动桌面 App 的数据目录，没有做。
11. **compileSdk 用 37.2，targetSdk 保持 36**。理由：Compose 1.13、OkHttp 5.5 的依赖要求 compileSdk ≥ 37.1；targetSdk 不跟进，避免在这一轮引入新的运行时行为变化。

## 实施提纲

1. 装工具链（需用户已确认）：`openjdk@17`（brew 公式；`temurin@17` 是 pkg 安装包，需要 sudo 密码，改用这个）、`android-commandlinetools`、`gradle`（仅用于生成 wrapper），再用 `sdkmanager` 装 platform-tools、platform、build-tools 并接受许可。不装模拟器，用平板。
2. 抓夹具：启动开发机上的桥接，跑改文件、跑命令、读文件三类任务，把帧存入 `android/` 的测试资源。
3. 建 Gradle 工程，版本以实施时的最新稳定版为准，以实际能构建为准。
4. 协议核心（纯 Kotlin，先写测试再实现）：帧编解码与 JSON-RPC 模型；`BridgeClient`（握手、补发、`resync_required`、重连退避）；`SessionReducer`（ACP 事件归并为界面状态：消息、思考、工具调用状态与 diff、挂起的权限请求、用量）。
5. 界面：连接设置页；会话列表（`session/list`，按工作目录分组）；对话页（流式文本、折叠思考、工具调用卡片、权限批准与拒绝、输入框、取消）；横屏双栏、竖屏单栏。
6. 平板上端到端验证。
7. 提交前走 review-loop，用 `/commit` 提交。

不在本轮范围：后台保活与通知、语音输入、精细 diff 查看器、多主机、扫码配对、签名发布。

## 验收

- `./gradlew test` 全绿，`./gradlew lint` 无错误；剩余警告是有意保留的（targetSdk 36 不跟进最新、Gradle 补丁版本提示）。
- `./gradlew connectedDebugAndroidTest` 在平板上通过。
- 平板上端到端：连开发机上的真实桥接（Tailscale 直连），新建会话、发提示词、批准一次权限请求、一轮结束，开发机上真的生成了文件；打开手机新建的已有会话能看到历史。
- 如实记录覆盖限制：
  - 真实 `agy` 只在手动端到端里验证，自动化测试用夹具和假服务。
  - 真实网络切换只做过一次粗略验证：用 adb 同时关闭平板 WiFi 与移动数据约 50 秒再恢复，App 自动重连并重新拉到会话列表；断网期间的界面状态没有截图留证，没有覆盖「断线时有 turn 在执行」。重连、补发、退避的细节由 JVM 单测和真实 OkHttp WebSocket 测试覆盖。
  - 桌面端创建的会话看不到历史（见关键决策 10）；`resume` 回退的真机界面效果由用户在平板上确认，逻辑由单测覆盖。

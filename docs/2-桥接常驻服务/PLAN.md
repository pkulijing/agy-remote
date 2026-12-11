# 桥接常驻服务（round 2）

> 读者：agy-remote 的开发者与使用者 · 开发机上的桥接怎样常驻、为什么这么取舍、怎样验收
> 来源：与用户对话（round 1 收尾后的下一步：让开发机上的 bridge 不再靠手动启动）

## 目标

开发机（macOS）上的 bridge 由 launchd 托管：登录后自动启动，崩溃自动拉起，启动时 Tailscale 还没就绪也能重试成功。提供 `agy-remote service install | status | uninstall` 一键管理，不再依赖 `/tmp` 里的手动部署。

## 现状

- bridge 由人手动 `uv run agy-remote serve …` 启动，部署目录与 token 都在 `/tmp`，重启即失。
- round 0 刻意没有写 launchd 配置（未在真机验证），README 只提示常驻时 `--agy-path` 要写绝对路径。

## 关键决策

1. **LaunchAgent（用户域），不是 LaunchDaemon**。agy 的登录凭据在用户目录，必须以用户身份运行。代价：重启后要登录桌面才会启动（开自动登录即可），写进 README。
2. **`--host` 必填，不自动探测 tailnet IP**。可靠探测要依赖 Tailscale CLI，各机器路径不同；填错只会绑定失败并重试，不会暴露到别的网卡。沿用 `serve` 已有的拒绝 `0.0.0.0` 规则：`install` 对未指定地址同样拒绝（除非显式 `--allow-all-interfaces`）。
3. **只支持 macOS launchd**。Linux systemd 没有真机可测，不写未验证的配置，README 标明未支持。
4. **`agy` 路径在安装时解析为绝对路径**（`--agy-path` 或 `shutil.which`），因为 launchd 的 PATH 里没有 `~/.local/bin`；plist 以 `<sys.executable> -m agy_remote.cli serve …` 启动，解释器是安装时当前进程的绝对路径，不依赖 PATH，也不依赖入口脚本位置。
5. **默认端口 8765**，token 使用默认的 `~/.config/agy-remote/token`；`install` 确保 token 存在并打印。
6. **安装方式**：仓库已公开，开发机用 `uv tool install git+https://github.com/pkulijing/agy-remote` 得到固定路径的 `agy-remote`。开发期间先用 rsync 部署工作树版本验证。
7. **launchctl 用现代子命令**：`bootstrap gui/<uid>`、`bootout`、`print`；重复 `install` 先 bootout 再 bootstrap，保证幂等。
8. **`WorkingDirectory` 设为用户 home**。launchd 默认工作目录是 `/`，agy 可能把它当工作区；home 是更合理的固定值（实测时发现，后补）。实测观察：以 `/` 为工作目录的常驻版，会话列表比此前手动启动的 bridge 多出了其他目录下的会话，原因没有做对照验证，不作结论。
9. **重复安装时等 bootout 卸载完成再 bootstrap**：真机上 `bootout` 返回后服务仍在卸载中，立刻 `bootstrap` 会报 `5: Input/output error`，所以轮询 `launchctl print` 直到查不到（最多约 20 秒（旧进程关 agy 子进程最多 5 秒，launchd 强杀超时 20 秒），超时仍继续，由 bootstrap 自己报错）。`uninstall` 同样等卸载完成再返回；`bootstrap` 失败时回滚（首次安装删除新 plist，重装恢复旧 plist 并尽力拉回旧服务）。
10. **plist 属性**：`RunAtLoad`、`KeepAlive`、`ThrottleInterval`（10 秒，避免 Tailscale 未起时空转）、日志写 `~/Library/Logs/agy-remote.log`。plist 里不含 token，只含 token 文件路径。

## 实施提纲

1. TDD 写 `src/agy_remote/service.py`：`build_plist(...)`（纯函数，用 `plistlib` 往返校验）、`install/uninstall/status`（launchctl 通过注入的 runner 调用）；参数校验（host 非空、非 unspecified、port 范围、agy 可执行）。
2. CLI 接入 `service` 子命令组及帮助。
3. review-loop，`/commit`。
4. 开发机实测：rsync 部署 → install → `kill -9` 验证自动拉起 → 平板重新配置并跑一轮 → uninstall 无残留 → 最终切换到常驻版本（旧的 `/tmp` bridge 停掉）。
5. 更新 README（安装、限制、卸载），`/finish`。

## 验收

- `uv run pytest`、`uv run ruff check .` 全绿；新增测试均先红后绿。
- 开发机实测：install 后 bridge 在监听；`kill -9` 后 launchd 在节流间隔内自动拉起；平板（Tailscale）重连并走通一轮；uninstall 后 `launchctl print` 查不到、plist 已删。
- 如实记录覆盖限制：**不重启开发机**，「重启后登录自启」只依赖 launchd 的 `RunAtLoad` 语义，未实测；Linux 不支持。
- 不在本轮范围：systemd、后台通知（后续轮）、Android 端改动。

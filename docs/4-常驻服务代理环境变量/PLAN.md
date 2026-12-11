# 常驻服务的代理环境变量（round 4）

> 读者：agy-remote 的开发者与使用者 · launchd 常驻的 bridge 怎样在需要代理才能访问 Google 的机器上工作
> 来源：与用户对话（round 3 真机验证时发现：launchd 版 bridge 报 `Authentication required`）

## 目标

在靠代理上网的开发机上，`agy-remote service install` 装出来的常驻 bridge 也能让 `agy acp` 访问 Google（OAuth 刷新、模型接口）。

## 现状与根因

- 实测：开发机终端里有 `HTTPS_PROXY=http://localhost:7897`（Clash），launchd 启动的进程不继承终端环境变量；`agy acp` 日志里 `oauth2.googleapis.com` 请求超时，session 请求全部 `auth_required`。
- 用同样的代理环境手动启动 bridge 后，一切正常（权限通知、批准、完成通知均通过）。

## 关键决策

1. **`service install` 把代理环境变量写进 plist 的 `EnvironmentVariables`**。来源有两个：显式的 `--proxy URL`（同时设置 `HTTP_PROXY`、`HTTPS_PROXY`、`ALL_PROXY` 及小写形式）；未给 `--proxy` 时，继承安装时进程环境里已有的 `HTTP(S)_PROXY`、`ALL_PROXY`、`NO_PROXY`（含小写）。理由：交互终端里直接 `agy-remote service install` 就是对的；通过 ssh 非交互执行时环境里没有代理，需要显式 `--proxy`。
2. **不自动探测系统代理**（`scutil --proxy`）。理由：Go 程序本来就不读系统代理，探测出的端口也未必是 HTTP 代理，猜错比不写更难排查。
3. **`--proxy` 校验**：只接受 `http://`、`https://`、`socks5://`、`socks5h://` 且带主机名的 URL，其余拒绝。理由：防止把拼写错误写进常驻配置。
4. **代理 URL 可能带用户名密码**：写了代理环境变量的 plist 在写入内容之前权限就是 0600（不是先写后改），校验失败的报错也不回显 URL，`install` 的输出里不回显代理地址，只提示「已写入 N 个代理环境变量」。没有代理时行为与之前完全一致。
5. **`status` 之外不新增子命令**。想改代理就重新 `install`（本来就是覆盖式、幂等的）。

## 实施提纲

1. TDD：`build_plist` 接受环境变量字典，非空才写 `EnvironmentVariables`；`install` 的 `proxy` 参数与环境继承（注入 `environ`）；非法 `--proxy` 被拒；plist 权限；CLI 参数解析。
2. README 的「常驻」小节补代理说明。
3. review-loop，`/commit`；真机上重装常驻服务并验证 agent 能访问 Google，再换掉手动启动的 bridge。

## 验收

- `uv run pytest`、`ruff` 全绿；新增测试先红后绿。
- 真机：在开发机上用 `--proxy` 重新 `install`，launchd 版 bridge 下平板能新建会话、拿到权限请求并批准成功（不再报 `Authentication required`）。
- 如实记录：代理软件（Clash）本身掉线时 agent 依然不可用，这不在本轮范围。

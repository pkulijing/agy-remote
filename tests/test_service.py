import plistlib
import stat
import subprocess
import sys

import pytest

from agy_remote import service
from agy_remote.cli import build_parser
from agy_remote.service import LaunchdService, ServiceError, build_plist


class FakeLaunchctl:
    """记录每次 launchctl 调用，按子命令返回预设结果。"""

    def __init__(self):
        self.calls: list[list[str]] = []
        # 默认：服务未加载（print 查不到），其余子命令成功
        self.results: dict[str, subprocess.CompletedProcess] = {
            "print": subprocess.CompletedProcess([], 113, "", "Could not find service")
        }

    def __call__(self, argv: list[str]) -> subprocess.CompletedProcess:
        self.calls.append(argv)
        return self.results.get(argv[1], subprocess.CompletedProcess(argv, 0, "", ""))

    def verbs(self) -> list[str]:
        return [c[1] for c in self.calls]


@pytest.fixture
def agy(tmp_path):
    p = tmp_path / "bin" / "agy"
    p.parent.mkdir()
    p.write_text("#!/bin/sh\n")
    p.chmod(0o755)
    return p


@pytest.fixture
def home(tmp_path):
    h = tmp_path / "home"
    h.mkdir()
    return h


def make_service(home, fake, platform="darwin"):
    return LaunchdService(run=fake, uid=501, home=home, platform=platform, sleep=lambda _s: None)


def install(svc, agy, **kw):
    args = {"host": "100.100.34.127", "port": 8765, "agy_path": str(agy)}
    args.update(kw)
    return svc.install(**args)


# ---- plist 内容 ----


def test_plist_runs_serve_with_absolute_paths_and_keeps_alive(tmp_path):
    d = build_plist(
        python="/opt/py/bin/python3",
        host="100.100.34.127",
        port=8765,
        agy_path="/Users/x/.local/bin/agy",
        token_file=tmp_path / "token",
        log_path=tmp_path / "bridge.log",
        allow_all_interfaces=False,
        working_dir=tmp_path,
    )
    parsed = plistlib.loads(plistlib.dumps(d))
    assert parsed["Label"] == service.LABEL
    assert parsed["ProgramArguments"] == [
        "/opt/py/bin/python3", "-m", "agy_remote.cli", "serve",
        "--host", "100.100.34.127", "--port", "8765",
        "--agy-path", "/Users/x/.local/bin/agy",
        "--token-file", str(tmp_path / "token"),
    ]  # fmt: skip
    assert parsed["RunAtLoad"] is True
    assert parsed["KeepAlive"] is True
    assert parsed["ThrottleInterval"] == 10
    assert parsed["StandardOutPath"] == str(tmp_path / "bridge.log")
    assert parsed["StandardErrorPath"] == str(tmp_path / "bridge.log")


def test_plist_never_contains_the_token_value(tmp_path):
    token_file = tmp_path / "token"
    token_file.write_text("SECRET-TOKEN-VALUE\n")
    d = build_plist(
        python="/p", host="127.0.0.1", port=1, agy_path="/a",
        token_file=token_file, log_path=tmp_path / "l", allow_all_interfaces=False,
        working_dir=tmp_path,
    )  # fmt: skip
    assert b"SECRET-TOKEN-VALUE" not in plistlib.dumps(d)


def test_plist_passes_allow_all_interfaces_only_when_asked(tmp_path):
    kw = {
        "python": "/p",
        "host": "0.0.0.0",
        "port": 1,
        "agy_path": "/a",
        "token_file": tmp_path / "t",
        "log_path": tmp_path / "l",
        "working_dir": tmp_path,
    }
    assert (
        "--allow-all-interfaces" in build_plist(allow_all_interfaces=True, **kw)["ProgramArguments"]
    )
    assert (
        "--allow-all-interfaces"
        not in build_plist(allow_all_interfaces=False, **kw)["ProgramArguments"]
    )


# ---- install ----


def test_plist_runs_in_the_home_directory_not_root(home, agy):
    install(make_service(home, FakeLaunchctl()), agy)
    plist = home / "Library" / "LaunchAgents" / f"{service.LABEL}.plist"
    # launchd 默认工作目录是 /，agy 会把它当成工作区，session/list 也按它取范围
    assert plistlib.loads(plist.read_bytes())["WorkingDirectory"] == str(home)


def test_install_writes_plist_and_bootstraps(home, agy):
    fake = FakeLaunchctl()
    info = install(make_service(home, fake), agy)

    plist = home / "Library" / "LaunchAgents" / f"{service.LABEL}.plist"
    assert plist.is_file()
    assert info.plist == plist
    assert plistlib.loads(plist.read_bytes())["Label"] == service.LABEL
    assert fake.calls[-1] == ["launchctl", "bootstrap", "gui/501", str(plist)]


def test_install_is_idempotent_and_boots_out_the_old_one_first(home, agy):
    fake = FakeLaunchctl()
    svc = make_service(home, fake)
    install(svc, agy)
    fake.calls.clear()
    install(svc, agy, port=9000)
    assert fake.verbs() == ["bootout", "print", "bootstrap"]
    assert fake.calls[0][2] == f"gui/501/{service.LABEL}"
    plist = home / "Library" / "LaunchAgents" / f"{service.LABEL}.plist"
    assert "9000" in plistlib.loads(plist.read_bytes())["ProgramArguments"]


def test_reinstall_waits_for_bootout_to_finish_before_bootstrapping(home, agy):
    """真机上 bootout 返回后服务仍在卸载中，立刻 bootstrap 会报 5: Input/output error。"""
    fake = FakeLaunchctl()
    svc = make_service(home, fake)
    install(svc, agy)
    fake.calls.clear()
    still_loaded = [3]  # bootout 之后 print 还会有 3 次显示仍已加载

    def run(argv):
        fake.calls.append(argv)
        if argv[1] == "print":
            if still_loaded[0] > 0:
                still_loaded[0] -= 1
                return subprocess.CompletedProcess(argv, 0, PRINT_RUNNING, "")
            return subprocess.CompletedProcess(argv, 113, "", "Could not find service")
        return subprocess.CompletedProcess(argv, 0, "", "")

    install(make_service(home, run), agy)
    verbs = fake.verbs()
    assert verbs[0] == "bootout" and verbs[-1] == "bootstrap"
    assert verbs.count("print") == 4  # 3 次仍已加载 + 1 次确认卸载完成
    assert all(v == "print" for v in verbs[1:-1])


def test_install_gives_up_waiting_if_the_old_service_never_unloads(home, agy):
    fake = FakeLaunchctl()
    fake.results["print"] = subprocess.CompletedProcess([], 0, PRINT_RUNNING, "")
    install(make_service(home, fake), agy)  # 仍会尝试 bootstrap，由 launchctl 自己报错
    assert fake.verbs()[-1] == "bootstrap"


def test_failed_first_install_leaves_no_autostart_plist_behind(home, agy):
    fake = FakeLaunchctl()
    fake.results["bootstrap"] = subprocess.CompletedProcess([], 5, "", "Bootstrap failed: 5")
    with pytest.raises(ServiceError):
        install(make_service(home, fake), agy)
    # 残留的 plist 会在下次登录时被 launchd 静默拉起一个「安装失败」的服务
    assert not (home / "Library" / "LaunchAgents" / f"{service.LABEL}.plist").exists()


def test_failed_reinstall_restores_the_previous_plist_and_tries_to_bring_it_back(home, agy):
    fake = FakeLaunchctl()
    svc = make_service(home, fake)
    install(svc, agy, port=8765)
    plist = home / "Library" / "LaunchAgents" / f"{service.LABEL}.plist"
    old = plist.read_bytes()
    fake.calls.clear()
    results = iter([0, 5, 0])  # bootout 成功、新配置 bootstrap 失败、旧配置 bootstrap 成功

    def run(argv):
        fake.calls.append(argv)
        if argv[1] == "bootstrap":
            return subprocess.CompletedProcess(argv, next(results), "", "Bootstrap failed: 5")
        if argv[1] == "bootout":
            next(results)
        if argv[1] == "print":
            return subprocess.CompletedProcess(argv, 113, "", "")
        return subprocess.CompletedProcess(argv, 0, "", "")

    with pytest.raises(ServiceError, match="Bootstrap failed"):
        install(make_service(home, run), agy, port=9000)
    assert plist.read_bytes() == old
    assert fake.verbs().count("bootstrap") == 2  # 第二次是把旧服务拉回来


def test_install_creates_the_token_with_owner_only_permissions(home, agy):
    info = install(make_service(home, FakeLaunchctl()), agy)
    token_file = home / ".config" / "agy-remote" / "token"
    assert info.token == token_file.read_text().strip()
    assert stat.S_IMODE(token_file.stat().st_mode) == 0o600


def test_install_keeps_an_existing_token(home, agy):
    token_file = home / ".config" / "agy-remote" / "token"
    token_file.parent.mkdir(parents=True)
    token_file.write_text("existing\n")
    info = install(make_service(home, FakeLaunchctl()), agy)
    assert info.token == "existing"


def test_install_creates_the_log_directory(home, agy):
    install(make_service(home, FakeLaunchctl()), agy)
    assert (home / "Library" / "Logs").is_dir()


@pytest.mark.parametrize("host", ["", "0.0.0.0", "::", "0", "::0"])
def test_install_refuses_unspecified_hosts_without_the_flag(home, agy, host):
    fake = FakeLaunchctl()
    with pytest.raises(ServiceError, match="host"):
        install(make_service(home, fake), agy, host=host)
    assert fake.calls == []
    assert not (home / "Library").exists()


def test_install_allows_unspecified_host_with_explicit_flag(home, agy):
    install(make_service(home, FakeLaunchctl()), agy, host="0.0.0.0", allow_all_interfaces=True)


@pytest.mark.parametrize("port", [0, -1, 65536])
def test_install_rejects_invalid_ports(home, agy, port):
    with pytest.raises(ServiceError, match="port"):
        install(make_service(home, FakeLaunchctl()), agy, port=port)


def test_install_rejects_a_missing_or_non_executable_agy(home, tmp_path):
    svc = make_service(home, FakeLaunchctl())
    with pytest.raises(ServiceError, match="agy"):
        install(svc, tmp_path / "nope")
    plain = tmp_path / "plain"
    plain.write_text("x")
    plain.chmod(0o644)
    with pytest.raises(ServiceError, match="agy"):
        install(svc, plain)


def test_install_resolves_agy_from_path_to_an_absolute_path(home, agy, monkeypatch):
    monkeypatch.setenv("PATH", str(agy.parent))
    install(make_service(home, FakeLaunchctl()), "agy")
    plist = home / "Library" / "LaunchAgents" / f"{service.LABEL}.plist"
    args = plistlib.loads(plist.read_bytes())["ProgramArguments"]
    assert args[args.index("--agy-path") + 1] == str(agy)


def test_install_reports_launchctl_failure_with_its_stderr(home, agy):
    fake = FakeLaunchctl()
    fake.results["bootstrap"] = subprocess.CompletedProcess([], 5, "", "Bootstrap failed: 5")
    with pytest.raises(ServiceError, match="Bootstrap failed: 5"):
        install(make_service(home, fake), agy)


def test_install_refuses_on_non_macos(home, agy):
    fake = FakeLaunchctl()
    with pytest.raises(ServiceError, match="macOS"):
        install(make_service(home, fake, platform="linux"), agy)
    assert fake.calls == []


# ---- uninstall / status ----


def test_uninstall_boots_out_and_removes_the_plist_but_keeps_the_token(home, agy):
    fake = FakeLaunchctl()
    svc = make_service(home, fake)
    install(svc, agy)
    fake.calls.clear()
    assert svc.uninstall() is True
    assert fake.verbs() == ["bootout", "print"]  # 等到确认卸载完成才返回
    assert not (home / "Library" / "LaunchAgents" / f"{service.LABEL}.plist").exists()
    assert (home / ".config" / "agy-remote" / "token").exists()


def test_uninstall_when_nothing_is_installed_is_a_quiet_no_op(home):
    fake = FakeLaunchctl()
    fake.results["bootout"] = subprocess.CompletedProcess([], 113, "", "Could not find service")
    assert make_service(home, fake).uninstall() is False


def test_uninstall_still_removes_the_plist_if_the_service_was_not_loaded(home, agy):
    fake = FakeLaunchctl()
    svc = make_service(home, fake)
    install(svc, agy)
    fake.results["bootout"] = subprocess.CompletedProcess([], 113, "", "Could not find service")
    assert svc.uninstall() is True
    assert not (home / "Library" / "LaunchAgents" / f"{service.LABEL}.plist").exists()


PRINT_RUNNING = """dev.agyremote.bridge = {
\tactive count = 1
\tstate = running
\tpid = 4242
}"""

PRINT_WAITING = """dev.agyremote.bridge = {
\tstate = not running
\tlast exit code = 9
}"""


def test_status_reports_running_with_pid(home):
    fake = FakeLaunchctl()
    fake.results["print"] = subprocess.CompletedProcess([], 0, PRINT_RUNNING, "")
    st = make_service(home, fake).status()
    assert (st.loaded, st.running, st.pid) == (True, True, 4242)
    assert fake.calls[0] == ["launchctl", "print", f"gui/501/{service.LABEL}"]


def test_status_reports_loaded_but_not_running(home):
    fake = FakeLaunchctl()
    fake.results["print"] = subprocess.CompletedProcess([], 0, PRINT_WAITING, "")
    st = make_service(home, fake).status()
    assert (st.loaded, st.running, st.pid) == (True, False, None)


def test_status_reports_not_loaded(home):
    fake = FakeLaunchctl()
    fake.results["print"] = subprocess.CompletedProcess([], 113, "", "Could not find service")
    st = make_service(home, fake).status()
    assert (st.loaded, st.running, st.pid) == (False, False, None)


# ---- CLI ----


def test_cli_parses_service_subcommands():
    p = build_parser()
    a = p.parse_args(["service", "install", "--host", "100.1.2.3"])
    assert (a.command, a.service_command, a.host, a.port) == (
        "service",
        "install",
        "100.1.2.3",
        8765,
    )
    assert p.parse_args(["service", "status"]).service_command == "status"
    assert p.parse_args(["service", "uninstall"]).service_command == "uninstall"


def test_cli_service_install_requires_host(capsys):
    with pytest.raises(SystemExit):
        build_parser().parse_args(["service", "install"])
    assert "--host" in capsys.readouterr().err


def test_service_module_uses_the_current_interpreter():
    assert service.current_python() == sys.executable

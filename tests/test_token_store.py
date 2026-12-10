import os
import stat

from agy_remote.token_store import TokenStore


def test_creates_token_on_first_use(tmp_path):
    path = tmp_path / "cfg" / "token"
    token = TokenStore(path).load_or_create()
    assert len(token) >= 32
    assert path.read_text().strip() == token


def test_token_file_is_private(tmp_path):
    path = tmp_path / "token"
    TokenStore(path).load_or_create()
    assert stat.S_IMODE(os.stat(path).st_mode) == 0o600


def test_second_load_returns_same_token(tmp_path):
    path = tmp_path / "token"
    first = TokenStore(path).load_or_create()
    second = TokenStore(path).load_or_create()
    assert first == second


def test_verify_accepts_correct_and_rejects_wrong(tmp_path):
    store = TokenStore(tmp_path / "token")
    token = store.load_or_create()
    assert store.verify(token) is True
    assert store.verify(token + "x") is False
    assert store.verify("") is False
    assert store.verify(None) is False


def test_blank_existing_file_is_regenerated(tmp_path):
    path = tmp_path / "token"
    path.write_text("\n")
    token = TokenStore(path).load_or_create()
    assert token
    assert path.read_text().strip() == token

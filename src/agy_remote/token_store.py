"""桥接服务的访问 token：首次使用时生成，落盘为 0600 文件。"""

import hmac
import os
import secrets
from pathlib import Path


class TokenStore:
    def __init__(self, path: Path) -> None:
        self._path = Path(path)
        self._token: str | None = None

    def load_or_create(self) -> str:
        if self._token is None:
            self._token = self._read() or self._create()
        return self._token

    def verify(self, candidate: object) -> bool:
        if not isinstance(candidate, str) or not candidate:
            return False
        return hmac.compare_digest(candidate.encode(), self.load_or_create().encode())

    def _read(self) -> str | None:
        try:
            return self._path.read_text().strip() or None
        except FileNotFoundError:
            return None

    def _create(self) -> str:
        token = secrets.token_urlsafe(32)
        self._path.parent.mkdir(parents=True, exist_ok=True)
        # 先以 0600 创建再写入，避免出现过一瞬间可被他人读取的文件
        fd = os.open(self._path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w") as f:
            f.write(token + "\n")
        os.chmod(self._path, 0o600)
        return token

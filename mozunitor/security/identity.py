"""节点身份、密钥与文件 ACL。

- 节点签名密钥：Ed25519（配对/审计用）。
- 本地管理 token：32 B 随机值，落 `.state/local-token`，ACL 收紧。
- launch token：壳启动时生成，仅内存。
"""
from __future__ import annotations

import base64
import getpass
import hashlib
import hmac
import os
import subprocess
import sys
from dataclasses import dataclass
from pathlib import Path

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey


def b64u(raw: bytes) -> str:
    return base64.urlsafe_b64encode(raw).decode("ascii").rstrip("=")


def unb64u(text: str) -> bytes:
    return base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))


def random_token(nbytes: int = 32) -> str:
    return b64u(os.urandom(nbytes))


def sha256_hex(raw: bytes) -> str:
    return hashlib.sha256(raw).hexdigest()


LAST_ACL_ERROR = ""


def _run_icacls(args: list[str]) -> bool:
    global LAST_ACL_ERROR
    try:
        proc = subprocess.run(
            ["icacls", *args], capture_output=True, text=True, timeout=60,
            check=False, encoding="mbcs", errors="replace",
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        if proc.returncode == 0:
            LAST_ACL_ERROR = ""
            return True
        detail = (proc.stderr or proc.stdout or "").strip().splitlines()
        LAST_ACL_ERROR = f"exit={proc.returncode} {detail[-1] if detail else ''}".strip()
        return False
    except (OSError, subprocess.SubprocessError) as exc:
        LAST_ACL_ERROR = f"{type(exc).__name__}: {exc}"
        return False


def _principal() -> str:
    """当前登录主体的 icacls 写法；优先用 SID，避免 WORKGROUP 账号名解析不上。"""
    try:
        proc = subprocess.run(
            ["whoami", "/user", "/fo", "csv", "/nh"],
            capture_output=True, text=True, timeout=10, check=False,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        parts = [p.strip().strip('"') for p in (proc.stdout or "").split(",")]
        if proc.returncode == 0 and len(parts) >= 2 and parts[1].upper().startswith("S-1-"):
            return "*" + parts[1]
    except (OSError, subprocess.SubprocessError):
        pass
    user = getpass.getuser()
    domain = os.environ.get("USERDOMAIN") or ""
    return f"{domain}\\{user}" if domain else user


def harden_file(path: Path) -> bool:
    """把文件 ACL 收紧到当前用户 + SYSTEM + Administrators，并去掉继承。

    Windows 上用 icacls（Python 的 chmod 在 Windows 上只改只读位，改不了 ACL）。
    非 Windows 或调用失败返回 False，由调用方决定是否降级并告警。
    """
    path = Path(path)
    if os.name != "nt":
        path.chmod(0o600)
        return True
    return _run_icacls([str(path), "/inheritance:r",
                        "/grant:r", f"{_principal()}:(F)",
                        "SYSTEM:(F)", "Administrators:(F)"])


def harden_dir(path: Path) -> bool:
    """把目录 ACL 收紧到当前用户 + SYSTEM + Administrators（子项靠继承更新）。

    状态目录里有节点私钥、TLS 私钥、账号派生密钥与各类 token；默认继承的
    ``Authenticated Users: Modify`` 会让同机其他用户直接读到这些文件。
    """
    path = Path(path)
    if os.name != "nt":
        path.chmod(0o700)
        return True
    return _run_icacls([str(path), "/inheritance:r",
                        "/grant:r", f"{_principal()}:(OI)(CI)F",
                        "SYSTEM:(OI)(CI)F", "Administrators:(OI)(CI)F"])


@dataclass(frozen=True, slots=True)
class LocalToken:
    path: Path

    def load(self) -> str:
        return self.path.read_text(encoding="utf-8").strip()

    def rotate(self) -> str:
        token = random_token()
        self.path.parent.mkdir(parents=True, exist_ok=True)
        self.path.write_text(token + "\n", encoding="utf-8")
        harden_file(self.path)
        return token

    def ensure(self) -> str:
        try:
            token = self.load()
            if token:
                return token
        except OSError:
            pass
        return self.rotate()

    def verify(self, candidate: str) -> bool:
        try:
            return hmac.compare_digest(str(candidate or ""), self.load())
        except OSError:
            return False


class NodeIdentity:
    """节点身份：Ed25519 私钥 + 公钥指纹；首次运行生成并收紧 ACL。"""

    def __init__(self, state_dir: Path):
        self.dir = Path(state_dir) / "identity"
        self.key_path = self.dir / "node-ed25519.pem"
        self.pub_path = self.dir / "node-ed25519.pub.pem"
        self._key: Ed25519PrivateKey | None = None

    def ensure(self) -> "NodeIdentity":
        self.dir.mkdir(parents=True, exist_ok=True)
        if not self.key_path.exists():
            key = Ed25519PrivateKey.generate()
            pem = key.private_bytes(
                encoding=serialization.Encoding.PEM,
                format=serialization.PrivateFormat.PKCS8,
                encryption_algorithm=serialization.NoEncryption(),
            )
            self.key_path.write_bytes(pem)
            harden_file(self.key_path)
            self.pub_path.write_bytes(key.public_key().public_bytes(
                encoding=serialization.Encoding.PEM,
                format=serialization.PublicFormat.SubjectPublicKeyInfo,
            ))
        self._key = serialization.load_pem_private_key(
            self.key_path.read_bytes(), password=None)
        return self

    @property
    def key(self) -> Ed25519PrivateKey:
        if self._key is None:
            self.ensure()
        assert self._key is not None
        return self._key

    def public_pem(self) -> bytes:
        return self.key.public_key().public_bytes(
            encoding=serialization.Encoding.PEM,
            format=serialization.PublicFormat.SubjectPublicKeyInfo,
        )

    def fingerprint(self) -> str:
        """公钥 DER 的 SHA256 指纹（十六进制，分组展示由 UI 负责）。"""
        return sha256_hex(self.key.public_key().public_bytes(
            encoding=serialization.Encoding.DER,
            format=serialization.PublicFormat.SubjectPublicKeyInfo,
        ))

    def sign(self, data: bytes) -> bytes:
        return self.key.sign(data)

    def verify(self, signature: bytes, data: bytes, public_pem: bytes) -> bool:
        from cryptography.exceptions import InvalidSignature
        from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey

        try:
            pub = serialization.load_pem_public_key(public_pem)
            assert isinstance(pub, Ed25519PublicKey)
            pub.verify(signature, data)
            return True
        except (InvalidSignature, ValueError, TypeError):
            return False

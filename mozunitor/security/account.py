"""本机账号：mesh 的 read/control 派生密钥与本地登录校验。

依据 `docs/SPEC-1.2.md` §4.1：
- `read_key = PBKDF2-SHA256(username, READ_SALT, 200k)`：同用户名即同组，只读。
- `control_key = PBKDF2-SHA256(password, CONTROL_SALT, 200k)`：同口令即同组，可控制。
- `login = scrypt(password)`（复用 `passwords.py`）：只服务本机登录，不参与 mesh。

账号文件 `.state/account.json` 用临时文件 + `os.replace` 原子写并收紧 ACL；
密钥与口令哈希只出现在该文件与内存，不进日志、不进 `public()`。
"""
from __future__ import annotations

import hashlib
import hmac
import json
import os
import threading
import time
from dataclasses import dataclass
from pathlib import Path

from .identity import b64u, harden_file, unb64u
from .passwords import hash_password, verify_password

USERNAME_MIN = 8
USERNAME_MAX = 64
PASSWORD_MIN = 8
KEY_LEN = 32
PBKDF2_ITERATIONS = 200_000
READ_SALT = b"mozu-mesh-read-v1"
CONTROL_SALT = b"mozu-mesh-control-v1"
PROOF_VERSION = "1"
PROOF_KINDS = ("read", "control", "server")


class AccountError(ValueError):
    """账号参数或状态不合法；消息面向用户，不含密钥。"""


def derive_read_key(username: str) -> bytes:
    """用户名 → read 密钥（同名即同组，只读）。"""
    if not isinstance(username, str) or not username:
        raise AccountError("用户名不能为空")
    return hashlib.pbkdf2_hmac("sha256", username.encode("utf-8"), READ_SALT,
                               PBKDF2_ITERATIONS, dklen=KEY_LEN)


def derive_control_key(password: str) -> bytes:
    """口令 → control 密钥（同口令即同组，可控制）。"""
    if not isinstance(password, str) or not password:
        raise AccountError("口令不能为空")
    return hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), CONTROL_SALT,
                               PBKDF2_ITERATIONS, dklen=KEY_LEN)


def make_proof(key: bytes, kind: str, nonce: str, client_id: str, client_fp: str,
               server_id: str) -> str:
    """HMAC-SHA256(key, f"{kind}|1|{nonce}|{client_id}|{client_fp}|{server_id}") 的 hex。

    `client_fp` 原样参与拼接：两端必须使用同一字符串（大小写一致），否则证明不匹配。
    """
    if not isinstance(key, (bytes, bytearray)) or not key:
        raise AccountError("缺少证明密钥")
    if kind not in PROOF_KINDS:
        raise AccountError("未知证明类型")
    message = f"{kind}|{PROOF_VERSION}|{nonce}|{client_id}|{client_fp}|{server_id}"
    return hmac.new(bytes(key), message.encode("utf-8"), hashlib.sha256).hexdigest()


def _check_username(username: object) -> str:
    if not isinstance(username, str):
        raise AccountError("用户名必须是字符串")
    if not USERNAME_MIN <= len(username) <= USERNAME_MAX:
        raise AccountError(f"用户名长度须为 {USERNAME_MIN}–{USERNAME_MAX} 字符")
    if any(ch.isspace() for ch in username) or not all(ch.isprintable() for ch in username):
        raise AccountError("用户名只能是可打印字符且不含空白")
    return username


def _check_password(password: object) -> str:
    if not isinstance(password, str):
        raise AccountError("口令必须是字符串")
    if len(password) < PASSWORD_MIN:
        raise AccountError(f"口令至少 {PASSWORD_MIN} 个字符")
    return password


@dataclass(frozen=True, slots=True)
class Account:
    read_key: bytes      # 32 B，PBKDF2-SHA256(username, READ_SALT)
    control_key: bytes   # 32 B，PBKDF2-SHA256(password, CONTROL_SALT)
    login: dict          # passwords.hash_password(password) 的 scrypt 记录
    created: float
    rotated: float
    username_len: int = 0  # 仅供 public() 展示长度；用户名本身不落盘


class AccountStore:
    """账号记录：进程内缓存 + 原子落盘；所有读写走同一把可重入锁。"""

    def __init__(self, state_dir: Path):
        self.path = Path(state_dir) / "account.json"
        self._lock = threading.RLock()
        self._account: Account | None = None
        self._load()

    # ---------------------------------------------------------------- 持久化
    def _load(self) -> None:
        try:
            raw = json.loads(self.path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            self._account = None
            return
        self._account = self._decode(raw)

    @staticmethod
    def _decode(raw: object) -> Account | None:
        if not isinstance(raw, dict) or raw.get("version") != 1:
            return None
        try:
            read_key = unb64u(str(raw["read_key"]))
            control_key = unb64u(str(raw["control_key"]))
            login = raw["login"]
            created = float(raw["created"])
            rotated = float(raw["rotated"])
            username_len = int(raw.get("username_len") or 0)
        except (KeyError, TypeError, ValueError):
            return None
        if len(read_key) != KEY_LEN or len(control_key) != KEY_LEN:
            return None
        if not isinstance(login, dict):
            return None
        return Account(read_key=read_key, control_key=control_key, login=dict(login),
                       created=created, rotated=rotated, username_len=username_len)

    def _save_locked(self, account: Account) -> None:
        payload = {
            "version": 1,
            "read_key": b64u(account.read_key),
            "control_key": b64u(account.control_key),
            "login": account.login,
            "created": account.created,
            "rotated": account.rotated,
            "username_len": account.username_len,
        }
        self.path.parent.mkdir(parents=True, exist_ok=True)
        tmp = self.path.with_name(self.path.name + ".tmp")
        tmp.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
        os.replace(tmp, self.path)
        harden_file(self.path)
        self._account = account

    # ---------------------------------------------------------------- 查询
    def exists(self) -> bool:
        with self._lock:
            return self._account is not None

    def get(self) -> Account | None:
        with self._lock:
            return self._account

    # ---------------------------------------------------------------- 写入
    def create(self, username: str, password: str, *, now: float | None = None) -> Account:
        """首次创建账号；已存在则抛 AccountError（轮换用 rotate）。"""
        username = _check_username(username)
        password = _check_password(password)
        ts = time.time() if now is None else float(now)
        with self._lock:
            if self._account is not None:
                raise AccountError("账号已存在，请用 rotate 轮换")
            account = Account(
                read_key=derive_read_key(username),
                control_key=derive_control_key(password),
                login=hash_password(password),
                created=ts,
                rotated=ts,
                username_len=len(username),
            )
            self._save_locked(account)
            return account

    def rotate(self, username: str, password: str, *, now: float | None = None) -> Account:
        """轮换用户名与口令；保留原 created 时间。"""
        username = _check_username(username)
        password = _check_password(password)
        ts = time.time() if now is None else float(now)
        with self._lock:
            if self._account is None:
                raise AccountError("账号尚未创建")
            account = Account(
                read_key=derive_read_key(username),
                control_key=derive_control_key(password),
                login=hash_password(password),
                created=self._account.created,
                rotated=ts,
                username_len=len(username),
            )
            self._save_locked(account)
            return account

    # ---------------------------------------------------------------- 本地登录
    def verify_login(self, username: str, password: str) -> str | None:
        """用户名 + 口令 → 'write'；仅用户名（password 为空）→ 'read'；错误 → None。"""
        account = self.get()
        if account is None or not isinstance(username, str) or not username:
            return None
        try:
            read_key = derive_read_key(username)
        except AccountError:
            return None
        if not hmac.compare_digest(read_key, account.read_key):
            return None
        if password is None or password == "":
            return "read"
        if not isinstance(password, str):
            return None
        return "write" if verify_password(password, account.login) else None

    def verify_read(self, username: str) -> bool:
        account = self.get()
        if account is None or not isinstance(username, str) or not username:
            return False
        try:
            read_key = derive_read_key(username)
        except AccountError:
            return False
        return hmac.compare_digest(read_key, account.read_key)

    # ---------------------------------------------------------------- mesh 证明
    def proof(self, kind: str, nonce: str, client_id: str, client_fp: str,
              server_id: str) -> str:
        """用本机密钥对 kind='read'|'control' 生成 hex HMAC。"""
        account = self.get()
        if account is None:
            raise AccountError("账号尚未创建")
        if kind == "read":
            key = account.read_key
        elif kind == "control":
            key = account.control_key
        else:
            raise AccountError("证明类型只能是 read 或 control")
        return make_proof(key, kind, nonce, client_id, client_fp, server_id)

    def match_read(self, proof_hex: str, *, nonce: str, client_id: str, client_fp: str,
                   server_id: str) -> bool:
        return self._match("read", proof_hex, nonce, client_id, client_fp, server_id)

    def match_control(self, proof_hex: str, *, nonce: str, client_id: str, client_fp: str,
                      server_id: str) -> bool:
        return self._match("control", proof_hex, nonce, client_id, client_fp, server_id)

    def _match(self, kind: str, proof_hex: str, nonce: str, client_id: str, client_fp: str,
               server_id: str) -> bool:
        try:
            expected = self.proof(kind, nonce, client_id, client_fp, server_id)
        except AccountError:
            return False
        return hmac.compare_digest(expected, str(proof_hex or ""))

    def server_proof(self, *, nonce: str, client_id: str, client_fp: str,
                     server_id: str) -> str:
        """服务端回证：HMAC(read_key, "server|1|...")，供对端确认同组。"""
        account = self.get()
        if account is None:
            raise AccountError("账号尚未创建")
        return make_proof(account.read_key, "server", nonce, client_id, client_fp,
                          server_id)

    # ---------------------------------------------------------------- 公开视图
    def public(self) -> dict:
        """{exists, created, rotated, username_len}；不含任何 key/hash。"""
        with self._lock:
            account = self._account
            if account is None:
                return {"exists": False, "created": 0.0, "rotated": 0.0,
                        "username_len": 0}
            return {"exists": True, "created": account.created,
                    "rotated": account.rotated, "username_len": account.username_len}

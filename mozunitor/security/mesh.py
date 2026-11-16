"""节点互联的会话层：对端记录（TOFU 指纹钉住）、`mozm_` 短会话、一次性挑战 nonce。

依据 `docs/SPEC-1.2.md` §4.3：
- 对端记录落 `.state/mesh/peers.json`，只存公开字段（id/name/url/fingerprint/scope/时间）。
- `mozm_` token 只在内存、只存 SHA256，600 s 过期；`verify` 用 `compare_digest`。
- 挑战 nonce 一次性、30 s 过期、在途上限 128。
密钥与 token 不落盘、不进日志。
"""
from __future__ import annotations

import hashlib
import hmac
import json
import os
import secrets
import threading
import time
from dataclasses import asdict, dataclass
from pathlib import Path

from .identity import harden_file

TOKEN_PREFIX = "mozm_"
SESSION_TTL_S = 600.0
CHALLENGE_TTL_S = 30.0
CHALLENGE_MAX_PENDING = 128
SCOPES = ("read", "write")


def new_token() -> str:
    """`mozm_` + 32 B 随机串（urlsafe，约 43 字符）。"""
    return TOKEN_PREFIX + secrets.token_urlsafe(32)


def _digest(token: str) -> str:
    return hashlib.sha256(str(token).encode("utf-8")).hexdigest()


@dataclass(frozen=True, slots=True)
class MeshPeer:
    id: str
    name: str
    url: str
    fingerprint: str
    scope: str          # "read" | "write"
    first_seen: float
    last_seen: float
    source: str = ""    # "lan" | "tailnet" | "manual"

    def public(self) -> dict:
        return asdict(self)


class PeerStore:
    """对端节点记录：原子落盘 + 线程锁；记录里不含 token。"""

    def __init__(self, state_dir: Path):
        self.dir = Path(state_dir) / "mesh"
        self.path = self.dir / "peers.json"
        self._lock = threading.RLock()
        self._peers: dict[str, MeshPeer] = {}
        self._load()

    # ---------------------------------------------------------------- 持久化
    def _load(self) -> None:
        try:
            raw = json.loads(self.path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            self._peers = {}
            return
        peers: dict[str, MeshPeer] = {}
        items = raw.get("peers", []) if isinstance(raw, dict) else []
        if not isinstance(items, list):
            items = []
        for item in items:
            if not isinstance(item, dict):
                continue
            peer_id = str(item.get("id") or "").strip()
            if not peer_id:
                continue
            try:
                peer = MeshPeer(
                    id=peer_id,
                    name=str(item.get("name") or peer_id),
                    url=str(item.get("url") or ""),
                    fingerprint=str(item.get("fingerprint") or ""),
                    scope=str(item.get("scope") or "read"),
                    first_seen=float(item.get("first_seen") or 0.0),
                    last_seen=float(item.get("last_seen") or 0.0),
                    source=str(item.get("source") or ""),
                )
            except (TypeError, ValueError):
                continue
            peers[peer_id] = peer
        self._peers = peers

    def _save_locked(self) -> None:
        payload = {"version": 1,
                   "peers": [asdict(peer) for peer in self._peers.values()]}
        self.dir.mkdir(parents=True, exist_ok=True)
        tmp = self.path.with_name(self.path.name + ".tmp")
        tmp.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
        os.replace(tmp, self.path)
        harden_file(self.path)

    # ---------------------------------------------------------------- 查询
    def get(self, peer_id: str) -> MeshPeer | None:
        with self._lock:
            return self._peers.get(str(peer_id or ""))

    def list(self) -> list[MeshPeer]:
        with self._lock:
            return sorted(self._peers.values(), key=lambda p: p.id)

    def fingerprint_ok(self, peer_id: str, fingerprint: str) -> bool:
        """无记录视为首次（True）；有记录则要求大小写不敏感相等。"""
        with self._lock:
            peer = self._peers.get(str(peer_id or ""))
        if peer is None or not peer.fingerprint:
            return True
        return peer.fingerprint.lower() == str(fingerprint or "").lower()

    # ---------------------------------------------------------------- 写入
    def upsert(self, **fields) -> MeshPeer:
        """新增或更新对端记录；缺省字段沿用旧值，首次出现时取默认值。"""
        peer_id = str(fields.get("id") or "").strip()
        if not peer_id:
            raise ValueError("缺少节点 id")
        now = time.time()
        with self._lock:
            peer = self._merge(peer_id, self._peers.get(peer_id), fields, now)
            self._peers[peer_id] = peer
            self._save_locked()
            return peer

    @staticmethod
    def _merge(peer_id: str, old: MeshPeer | None, fields: dict, now: float) -> MeshPeer:
        def pick(key: str, default):
            value = fields.get(key)
            if value is None:
                if old is not None:
                    return getattr(old, key)
                return default
            return value

        scope = str(pick("scope", "read"))
        if scope not in SCOPES:
            raise ValueError("scope 只能是 read 或 write")
        return MeshPeer(
            id=peer_id,
            name=str(pick("name", peer_id))[:64],
            url=str(pick("url", "")).rstrip("/"),
            fingerprint=str(pick("fingerprint", ""))[:128],
            scope=scope,
            first_seen=float(pick("first_seen", now)),
            last_seen=float(pick("last_seen", now)),
            source=str(pick("source", ""))[:16],
        )

    def forget(self, peer_id: str) -> bool:
        with self._lock:
            if self._peers.pop(str(peer_id or ""), None) is None:
                return False
            self._save_locked()
            return True


class SessionStore:
    """内存态 `mozm_` 会话：只存 token 的 SHA256，TTL 到期即失效。"""

    def __init__(self, ttl_s: float = SESSION_TTL_S):
        if ttl_s <= 0:
            raise ValueError("ttl_s 必须为正")
        self._ttl = float(ttl_s)
        self._lock = threading.RLock()
        self._sessions: dict[str, dict] = {}

    def issue(self, peer_id: str, scope: str) -> str:
        peer_id = str(peer_id or "")
        if not peer_id:
            raise ValueError("缺少节点 id")
        if scope not in SCOPES:
            raise ValueError("scope 只能是 read 或 write")
        token = new_token()
        now = time.time()
        with self._lock:
            self._prune_locked(now)
            self._sessions[_digest(token)] = {"peer_id": peer_id, "scope": scope,
                                              "expires_at": now + self._ttl}
        return token

    def verify(self, token: str) -> dict | None:
        if not isinstance(token, str) or not token.startswith(TOKEN_PREFIX):
            return None
        digest = _digest(token)
        now = time.time()
        with self._lock:
            self._prune_locked(now)
            for stored, record in self._sessions.items():
                if hmac.compare_digest(stored, digest):
                    return {"peer_id": str(record["peer_id"]),
                            "scope": str(record["scope"]),
                            "expires_at": float(record["expires_at"])}
        return None

    def revoke(self, token: str) -> None:
        if not isinstance(token, str) or not token.startswith(TOKEN_PREFIX):
            return
        digest = _digest(token)
        with self._lock:
            for stored in list(self._sessions):
                if hmac.compare_digest(stored, digest):
                    self._sessions.pop(stored, None)
                    return

    def count(self) -> int:
        now = time.time()
        with self._lock:
            self._prune_locked(now)
            return len(self._sessions)

    def _prune_locked(self, now: float) -> None:
        doomed = [key for key, rec in self._sessions.items()
                  if float(rec["expires_at"]) <= now]
        for key in doomed:
            self._sessions.pop(key, None)


class ChallengeStore:
    """一次性挑战 nonce：TTL 过期、消费即作废、在途上限 128（超限先丢最早）。"""

    def __init__(self, ttl_s: float = CHALLENGE_TTL_S):
        if ttl_s <= 0:
            raise ValueError("ttl_s 必须为正")
        self._ttl = float(ttl_s)
        self._lock = threading.RLock()
        self._pending: dict[str, float] = {}

    def issue(self) -> tuple[str, float]:
        now = time.time()
        expires_at = now + self._ttl
        nonce = secrets.token_urlsafe(32)
        with self._lock:
            self._prune_locked(now)
            while len(self._pending) >= CHALLENGE_MAX_PENDING and self._pending:
                # 同一 TTL，插入顺序即过期顺序；先丢最老的保证在途数不超上限
                self._pending.pop(next(iter(self._pending)), None)
            self._pending[nonce] = expires_at
        return nonce, expires_at

    def consume(self, nonce: str) -> bool:
        """校验并核销；未知、已消费或已过期均为 False。"""
        if not isinstance(nonce, str) or not nonce:
            return False
        now = time.time()
        with self._lock:
            expires_at = self._pending.pop(nonce, None)
            self._prune_locked(now)
            return expires_at is not None and expires_at > now

    def _prune_locked(self, now: float) -> None:
        doomed = [key for key, expires_at in self._pending.items()
                  if expires_at <= now]
        for key in doomed:
            self._pending.pop(key, None)

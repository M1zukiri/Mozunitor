"""设备通道：桌面下发 op，手机长轮询领取并回报结果。

手机端没有可入站监听，桌面把一次 mozf1 请求包成 op 放进该设备的队列，
由手机主动 ``POST /api/device/channel`` 领取；结果按 512 KiB 分片回报，
服务端按 op_id 拼回完整响应。
"""

from __future__ import annotations

import base64
import json
import math
import re
import secrets
import threading
import time

from mozunitor.fileshare.protocol import MAX_CHUNK, FileshareError

__all__ = [
    "Op",
    "ChannelResult",
    "ChannelError",
    "DeviceChannelHub",
    "DeviceFileshareClient",
    "get_hub",
]

CHANNEL_PROTO = 1
HOLD_S = 25.0
FRAGMENT_BYTES = 512 * 1024
MAX_RESULT_BYTES = 32 * 1024 * 1024
MAX_PAYLOAD_BYTES = 512 * 1024
MAX_OP_BYTES = 2 * 1024 * 1024
DEVICE_MAX_CHUNK = 1024 * 1024
MAX_PENDING_OPS = 8
FINISHED_TTL_S = 120.0
OP_TIMEOUT_S = 90.0
MAX_CHANNEL_ID = 64

# op 只能取 mozf1 的操作名：通道不承担通用 RPC，方法名打错要在桌面侧立刻暴露。
CHANNEL_METHODS = frozenset({
    "hello", "shares", "list", "stat", "read", "write", "mkdir", "move",
    "delete", "hash", "manifest", "manifest_sig", "manifest_page", "part",
    "tombstones",
})

_OP_ID_RE = re.compile(r"^[0-9a-f]{8,64}$")
_CHANNEL_RE = re.compile(r"^[A-Za-z0-9._:-]{1,%d}$" % MAX_CHANNEL_ID)


class ChannelError(Exception):
    """通道级错误：带 HTTP 状态与机读 code，与 mozf1 的 FileshareError 分层。"""

    def __init__(self, status: int, code: str, message: str):
        super().__init__(message)
        self.status = int(status)
        self.code = str(code)
        self.message = str(message)


class Op:
    """一条下发给设备的请求。params 原样进入 mozf1 请求头。"""

    __slots__ = ("id", "method", "params", "ts")

    def __init__(self, op_id: str, method: str, params: dict, ts: float):
        self.id = op_id
        self.method = method
        self.params = params
        self.ts = ts

    def as_wire(self) -> dict:
        return {"id": self.id, "method": self.method,
                "params": self.params, "ts": self.ts}


class ChannelResult:
    """设备回报并已拼装完成的结果；payload 是 mozf1 响应头，data 是响应体。"""

    __slots__ = ("op_id", "ok", "payload", "error", "data")

    def __init__(self, op_id: str, ok: bool, payload: dict | None = None,
                 error: dict | None = None, data: bytes = b""):
        self.op_id = op_id
        self.ok = bool(ok)
        self.payload = dict(payload or {})
        self.error = dict(error) if error else None
        self.data = bytes(data or b"")


class _Pending:
    __slots__ = ("op", "created", "delivered", "delivered_at", "done", "failure",
                 "result", "ok", "total", "payload", "error", "data")

    def __init__(self, op: Op):
        self.op = op
        self.created = time.monotonic()
        self.delivered = False
        self.delivered_at = 0.0
        self.done = False
        self.failure: ChannelError | None = None
        self.result: ChannelResult | None = None
        self.ok: bool | None = None
        self.total: int | None = None
        self.payload: dict = {}
        self.error: dict | None = None
        self.data = bytearray()


class _Device:
    __slots__ = ("device_id", "channel", "opened", "opened_at", "last_poll_at",
                 "generation", "queue", "pending", "finished")

    def __init__(self, device_id: str):
        self.device_id = device_id
        self.channel = ""
        self.opened = False
        self.opened_at = 0.0
        self.last_poll_at = 0.0
        self.generation = 0
        self.queue: list[Op] = []
        self.pending: dict[str, _Pending] = {}
        self.finished: dict[str, float] = {}


def _json_size(value) -> int:
    raw = json.dumps(value, ensure_ascii=False, separators=(",", ":"))
    return len(raw.encode("utf-8"))


def _parse_result(raw, fragment_bytes: int) -> dict:
    """校验一帧结果分片的形状与大小；不合法一律抛 400/413，不做部分接受。"""
    if not isinstance(raw, dict):
        raise ChannelError(400, "E_SHAPE", "result 必须是 JSON 对象")
    op_id = raw.get("op_id")
    if not isinstance(op_id, str) or not _OP_ID_RE.match(op_id):
        raise ChannelError(400, "E_SHAPE", "op_id 不合法")
    ok = raw.get("ok")
    if not isinstance(ok, bool):
        raise ChannelError(400, "E_SHAPE", "ok 必须是布尔值")
    offset = raw.get("offset", 0)
    if isinstance(offset, bool) or not isinstance(offset, int) or offset < 0:
        raise ChannelError(400, "E_SHAPE", "offset 必须是非负整数")
    total = raw.get("total")
    if total is not None:
        if isinstance(total, bool) or not isinstance(total, int):
            raise ChannelError(400, "E_SHAPE", "total 必须是整数")
        if not 0 <= total <= MAX_RESULT_BYTES:
            raise ChannelError(413, "E_LIMIT", "total 超过结果上限")
    final = raw.get("final", False)
    if not isinstance(final, bool):
        raise ChannelError(400, "E_SHAPE", "final 必须是布尔值")
    if total is None and not final:
        raise ChannelError(400, "E_SHAPE", "分片必须声明 total 或 final")

    data = raw.get("data")
    if data is None:
        blob = b""
    elif isinstance(data, str):
        try:
            blob = base64.b64decode(data.encode("ascii"), validate=True)
        except (ValueError, UnicodeEncodeError):
            raise ChannelError(400, "E_SHAPE", "data 不是合法 base64") from None
    else:
        raise ChannelError(400, "E_SHAPE", "data 必须是 base64 字符串")
    if len(blob) > fragment_bytes:
        raise ChannelError(413, "E_LIMIT", "单个结果分片超过 512 KiB")

    payload = raw.get("payload")
    if payload is None:
        payload = {}
    if not isinstance(payload, dict):
        raise ChannelError(400, "E_SHAPE", "payload 必须是 JSON 对象")
    if _json_size(payload) > MAX_PAYLOAD_BYTES:
        raise ChannelError(413, "E_LIMIT", "payload 超过 512 KiB")

    error = raw.get("error")
    if error is not None:
        if not isinstance(error, dict):
            raise ChannelError(400, "E_SHAPE", "error 必须是 JSON 对象")
        code = error.get("code")
        message = error.get("message", "")
        if not isinstance(code, str) or not code:
            raise ChannelError(400, "E_SHAPE", "error.code 不合法")
        if not isinstance(message, str):
            raise ChannelError(400, "E_SHAPE", "error.message 必须是字符串")
        error = {"code": code[:64], "message": message[:500]}
    if not ok and error is None:
        raise ChannelError(400, "E_SHAPE", "失败结果必须带 error")
    if not ok and blob:
        raise ChannelError(400, "E_SHAPE", "失败结果不能带 data")
    if ok and final and total is not None and len(blob) > total:
        raise ChannelError(400, "E_SHAPE", "分片超过声明的 total")

    return {"op_id": op_id, "ok": ok, "offset": offset, "total": total,
            "final": final, "data": blob, "payload": payload, "error": error}


class DeviceChannelHub:
    """一台设备一条通道：op 队列 + 长轮询 + 结果分片装配。

    ``submit`` 由桌面侧调用（阻塞等结果），``poll``/``report`` 由 HTTP 端点调用。
    所有状态用一把条件变量保护；``audit(event, **fields)`` 失败不影响主流程。
    """

    def __init__(self, *, hold_s: float = HOLD_S, op_timeout_s: float = OP_TIMEOUT_S,
                 fragment_bytes: int = FRAGMENT_BYTES,
                 max_result_bytes: int = MAX_RESULT_BYTES,
                 finished_ttl_s: float = FINISHED_TTL_S,
                 max_pending: int = MAX_PENDING_OPS, audit=None):
        self.hold_s = float(hold_s)
        self.op_timeout_s = float(op_timeout_s)
        self.fragment_bytes = int(fragment_bytes)
        self.max_result_bytes = int(max_result_bytes)
        self.finished_ttl_s = float(finished_ttl_s)
        self.max_pending = int(max_pending)
        self._audit = audit
        self._lock = threading.Condition()
        self._devices: dict[str, _Device] = {}

    # ---------------------------------------------------------------- 审计
    def _emit(self, event: str, **fields) -> None:
        audit = self._audit
        if audit is None:
            return
        try:
            audit(event, **fields)
        except Exception:
            pass

    def _device_locked(self, device_id: str) -> _Device:
        dev = self._devices.get(device_id)
        if dev is None:
            dev = _Device(device_id)
            self._devices[device_id] = dev
        return dev

    # ---------------------------------------------------------------- 通道生命周期
    def _open_locked(self, dev: _Device, channel: str, ip: str) -> None:
        if dev.opened:
            if dev.channel == channel:
                return
            self._close_locked(dev, "reconnect", ip)
        dev.channel = channel
        dev.opened = True
        dev.opened_at = time.monotonic()
        dev.generation += 1
        self._emit("device_channel_open", device=dev.device_id,
                   channel=channel, generation=dev.generation, ip=ip)

    def _close_locked(self, dev: _Device, reason: str, ip: str) -> None:
        if not dev.opened:
            return
        self._fail_all_locked(dev, "E_RECONNECT", "设备通道已重连")
        self._emit("device_channel_close", device=dev.device_id,
                   channel=dev.channel, reason=reason, ip=ip)
        dev.channel = ""
        dev.opened = False

    def _fail_all_locked(self, dev: _Device, code: str, message: str) -> None:
        for pending in dev.pending.values():
            pending.failure = ChannelError(409, code, message)
            pending.done = True
            dev.finished[pending.op.id] = time.monotonic()
        dev.pending.clear()
        dev.queue.clear()
        self._lock.notify_all()

    def _forget_locked(self, dev: _Device, op_id: str) -> None:
        dev.pending.pop(op_id, None)
        dev.queue = [op for op in dev.queue if op.id != op_id]
        dev.finished[op_id] = time.monotonic()
        self._lock.notify_all()

    def _sweep_locked(self, now: float) -> None:
        for dev in self._devices.values():
            for op_id, pending in list(dev.pending.items()):
                if pending.done:
                    continue
                started = pending.delivered_at if pending.delivered else pending.created
                if now - started <= self.op_timeout_s:
                    continue
                pending.failure = ChannelError(
                    504, "E_TIMEOUT",
                    f"设备 {self.op_timeout_s:.0f} 秒内未返回结果")
                pending.done = True
                dev.pending.pop(op_id, None)
                dev.queue = [op for op in dev.queue if op.id != op_id]
                dev.finished[op_id] = time.monotonic()
                self._emit("device_channel_op_timeout", device=dev.device_id,
                           op=op_id, method=pending.op.method)
            cutoff = now - self.finished_ttl_s
            for op_id in [k for k, v in dev.finished.items() if v < cutoff]:
                dev.finished.pop(op_id, None)
        self._lock.notify_all()

    def open(self, device_id: str, channel: str = "", *, ip: str = "") -> None:
        with self._lock:
            dev = self._device_locked(device_id)
            self._open_locked(dev, channel or "implicit", ip)

    def close(self, device_id: str, channel: str = "", *, ip: str = "") -> None:
        """关闭当前通道；没有打开的通道或通道号不匹配时抛 ``ChannelError``。"""
        with self._lock:
            dev = self._devices.get(device_id)
            if dev is None or not dev.opened:
                raise ChannelError(404, "E_NO_CHANNEL", "设备没有打开的通道")
            if channel and dev.channel != channel:
                raise ChannelError(409, "E_CHANNEL_MISMATCH",
                                   "通道号与当前连接不一致")
            self._close_locked(dev, "device", ip)

    # ---------------------------------------------------------------- 桌面侧
    def submit(self, device_id: str, method: str, params: dict | None = None,
               *, timeout: float | None = None) -> ChannelResult:
        """入队并等设备回报；超时/重连/排队满抛 ChannelError。"""
        if not isinstance(method, str) or method not in CHANNEL_METHODS:
            raise ChannelError(400, "E_METHOD", "未知的通道方法")
        if params is None:
            params = {}
        if not isinstance(params, dict):
            raise ChannelError(400, "E_SHAPE", "params 必须是 JSON 对象")
        if _json_size(params) > MAX_OP_BYTES:
            raise ChannelError(413, "E_LIMIT", "op 参数超过上限")
        raw_data = params.get("data")
        if raw_data is not None:
            if not isinstance(raw_data, str):
                raise ChannelError(400, "E_SHAPE", "data 必须是 base64 字符串")
            try:
                decoded = base64.b64decode(raw_data.encode("ascii"), validate=True)
            except (ValueError, UnicodeEncodeError):
                raise ChannelError(400, "E_SHAPE", "data 不是合法 base64") from None
            if len(decoded) > DEVICE_MAX_CHUNK:
                raise ChannelError(413, "E_LIMIT", "op 数据块超过 1 MiB")

        op = Op(secrets.token_hex(12), method, params, time.time())
        wait_s = self.op_timeout_s if timeout is None else max(0.0, float(timeout))
        deadline = time.monotonic() + wait_s
        with self._lock:
            dev = self._device_locked(device_id)
            self._sweep_locked(time.monotonic())
            if len(dev.pending) >= self.max_pending:
                raise ChannelError(429, "E_BUSY", "设备通道排队已满")
            pending = _Pending(op)
            dev.pending[op.id] = pending
            dev.queue.append(op)
            self._lock.notify_all()
            while not pending.done:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    self._forget_locked(dev, op.id)
                    raise ChannelError(504, "E_TIMEOUT", "设备没有取走这个 op")
                self._lock.wait(min(remaining, 0.5))
                self._sweep_locked(time.monotonic())
            if pending.failure is not None:
                raise pending.failure
            if pending.result is None:
                raise ChannelError(504, "E_TIMEOUT", "设备没有返回结果")
            return pending.result

    # ---------------------------------------------------------------- 设备侧
    def poll(self, device_id: str, channel: str = "", *,
             wait_s: float | None = None, ip: str = "") -> Op | None:
        wait = self.hold_s if wait_s is None else float(wait_s)
        wait = max(0.0, min(wait, self.hold_s)) if math.isfinite(wait) else 0.0
        deadline = time.monotonic() + wait
        with self._lock:
            dev = self._device_locked(device_id)
            if channel:
                self._open_locked(dev, channel, ip)
            elif not dev.opened:
                self._open_locked(dev, "implicit", ip)
            dev.last_poll_at = time.monotonic()
            self._sweep_locked(time.monotonic())
            while not dev.queue:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    return None
                self._lock.wait(remaining)
                self._sweep_locked(time.monotonic())
            op = dev.queue.pop(0)
            pending = dev.pending.get(op.id)
            if pending is not None:
                pending.delivered = True
                pending.delivered_at = time.monotonic()
            return op

    def report(self, device_id: str, raw, *, ip: str = "") -> None:
        try:
            frag = _parse_result(raw, self.fragment_bytes)
        except ChannelError as exc:
            op_id = raw.get("op_id") if isinstance(raw, dict) else ""
            self._emit("device_channel_result_reject", device=device_id,
                       op=str(op_id or ""), code=exc.code, ip=ip)
            raise
        with self._lock:
            dev = self._device_locked(device_id)
            pending = dev.pending.get(frag["op_id"])
            try:
                if pending is None:
                    raise ChannelError(409, "E_NOOP", "op 不存在或已过期")
                if not pending.delivered:
                    raise ChannelError(409, "E_NOOP", "op 尚未下发")
                self._merge_locked(dev, pending, frag)
            except ChannelError as exc:
                self._emit("device_channel_result_reject", device=device_id,
                           op=frag["op_id"], code=exc.code, ip=ip)
                raise

    def _merge_locked(self, dev: _Device, pending: _Pending, frag: dict) -> None:
        ok = frag["ok"]
        total = pending.total if pending.total is not None else frag["total"]
        if pending.ok is not None and pending.ok != ok:
            raise ChannelError(400, "E_SHAPE", "分片 ok 不一致")
        if (pending.total is not None and frag["total"] is not None
                and pending.total != frag["total"]):
            raise ChannelError(400, "E_SHAPE", "分片 total 不一致")
        if frag["offset"] != len(pending.data):
            raise ChannelError(400, "E_SHAPE", "分片 offset 不连续")
        grown = len(pending.data) + len(frag["data"])
        if total is not None and grown > total:
            raise ChannelError(400, "E_SHAPE", "分片超过声明的 total")
        if grown > self.max_result_bytes:
            raise ChannelError(413, "E_LIMIT", "结果超过上限")

        pending.ok = ok
        pending.total = total
        pending.data.extend(frag["data"])
        if frag["payload"]:
            pending.payload = frag["payload"]
        if not ok:
            pending.error = frag["error"]
        complete = (not ok) or frag["final"] or (
            total is not None and len(pending.data) >= total)
        if not complete:
            return
        if total is not None and len(pending.data) != total:
            raise ChannelError(400, "E_SHAPE", "分片总长与 total 不符")
        pending.result = ChannelResult(
            pending.op.id, ok, pending.payload, pending.error,
            b"" if not ok else bytes(pending.data))
        pending.done = True
        dev.pending.pop(pending.op.id, None)
        dev.finished[pending.op.id] = time.monotonic()
        self._lock.notify_all()

    # ---------------------------------------------------------------- HTTP 入口
    def handle_post(self, device_id: str, payload, *, client_ip: str = "",
                    audit=None, wait_s: float | None = None) -> tuple[int, dict]:
        """处理一次 /api/device/channel 请求；返回 (HTTP 状态, 响应体)。"""
        if audit is not None:
            self._audit = audit
        if not isinstance(payload, dict):
            return 400, {"error": "请求体不是 JSON 对象", "code": "E_SHAPE"}
        body_device = payload.get("device_id")
        if body_device not in (None, ""):
            if not isinstance(body_device, str) or body_device != device_id:
                return 403, {"error": "device_id 与设备令牌不一致", "code": "E_DEVICE"}
        try:
            if "result" in payload:
                self.report(device_id, payload["result"], ip=client_ip)
                return 200, {"ok": True}
            if "close" in payload:
                close = payload["close"]
                if not isinstance(close, bool):
                    raise ChannelError(400, "E_SHAPE", "close 必须是布尔值")
                if close:
                    channel = payload.get("channel")
                    if channel is not None and (not isinstance(channel, str)
                                                or not _CHANNEL_RE.match(channel)):
                        raise ChannelError(400, "E_SHAPE", "channel 不合法")
                    self.close(device_id, channel or "", ip=client_ip)
                    return 200, {"ok": True}
            channel = payload.get("channel")
            if channel is not None:
                if not isinstance(channel, str) or not _CHANNEL_RE.match(channel):
                    raise ChannelError(400, "E_SHAPE", "channel 不合法")
            wait = payload.get("wait", self.hold_s if wait_s is None else wait_s)
            if (isinstance(wait, bool) or not isinstance(wait, (int, float))
                    or not math.isfinite(wait)):
                raise ChannelError(400, "E_SHAPE", "wait 必须是数字")
            op = self.poll(device_id, channel or "", wait_s=wait, ip=client_ip)
            return 200, ({"op": op.as_wire()} if op is not None else {})
        except ChannelError as exc:
            return exc.status, {"error": exc.message, "code": exc.code}

    # ---------------------------------------------------------------- 观测
    def stats(self, device_id: str) -> dict:
        with self._lock:
            dev = self._devices.get(device_id)
            if dev is None:
                return {"opened": False, "channel": "", "queued": 0,
                        "pending": 0, "finished": 0, "generation": 0}
            return {"opened": dev.opened, "channel": dev.channel,
                    "queued": len(dev.queue), "pending": len(dev.pending),
                    "finished": len(dev.finished), "generation": dev.generation}


class DeviceFileshareClient:
    """用通道驱动远端手机的文件端，方法签名与 ``FileshareClient`` 一致。

    每次调用对应一个 mozf1 op；payload 是 mozf1 响应头，result.data 是响应体
    （``read`` 的二进制块）。通道级故障映射成 ``E_CONN``，让同步引擎进入等待，
    而不是把一次隧道抖动记成任务失败。
    """

    chunk = DEVICE_MAX_CHUNK

    def __init__(self, peer: dict, hub: DeviceChannelHub | None = None,
                 timeout: float = 60.0):
        peer = dict(peer or {})
        self.device_id = str(peer.get("id") or "")
        if not self.device_id:
            raise ValueError("设备通道 peer 缺少 id")
        self.peer = peer
        self._hub = hub if hub is not None else get_hub()
        self.timeout = float(timeout)

    # ---------------------------------------------------------------- 内部
    @staticmethod
    def _wire_error(exc: ChannelError) -> FileshareError:
        if exc.code in ("E_TIMEOUT", "E_RECONNECT", "E_BUSY"):
            return FileshareError("E_CONN", exc.message or "设备通道不可用")
        return FileshareError("E_IO", exc.message or exc.code)

    def _call(self, method: str, params: dict,
              *, check_ok: bool = True) -> tuple[dict, bytes]:
        try:
            result = self._hub.submit(self.device_id, method, params,
                                      timeout=self.timeout)
        except ChannelError as exc:
            raise self._wire_error(exc) from None
        payload = result.payload if isinstance(result.payload, dict) else {}
        if not result.ok:
            error = result.error or {}
            raise FileshareError(str(error.get("code") or "E_IO"),
                                 str(error.get("message") or "设备执行失败"))
        if check_ok and payload.get("ok") is False:
            raise FileshareError(str(payload.get("code") or "E_IO"),
                                 str(payload.get("error") or "远端请求失败"))
        return payload, result.data

    def close(self) -> None:
        """同步引擎每轮结束都会调它；通道本身按设备复用，不在这里断开。"""

    # ---------------------------------------------------------------- mozf1
    def hello(self) -> dict:
        payload, _ = self._call("hello", {})
        return payload

    def shares(self) -> list[dict]:
        payload, _ = self._call("shares", {})
        return [row for row in (payload.get("shares") or []) if isinstance(row, dict)]

    def list_dir(self, share: str, path: str) -> list[dict]:
        payload, _ = self._call("list", {"share": share, "path": path})
        return [row for row in (payload.get("entries") or []) if isinstance(row, dict)]

    def manifest(self, share: str, path: str = "") -> tuple[list[dict], bool]:
        payload, _ = self._call("manifest", {"share": share, "path": path})
        rows = [row for row in (payload.get("entries") or []) if isinstance(row, dict)]
        return rows, bool(payload.get("truncated"))

    def manifest_sig(self, share: str, path: str = "") -> tuple[str, int]:
        payload, _ = self._call("manifest_sig", {"share": share, "path": path})
        return str(payload.get("sig") or ""), int(payload.get("count") or 0)

    def manifest_page(self, share: str, path: str = "", cursor: int = 0,
                      sig: str | None = None, limit: int = 2000) -> dict:
        params = {"share": share, "path": path, "cursor": int(cursor),
                  "limit": int(limit)}
        if sig:
            params["sig"] = str(sig)
        # sig 过期时远端回 {"ok": false, "reset": true, "sig": ...}；这是正常
        # 应答而不是错误，同步引擎要靠 reset 重新拉清单。
        payload, _ = self._call("manifest_page", params, check_ok=False)
        return payload

    def tombstones(self, share: str, since: float = 0, cursor: int = 0,
                   limit: int = 2000) -> dict:
        payload, _ = self._call(
            "tombstones",
            {"share": share, "since": float(since),
             "cursor": int(cursor), "limit": int(limit)},
            check_ok=False,
        )
        if payload.get("ok") is False:
            code = str(payload.get("code") or "")
            if code in ("E_OP", "E_UNSUPPORTED"):
                raise FileshareError(code, str(payload.get("error") or "手机端不支持删除记忆"))
        rows = [row for row in (payload.get("entries") or []) if isinstance(row, dict)]
        return {"entries": rows, "next": int(payload.get("next") or 0)}

    def sync_pause(self) -> bool:
        raise FileshareError("E_OP", "手机端共享暂不支持暂停同步")

    def part(self, share: str, path: str) -> int:
        payload, _ = self._call("part", {"share": share, "path": path})
        return int(payload.get("offset") or 0)

    def stat(self, share: str, path: str) -> dict:
        payload, _ = self._call("stat", {"share": share, "path": path})
        return dict(payload.get("entry") or {})

    def read(self, share: str, path: str, offset: int,
             size: int) -> tuple[bytes, int, bool]:
        payload, data = self._call("read", {"share": share, "path": path,
                                            "offset": int(offset), "len": int(size)})
        return data, int(payload.get("size") or 0), bool(payload.get("eof"))

    def write(self, share: str, path: str, offset: int, total: int,
              data: bytes) -> bool:
        payload, _ = self._call("write", {
            "share": share, "path": path, "offset": int(offset),
            "total": int(total),
            "data": base64.b64encode(bytes(data or b"")).decode("ascii"),
        })
        return bool(payload.get("done"))

    def mkdir(self, share: str, path: str) -> None:
        self._call("mkdir", {"share": share, "path": path})

    def move(self, share: str, path: str, to: str) -> None:
        self._call("move", {"share": share, "path": path, "to": to})

    def delete(self, share: str, path: str) -> None:
        self._call("delete", {"share": share, "path": path})

    def sha256(self, share: str, path: str) -> str:
        payload, _ = self._call("hash", {"share": share, "path": path})
        return str(payload.get("sha256") or "")


_HUB: DeviceChannelHub | None = None
_HUB_LOCK = threading.Lock()


def get_hub() -> DeviceChannelHub:
    global _HUB
    if _HUB is None:
        with _HUB_LOCK:
            if _HUB is None:
                _HUB = DeviceChannelHub()
    return _HUB

"""services[].interface v1 的校验、归一化与取数。

后端加载配置、写回配置与 ``tools/validate_services.py`` 共用本模块：

- ``validate_service`` / ``validate_config``：严格校验，一次列出全部错误，错误文本带
  JSON 路径（如 ``services[3].interface.lifecycle.start.kind``），供 Agent 与面板直接定位；
- ``normalize``：把 ``interface`` 与旧字段（probe/restart/stop/settings/ops）统一成一个视图，
  ``interface`` 存在时以它为准，缺失的类回落旧字段；任何输入都不抛异常，供 build_view 使用；
- ``mesh_catalog`` / ``advanced_panels`` / ``advanced_settings`` / ``advanced_actions``：
  按服务自己的声明取数，不认具体服务 id。

只依赖标准库；不 import monitor_server，保证离线校验与运行时是同一份规则。
"""
from __future__ import annotations

import ipaddress
from pathlib import PurePosixPath
from urllib.parse import urlsplit

LIFECYCLE_KEYS = ("status", "start", "restart", "stop")
PROBE_KINDS = {"tcp", "http", "process", "task", "remote-port"}
START_KINDS = {"ps1", "vbs", "exe", "service", "task"}
STOP_KINDS = {"kill_port", "kill_process"}
PANEL_KINDS = {"builtin", "http", "script"}
ADAPTER_KINDS = {"json_file", "http_json", "script",
                 "st_settings", "rag_config", "ollama_load_defaults", "ollama_env", "file_json"}
FIELD_TYPES = {"int", "float", "bool", "choice", "string", "text"}
ACTION_LEVELS = {"read", "write"}

_MISSING = object()
_START_FIELD = {"ps1": "path", "vbs": "path", "exe": "exe", "service": "name", "task": "name"}
_SCRIPT_EXTS = (".ps1", ".py", ".cmd")
_HTTP_METHODS = {"GET", "POST"}


class ContractError(ValueError):
    """配置违反服务接入契约。抛出时 ``args[0]`` 带 JSON 路径。"""


# ---------------------------------------------------------------- 基础判定

def _is_int(value: object) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def _is_number(value: object) -> bool:
    return isinstance(value, (int, float)) and not isinstance(value, bool)


def _nonempty_str(value: object) -> bool:
    return isinstance(value, str) and bool(value.strip())


def kill_entry(entry: object) -> dict | None:
    """按名清理的一项归一成 ``{"name", "path_contains"}``；非法返回 None。

    字符串=只按进程名匹配（旧写法）；对象可加 ``path_contains`` 限定可执行文件的
    路径子串 —— 同名不同路径的进程（两个 ``llama-server.exe``）靠它区分归属。
    """
    if isinstance(entry, str):
        name = entry.strip()
        return {"name": name, "path_contains": ""} if name else None
    if not isinstance(entry, dict):
        return None
    if not _nonempty_str(entry.get("name")):
        return None
    path = entry.get("path_contains")
    if path is None:
        return {"name": entry["name"].strip(), "path_contains": ""}
    if not _nonempty_str(path):
        return None
    return {"name": entry["name"].strip(), "path_contains": path.strip()}


def kill_entries(raw: object) -> list[dict]:
    """``kill_first`` / ``kill_first_remote`` 的归一形式；非法项丢弃、重复项去重。"""
    if isinstance(raw, (str, dict)):
        raw = [raw]
    if not isinstance(raw, (list, tuple)):
        return []
    out: list[dict] = []
    for item in raw:
        norm = kill_entry(item)
        if norm and norm not in out:
            out.append(norm)
    return out


def _http_url(value: object) -> bool:
    if not _nonempty_str(value):
        return False
    try:
        parts = urlsplit(value.strip())
    except ValueError:
        return False
    return parts.scheme in ("http", "https") and bool(parts.netloc)


def _is_loopback_host(host: str) -> bool:
    text = host.strip()
    if text.lower() == "localhost":
        return True
    try:
        return ipaddress.ip_address(text).is_loopback
    except ValueError:
        return False


def _parse_hostport(value: object) -> tuple[str, int] | None:
    """解析 ``host:port``；支持 ``[::1]:11434``。非法返回 None。"""
    if not isinstance(value, str):
        return None
    text = value.strip()
    if not text:
        return None
    if text.startswith("["):
        host, sep, rest = text[1:].partition("]")
        if not sep or not rest.startswith(":"):
            return None
        port_text = rest[1:]
    else:
        host, sep, port_text = text.rpartition(":")
        if not sep or not host:
            return None
    if not host or not port_text.isdigit():
        return None
    port = int(port_text)
    if not 1 <= port <= 65535:
        return None
    return host, port


def _format_hostport(host: str, port: int) -> str:
    return f"[{host}]:{port}" if ":" in host else f"{host}:{port}"


def _safe_script_ref(rel: object) -> bool:
    """脚本引用必须是 tools/ops/<服务>/ 下的相对路径，扩展名受白名单限制。"""
    if not _nonempty_str(rel):
        return False
    text = rel.strip().replace("\\", "/")
    if text.startswith("/"):
        return False
    parts = text.split("/")
    if any(part in ("", ".", "..") for part in parts):
        return False
    if ":" in parts[0]:
        return False
    return PurePosixPath(text).suffix.lower() in _SCRIPT_EXTS


def _dict_items(value: object) -> list[dict] | None:
    """数组→其中的对象项；非数组返回 None（用来区分「空数组」与「类型不对」）。"""
    if not isinstance(value, list):
        return None
    return [item for item in value if isinstance(item, dict)]


def _interface_block(svc: object) -> dict | None:
    if not isinstance(svc, dict):
        return None
    block = svc.get("interface")
    return block if isinstance(block, dict) else None


def interface_of(svc: dict) -> dict | None:
    """取服务的 interface 块；没有或不是对象时返回 None。"""
    return _interface_block(svc)


def is_legacy(svc: dict) -> bool:
    """无 interface 块 = 旧式服务（按 probe/restart/stop/ops/settings 兼容）。"""
    return _interface_block(svc) is None


# ---------------------------------------------------------------- 校验

def validate_service(svc: dict, index: int | None = None) -> list[str]:
    """校验单个服务的 interface 声明；返回错误清单，空列表 = 通过。

    ``index`` 给出时错误路径以 ``services[<index>]`` 开头（配置级校验用）；
    省略时以 ``service`` 开头（单条校验用）。无 interface 的旧服务返回空列表。
    """
    root = "service" if index is None else f"services[{index}]"
    if not isinstance(svc, dict):
        return [f"{root}: 服务条目必须是对象"]
    if "interface" not in svc:
        return []
    block = svc.get("interface")
    if not isinstance(block, dict):
        return [f"{root}.interface: 必须是对象"]
    errors: list[str] = []
    _validate_interface(block, f"{root}.interface", errors)
    return errors


def _validate_interface(block: dict, path: str, errors: list[str]) -> None:
    version = block.get("version", _MISSING)
    if version is _MISSING:
        errors.append(f"{path}.version: 缺失（必须为 1）")
    elif not _is_int(version) or version != 1:
        errors.append(f"{path}.version: 必须为整数 1（当前 {version!r}）")

    if "lifecycle" in block:
        _validate_lifecycle(block["lifecycle"], f"{path}.lifecycle", errors)
    else:
        errors.append(f"{path}.lifecycle: 缺失（必须包含 status/start/restart/stop 四类）")

    if "mesh" in block:
        _validate_mesh(block["mesh"], f"{path}.mesh", errors)

    if "advanced" in block:
        _validate_advanced(block["advanced"], f"{path}.advanced", errors)


def _validate_lifecycle(lifecycle: object, path: str, errors: list[str]) -> None:
    if not isinstance(lifecycle, dict):
        errors.append(f"{path}: 必须是对象（必须包含 {'/'.join(LIFECYCLE_KEYS)} 四类）")
        return
    for key in LIFECYCLE_KEYS:
        spec = lifecycle.get(key, _MISSING)
        if spec is _MISSING:
            errors.append(f"{path}.{key}: 缺少该类（status/start/restart/stop 必须齐全）")
            continue
        if not isinstance(spec, dict):
            errors.append(f"{path}.{key}: 必须是对象（或 {{\"unsupported\": 原因}}）")
            continue
        if key == "status":
            _validate_status(spec, f"{path}.status", errors)
        else:
            _validate_lifecycle_action(spec, f"{path}.{key}", key, errors)


def _validate_lifecycle_action(spec: dict, path: str, key: str, errors: list[str]) -> None:
    """``start`` / ``restart`` / ``stop``：``unsupported`` 或合法 kind，二选一。"""
    allowed = STOP_KINDS if key == "stop" else START_KINDS
    has_unsupported = "unsupported" in spec
    has_kind = "kind" in spec
    if has_unsupported and has_kind:
        errors.append(f"{path}: 不能同时声明 kind 与 unsupported（二选一）")
    if has_unsupported and not _nonempty_str(spec.get("unsupported")):
        errors.append(f"{path}.unsupported: 原因不能为空字符串")
    if has_kind:
        kind = spec.get("kind")
        if not isinstance(kind, str) or kind not in allowed:
            errors.append(f"{path}.kind: 未知类型 {kind!r}"
                          f"（可选 {'、'.join(sorted(allowed))}）")
            return
        _validate_kind_required(spec, path, kind, errors)
    if not has_unsupported and not has_kind:
        errors.append(f"{path}: 必须二选一：{{\"unsupported\": 原因}} 或带 kind 的声明")


def _validate_kind_required(spec: dict, path: str, kind: str, errors: list[str]) -> None:
    if kind == "kill_port":
        port = spec.get("port")
        if not _is_int(port) or not 1 <= port <= 65535:
            errors.append(f"{path}.port: kill_port 必须提供 1–65535 的端口整数（当前 {port!r}）")
        return
    if kind == "kill_process":
        names = spec.get("names")
        if not isinstance(names, list) or not names or not all(kill_entry(n) for n in names):
            errors.append(f"{path}.names: kill_process 必须提供非空的进程名数组"
                          f"（进程名字符串，或 {{name, path_contains}}）")
        return
    field = _START_FIELD[kind]
    if not _nonempty_str(spec.get(field)):
        errors.append(f"{path}.{field}: {kind} 必须提供非空 {field}")


def _validate_status(spec: dict, path: str, errors: list[str]) -> None:
    has_unsupported = "unsupported" in spec
    has_probe = "probe" in spec
    if has_unsupported and has_probe:
        errors.append(f"{path}: 不能同时声明 probe 与 unsupported（二选一）")
    if has_unsupported and not _nonempty_str(spec.get("unsupported")):
        errors.append(f"{path}.unsupported: 原因不能为空字符串")
    if has_probe:
        _validate_probe(spec["probe"], f"{path}.probe", errors)
    elif not has_unsupported:
        errors.append(f"{path}: 必须声明 probe（或 {{\"unsupported\": 原因}}）")


def _validate_probe(probe: object, path: str, errors: list[str]) -> None:
    if not isinstance(probe, dict):
        errors.append(f"{path}: 必须是对象")
        return
    kind = probe.get("kind")
    if not isinstance(kind, str) or kind not in PROBE_KINDS:
        errors.append(f"{path}.kind: 未知探测方式 {kind!r}"
                      f"（可选 {'、'.join(sorted(PROBE_KINDS))}）")
        return
    if kind == "http":
        url = probe.get("url")
        if not _nonempty_str(url):
            errors.append(f"{path}.url: http 探针必须提供 url")
        elif not _http_url(url):
            errors.append(f"{path}.url: 必须是 http:// 或 https:// 地址（当前 {url!r}）")
        if "ok" in probe:
            ok = probe.get("ok")
            if (not isinstance(ok, list) or not ok
                    or not all(_is_int(code) and 100 <= code <= 599 for code in ok)):
                errors.append(f"{path}.ok: 必须是非空的 HTTP 状态码整数数组")
    elif kind == "tcp":
        if not _nonempty_str(probe.get("host")):
            errors.append(f"{path}.host: tcp 探针必须提供 host")
        port = probe.get("port")
        if not _is_int(port) or not 1 <= port <= 65535:
            errors.append(f"{path}.port: tcp 探针必须提供 1–65535 的端口整数（当前 {port!r}）")
    elif kind == "process":
        names = probe.get("names")
        names_ok = (isinstance(names, list) and bool(names)
                    and all(_nonempty_str(n) for n in names))
        if not _nonempty_str(probe.get("name")) and not names_ok:
            errors.append(f"{path}.name: process 探针必须提供 name 或非空的 names")
        if "names" in probe and not names_ok:
            errors.append(f"{path}.names: 必须是非空字符串数组")
        _validate_where(probe, path, errors)
    elif kind == "task":
        if not _nonempty_str(probe.get("name")):
            errors.append(f"{path}.name: task 探针必须提供 name")
        _validate_where(probe, path, errors)
    elif kind == "remote-port":
        port = probe.get("port")
        if not _is_int(port) or not 1 <= port <= 65535:
            errors.append(f"{path}.port: remote-port 探针必须提供 1–65535 的端口整数"
                          f"（当前 {port!r}）")


def _validate_where(probe: dict, path: str, errors: list[str]) -> None:
    if "where" in probe and probe["where"] not in ("local", "remote"):
        errors.append(f"{path}.where: 必须是 \"local\" 或 \"remote\"（当前 {probe['where']!r}）")


def _validate_mesh(mesh: object, path: str, errors: list[str]) -> None:
    if not isinstance(mesh, dict):
        errors.append(f"{path}: 必须是对象")
        return
    expose = mesh.get("expose", False)
    if not isinstance(expose, bool):
        errors.append(f"{path}.expose: 必须为 true/false（当前 {expose!r}）")
        return
    if not expose:
        return
    target = mesh.get("target")
    parsed = _parse_hostport(target)
    if parsed is None:
        errors.append(f"{path}.target: expose=true 时必须为 host:port"
                      f"（例如 127.0.0.1:11434，当前 {target!r}）")
    else:
        host, _target_port = parsed
        if not _is_loopback_host(host):
            errors.append(f"{path}.target: host 必须是回环地址"
                          f"（127.0.0.1/localhost/::1，当前 {host!r}）")
    port = mesh.get("port")
    if not _is_int(port) or not 1024 <= port <= 65535:
        errors.append(f"{path}.port: 必须为 1024–65535 的端口整数（当前 {port!r}）")
    protocol = mesh.get("protocol")
    if protocol != "tcp":
        errors.append(f"{path}.protocol: 必须为 \"tcp\"（当前 {protocol!r}）")


def _validate_advanced(advanced: object, path: str, errors: list[str]) -> None:
    if not isinstance(advanced, dict):
        errors.append(f"{path}: 必须是对象")
        return
    for key, validator in (("panels", _validate_panels),
                           ("settings", _validate_settings),
                           ("actions", _validate_actions)):
        if key not in advanced:
            continue
        items = advanced[key]
        sub = f"{path}.{key}"
        if not isinstance(items, list):
            errors.append(f"{sub}: 必须是数组")
            continue
        validator(items, sub, errors)


def _validate_unique_id(item: dict, path: str, seen: set[str],
                        label: str, errors: list[str]) -> None:
    ident = item.get("id")
    if not _nonempty_str(ident):
        errors.append(f"{path}.id: {label} id 必须是非空字符串")
        return
    if ident in seen:
        errors.append(f"{path}.id: 与前面的{label} id 重复（{ident!r}）")
        return
    seen.add(ident)


def _validate_panels(items: list, path: str, errors: list[str]) -> None:
    seen: set[str] = set()
    for i, panel in enumerate(items):
        sub = f"{path}[{i}]"
        if not isinstance(panel, dict):
            errors.append(f"{sub}: 必须是对象")
            continue
        _validate_unique_id(panel, sub, seen, "面板", errors)
        kind = panel.get("kind")
        if not isinstance(kind, str) or kind not in PANEL_KINDS:
            errors.append(f"{sub}.kind: 未知面板类型 {kind!r}"
                          f"（可选 {'、'.join(sorted(PANEL_KINDS))}）")
            continue
        if kind == "http":
            url = panel.get("url")
            if not _nonempty_str(url):
                errors.append(f"{sub}.url: http 面板必须提供 url")
            elif not _http_url(url):
                errors.append(f"{sub}.url: 必须是 http:// 或 https:// 地址（当前 {url!r}）")
        elif kind == "builtin":
            if not _nonempty_str(panel.get("source")):
                errors.append(f"{sub}.source: builtin 面板必须提供 source")
        elif kind == "script":
            _validate_script_field(panel, sub, errors)


def _validate_settings(items: list, path: str, errors: list[str]) -> None:
    seen: set[str] = set()
    for i, item in enumerate(items):
        sub = f"{path}[{i}]"
        if not isinstance(item, dict):
            errors.append(f"{sub}: 必须是对象")
            continue
        _validate_unique_id(item, sub, seen, "参数", errors)
        if not _nonempty_str(item.get("label")):
            errors.append(f"{sub}.label: 必须是非空字符串")
        typ = item.get("type")
        if not isinstance(typ, str) or typ not in FIELD_TYPES:
            errors.append(f"{sub}.type: 未知字段类型 {typ!r}"
                          f"（可选 {'、'.join(sorted(FIELD_TYPES))}）")
        else:
            _validate_field_type(item, sub, typ, errors, allow_from=False)
        if "adapter" not in item:
            errors.append(f"{sub}.adapter: 缺失（必须声明适配器）")
        else:
            _validate_adapter(item["adapter"], f"{sub}.adapter", errors)


def _validate_actions(items: list, path: str, errors: list[str]) -> None:
    seen: set[str] = set()
    for i, item in enumerate(items):
        sub = f"{path}[{i}]"
        if not isinstance(item, dict):
            errors.append(f"{sub}: 必须是对象")
            continue
        _validate_unique_id(item, sub, seen, "操作", errors)
        if not _nonempty_str(item.get("title")):
            errors.append(f"{sub}.title: 必须是非空字符串")
        level = item.get("level")
        if level not in ACTION_LEVELS:
            errors.append(f"{sub}.level: 必须是 \"read\" 或 \"write\"（当前 {level!r}）")
        if "adapter" not in item:
            errors.append(f"{sub}.adapter: 缺失（必须声明适配器）")
        else:
            _validate_adapter(item["adapter"], f"{sub}.adapter", errors)
        if "fields" not in item:
            continue
        fields = item["fields"]
        if not isinstance(fields, list):
            errors.append(f"{sub}.fields: 必须是数组")
            continue
        for j, field in enumerate(fields):
            fp = f"{sub}.fields[{j}]"
            if not isinstance(field, dict):
                errors.append(f"{fp}: 必须是对象")
                continue
            if not _nonempty_str(field.get("name")):
                errors.append(f"{fp}.name: 必须是非空字符串")
            typ = field.get("type")
            if not isinstance(typ, str) or typ not in FIELD_TYPES:
                errors.append(f"{fp}.type: 未知字段类型 {typ!r}"
                              f"（可选 {'、'.join(sorted(FIELD_TYPES))}）")
                continue
            _validate_field_type(field, fp, typ, errors, allow_from=True)


def _validate_field_type(item: dict, path: str, typ: str,
                         errors: list[str], *, allow_from: bool) -> None:
    if typ == "choice":
        choices = item.get("choices")
        choices_ok = (isinstance(choices, list) and bool(choices)
                      and all(isinstance(c, (str, int, float, bool)) for c in choices))
        if choices is not None and not choices_ok:
            errors.append(f"{path}.choices: 必须是非空的字符串/数字数组")
        elif choices is None and not (allow_from and _nonempty_str(item.get("from"))):
            errors.append(f"{path}.choices: choice 字段必须提供 choices"
                          + (" 或 from" if allow_from else ""))
    elif typ in ("int", "float"):
        lo, hi = item.get("min"), item.get("max")
        if lo is not None and not _is_number(lo):
            errors.append(f"{path}.min: 必须是数字")
        if hi is not None and not _is_number(hi):
            errors.append(f"{path}.max: 必须是数字")
        if _is_number(lo) and _is_number(hi) and lo > hi:
            errors.append(f"{path}.min: 不能大于 max（{lo} > {hi}）")
        step = item.get("step")
        if step is not None and not _is_number(step):
            errors.append(f"{path}.step: 必须是数字")


def _validate_adapter(adapter: object, path: str, errors: list[str]) -> None:
    """适配器：builtin 别名（字符串）或带 kind 的对象。"""
    if isinstance(adapter, str):
        if adapter not in ADAPTER_KINDS:
            errors.append(f"{path}: 未知适配器 {adapter!r}"
                          f"（可选 {'、'.join(sorted(ADAPTER_KINDS))}）")
        return
    if not isinstance(adapter, dict):
        errors.append(f"{path}: 必须是适配器对象或 builtin 别名字符串")
        return
    kind = adapter.get("kind")
    if not isinstance(kind, str) or kind not in ADAPTER_KINDS:
        errors.append(f"{path}.kind: 未知适配器类型 {kind!r}"
                      f"（可选 {'、'.join(sorted(ADAPTER_KINDS))}）")
        return
    if kind == "json_file":
        if not _nonempty_str(adapter.get("path")):
            errors.append(f"{path}.path: json_file 必须提供 path")
        if "keys" in adapter and not isinstance(adapter["keys"], dict):
            errors.append(f"{path}.keys: 必须是对象（字段名 → 文件中的键）")
    elif kind == "http_json":
        urls = [adapter.get(key) for key in ("url", "get", "set")]
        if not any(_nonempty_str(url) for url in urls):
            errors.append(f"{path}: http_json 至少需要 url/get/set 之一")
        for key in ("url", "get", "set"):
            url = adapter.get(key)
            if url is not None and not _http_url(url):
                errors.append(f"{path}.{key}: 必须是 http:// 或 https:// 地址（当前 {url!r}）")
        method = adapter.get("method")
        if method is not None and (not isinstance(method, str)
                                   or method.upper() not in _HTTP_METHODS):
            errors.append(f"{path}.method: 必须是 GET/POST（当前 {method!r}）")
    elif kind == "script":
        _validate_script_field(adapter, path, errors)


def _validate_script_field(container: dict, path: str, errors: list[str]) -> None:
    rel = container.get("script")
    if not _nonempty_str(rel):
        errors.append(f"{path}.script: script 必须提供非空脚本相对路径")
    elif not _safe_script_ref(rel):
        errors.append(f"{path}.script: 必须是 tools/ops/<服务>/ 下的相对路径"
                      f"（禁止绝对路径、.. 与非 .ps1/.py/.cmd 扩展名，当前 {rel!r}）")


def validate_config(cfg: dict) -> list[dict]:
    """校验整份配置里的 services；返回每个服务的结果（``errors`` 为空 = 通过）。"""
    entries: list[dict] = []
    services = cfg.get("services") if isinstance(cfg, dict) else None
    if not isinstance(services, list):
        return [{"id": "", "name": "", "errors": ["services: 必须是数组"]}]
    seen: dict[str, int] = {}
    for i, svc in enumerate(services):
        root = f"services[{i}]"
        if not isinstance(svc, dict):
            entries.append({"id": "", "name": "", "errors": [f"{root}: 服务条目必须是对象"]})
            continue
        sid = svc.get("id")
        name = svc.get("name") if isinstance(svc.get("name"), str) else ""
        errors: list[str] = []
        if not _nonempty_str(sid):
            errors.append(f"{root}.id: 必须是非空字符串")
            sid_out = ""
        else:
            sid_out = sid
            if sid in seen:
                errors.append(f"{root}.id: 与 services[{seen[sid]}] 重复（{sid!r}）")
            else:
                seen[sid] = i
        errors.extend(validate_service(svc, index=i))
        entries.append({"id": sid_out, "name": name, "errors": errors})
    return entries


# ---------------------------------------------------------------- 归一化视图

def _reason(spec: dict) -> str:
    reason = spec.get("unsupported")
    return reason.strip() if _nonempty_str(reason) else "未声明支持"


def _restart_from_class(spec: object) -> dict | None:
    """把 interface 的 start/restart 类映射成旧 ``restart`` 视图。"""
    if not isinstance(spec, dict):
        return None
    kind = spec.get("kind")
    if not isinstance(kind, str) or kind not in START_KINDS:
        return None
    out: dict = {"kind": kind}
    for key in ("exe", "path", "args", "cwd", "env", "hidden", "name", "log", "log_after",
                "kill_port", "kill_remote_port", "wait_port", "wait_remote_port",
                "wait_process", "wait_remote_process", "wait_s", "probe_cmd", "probe_log",
                "warn", "why", "note"):
        if key in spec:
            value = spec[key]
            out[key] = list(value) if isinstance(value, list) else (
                dict(value) if isinstance(value, dict) else value)
    return out


def _stop_from_class(spec: object) -> dict | None:
    """把 interface 的 stop 类映射成旧 ``stop`` 视图；不可执行返回 None。"""
    if not isinstance(spec, dict) or "unsupported" in spec:
        return None
    kind = spec.get("kind")
    out: dict = {}
    if kind == "kill_port":
        port = spec.get("port")
        if not _is_int(port) or not 1 <= port <= 65535:
            return None
        out["kill_port"] = port
    elif kind == "kill_process":
        names = kill_entries(spec.get("names"))
        if not names:
            return None
        out["kill_first"] = names
    else:
        return None
    if _nonempty_str(spec.get("warn")):
        out["warn"] = spec["warn"]
    return out


def _probe_from_status(status: object, legacy_probe: dict | None) -> dict | None:
    if not isinstance(status, dict):
        return legacy_probe
    probe = status.get("probe")
    if isinstance(probe, dict):
        return dict(probe)
    if "unsupported" in status:
        return None
    return legacy_probe


def _settings_from_block(block: dict, legacy_settings: list[dict]) -> list[dict]:
    advanced = block.get("advanced")
    if isinstance(advanced, dict) and "settings" in advanced:
        items = _dict_items(advanced["settings"])
        return items if items is not None else []
    return legacy_settings


def normalize(svc: dict) -> dict:
    """统一视图：``{"probe","restart","stop","settings","ops","interface"}``。

    ``interface`` 存在时以声明为准（``unsupported`` 的类映射成「不可执行」），
    声明缺失的类回落旧字段；无 interface 时整份回落旧字段。任何输入都不抛异常。
    """
    if not isinstance(svc, dict):
        return {"probe": None, "restart": {}, "stop": None,
                "settings": [], "ops": [], "interface": None}
    legacy_probe = svc.get("probe") if isinstance(svc.get("probe"), dict) else None
    legacy_restart = dict(svc["restart"]) if isinstance(svc.get("restart"), dict) else {}
    legacy_stop = dict(svc["stop"]) if isinstance(svc.get("stop"), dict) else None
    legacy_settings = _dict_items(svc.get("settings")) or []
    legacy_ops = _dict_items(svc.get("ops")) or []

    block = interface_of(svc)
    if block is None:
        return {"probe": legacy_probe, "restart": legacy_restart, "stop": legacy_stop,
                "settings": legacy_settings, "ops": legacy_ops, "interface": None}

    lifecycle = block.get("lifecycle")
    lifecycle = lifecycle if isinstance(lifecycle, dict) else {}

    status = lifecycle.get("status")
    probe = _probe_from_status(status, legacy_probe)

    restart: dict | None = None
    restart_cls = lifecycle.get("restart")
    if isinstance(restart_cls, dict):
        restart = ({"kind": "none", "why": _reason(restart_cls)}
                   if "unsupported" in restart_cls else _restart_from_class(restart_cls))
    if restart is None:
        start_cls = lifecycle.get("start")
        if isinstance(start_cls, dict) and "unsupported" not in start_cls:
            restart = _restart_from_class(start_cls)
    if restart is None:
        restart = dict(legacy_restart)

    stop: dict | None = None
    stop_cls = lifecycle.get("stop")
    if isinstance(stop_cls, dict):
        # stop 显式声明 unsupported 时保持「不可停」，不回落旧字段。
        stop = _stop_from_class(stop_cls)
        if stop is None and "unsupported" not in stop_cls:
            stop = legacy_stop
    else:
        stop = legacy_stop

    return {"probe": probe, "restart": restart, "stop": stop,
            "settings": _settings_from_block(block, legacy_settings),
            "ops": legacy_ops, "interface": block}


# ---------------------------------------------------------------- 取数

def mesh_catalog(cfg: dict) -> list[dict]:
    """隧道目录：仅 ``interface.mesh.expose=true`` 且 target 合法的服务。"""
    out: list[dict] = []
    services = cfg.get("services") if isinstance(cfg, dict) else None
    if not isinstance(services, list):
        return out
    for svc in services:
        block = interface_of(svc)
        if block is None:
            continue
        mesh = block.get("mesh")
        if not isinstance(mesh, dict) or mesh.get("expose") is not True:
            continue
        parsed = _parse_hostport(mesh.get("target"))
        if parsed is None:
            continue
        host, target_port = parsed
        if not _is_loopback_host(host) or mesh.get("protocol") != "tcp":
            continue
        sid = svc.get("id")
        if not _nonempty_str(sid):
            continue
        port = mesh.get("port")
        if not _is_int(port) or not 1024 <= port <= 65535:
            port = target_port
        name = svc.get("name") if isinstance(svc.get("name"), str) else ""
        out.append({"id": sid, "name": name or sid, "port": port,
                    "target": _format_hostport(host, target_port),
                    "protocol": "tcp", "enabled": True})
    return out


def advanced_panels(svc: dict) -> list[dict]:
    """服务声明的只读面板（``advanced.panels``）。无声明返回空列表。"""
    block = _interface_block(svc)
    if block is None:
        return []
    advanced = block.get("advanced")
    if not isinstance(advanced, dict):
        return []
    return _dict_items(advanced.get("panels")) or []


def advanced_settings(svc: dict) -> list[dict]:
    """可写参数：优先 ``advanced.settings``，未声明时回落旧 ``settings``。"""
    block = _interface_block(svc)
    if block is not None:
        advanced = block.get("advanced")
        if isinstance(advanced, dict) and "settings" in advanced:
            return _dict_items(advanced["settings"]) or []
    if not isinstance(svc, dict):
        return []
    return _dict_items(svc.get("settings")) or []


def advanced_actions(svc: dict) -> list[dict]:
    """服务声明的动作（``advanced.actions``）。无声明返回空列表。"""
    block = _interface_block(svc)
    if block is None:
        return []
    advanced = block.get("advanced")
    if not isinstance(advanced, dict):
        return []
    return _dict_items(advanced.get("actions")) or []

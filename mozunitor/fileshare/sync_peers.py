"""同步引擎的 peer 清单与客户端分发。

桌面进程把 mesh 节点与已配对设备合并成一份清单：mesh 行原样保留，设备行统一
标注 ``kind="device"``，客户端按这个字段分发。selftest 直接测这里，避免把
``monitor_server`` 的 Web 服务 import 链带进测试。
"""

import time

DEVICE_ONLINE_S = 120.0


def device_peer_rows(devices, *, now: float | None = None) -> list[dict]:
    """设备记录转同步 peer 行；在线只看 ``last_seen``，不发网络请求。"""
    current = time.time() if now is None else float(now)
    rows = []
    for rec in devices or []:
        if not isinstance(rec, dict) or rec.get("revoked"):
            continue
        if str(rec.get("scope") or "write") != "write":
            continue
        device_id = str(rec.get("id") or "")
        if not device_id:
            continue
        last_seen = float(rec.get("last_seen") or 0.0)
        rows.append({"id": device_id,
                     "name": str(rec.get("name") or device_id),
                     "online": current - last_seen <= DEVICE_ONLINE_S,
                     "fileshare": True,
                     "kind": "device"})
    return rows


def peer_rows(mesh_rows, devices, *, now: float | None = None) -> list[dict]:
    """mesh 行在前（形状不变），设备行追加在后。"""
    return list(mesh_rows or []) + device_peer_rows(devices, now=now)


def client_for_peer(peer: dict, mesh_factory):
    """设备行走通道客户端，其余交给 ``mesh_factory``。"""
    if peer.get("kind") == "device":
        from . import device_channel
        return device_channel.DeviceFileshareClient(
            peer, device_channel.get_hub(), timeout=600.0)
    return mesh_factory(peer)

"""Mozunitor 安全核心（1.2.0：账号互联与 mesh）。

设计见 docs/SPEC.md 与 docs/SPEC-1.2.md：零隐式信任、账号挑战应答、设备配对与 TLS；
本包只放与 HTTP 传输无关的安全原语。
"""

__version__ = "1.2.0"          # B 位：节点发现、账号互联与统一服务入口

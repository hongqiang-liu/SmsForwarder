#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
临时获取 QQ 机器人测试目标的 OpenID（仅依赖 Python 标准库，无需 pip 安装）。

用法：
    1. 在仓库根目录准备 qqbot-test.txt（已在 .gitignore 中）：
           appId=你的AppID
           appSecret=你的AppSecret
    2. 运行：
           python scripts/qqbot_get_openid.py
    3. 按提示用 QQ 给机器人发送消息：
       - 单聊：先加机器人为好友，直接发一条消息
       - 群聊：把机器人拉进群，在群里 @机器人 发一条消息
       收到事件后脚本会打印对应的 targetType / targetId，并自动退出。
    4. 如希望自动写入 qqbot-test.txt，可加 --save 参数：
           python scripts/qqbot_get_openid.py --save

说明：
    - 不会打印 access_token / appSecret。
    - 单聊事件 C2C_MESSAGE_CREATE -> author.user_openid
    - 群聊事件 GROUP_AT_MESSAGE_CREATE -> 顶层 group_openid
    - OpenID 与 AppID 绑定，换机器人后需重新获取。
"""

from __future__ import annotations

import argparse
import base64
import json
import os
import select
import socket
import ssl
import struct
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

API_BASE = "https://api.bot.qq.com"
TOKEN_URL = f"{API_BASE}/app/getAppAccessToken"
GATEWAY_URLS = [f"{API_BASE}/gateway", f"{API_BASE}/gateway/bot"]
INTENTS_GROUP_AND_C2C = 1 << 25  # GROUP_AND_C2C_EVENT = 33554432
HTTP_TIMEOUT = 15


class ConfigError(Exception):
    pass


class WebSocketClosed(Exception):
    pass


def log(msg: str) -> None:
    print(msg, flush=True)


def load_config(path: Path) -> dict[str, str]:
    if not path.exists():
        raise ConfigError(
            f"配置文件不存在：{path}\n"
            f"请在该文件中写入：\n  appId=你的AppID\n  appSecret=你的AppSecret"
        )
    cfg: dict[str, str] = {}
    for raw in path.read_text(encoding="utf-8-sig").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or line.startswith(";"):
            continue
        if "=" in line:
            k, v = line.split("=", 1)
        elif ":" in line:
            k, v = line.split(":", 1)
        else:
            continue
        k = k.strip()
        v = v.strip().strip('"').strip("'")
        if k:
            cfg[k] = v
    return cfg


def cfg_get(cfg: dict[str, str], key: str) -> str:
    for k, v in cfg.items():
        if k.lower() == key.lower() and v:
            return v
    return ""


def http_json(url: str, method: str = "GET", headers: dict[str, str] | None = None,
              body: dict | None = None) -> dict:
    data = None
    req_headers = {"Accept": "application/json"}
    if headers:
        req_headers.update(headers)
    if body is not None:
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        req_headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, headers=req_headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=HTTP_TIMEOUT) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", errors="replace")
        raise RuntimeError(f"HTTP {e.code} 请求 {url} 失败：{raw[:500]}") from None
    except urllib.error.URLError as e:
        raise RuntimeError(f"网络请求 {url} 失败：{e.reason}") from None
    try:
        return json.loads(raw)
    except json.JSONDecodeError:
        raise RuntimeError(f"接口返回非 JSON（{url}）：{raw[:500]}") from None


def get_access_token(app_id: str, app_secret: str) -> str:
    resp = http_json(
        TOKEN_URL,
        method="POST",
        body={"appId": app_id, "clientSecret": app_secret},
    )
    token = resp.get("access_token")
    if not token:
        code = resp.get("code")
        message = resp.get("message") or resp.get("msg") or ""
        raise RuntimeError(f"获取 access_token 失败：code={code}, message={message}")
    expires_in = resp.get("expires_in")
    log(f"[1/3] 已获取 access_token（有效期 {expires_in} 秒，内容已隐藏）")
    return str(token)


def get_gateway_url(token: str) -> str:
    last_err: Exception | None = None
    for url in GATEWAY_URLS:
        try:
            resp = http_json(url, headers={"Authorization": f"QQBot {token}"})
            gw = resp.get("url")
            if gw:
                log(f"[2/3] 已获取 WebSocket 网关：{gw}")
                return gw
            last_err = RuntimeError(f"{url} 未返回 url 字段：{resp}")
        except RuntimeError as e:
            last_err = e
    raise RuntimeError(f"获取 WebSocket 网关失败：{last_err}")


class SimpleWebSocket:
    """极简 WebSocket 客户端（仅支持 wss，文本帧 + ping/pong/close）。"""

    def __init__(self, url: str):
        self.url = url
        self.sock: ssl.SSLSocket | None = None
        self._buf = bytearray()

    def connect(self) -> None:
        u = urllib.parse.urlparse(self.url)
        if u.scheme != "wss":
            raise RuntimeError(f"仅支持 wss 网关，实际为：{self.url}")
        host = u.hostname or ""
        port = u.port or 443
        path = u.path or "/"
        if u.query:
            path += "?" + u.query

        raw = socket.create_connection((host, port), timeout=HTTP_TIMEOUT)
        ctx = ssl.create_default_context()
        self.sock = ctx.wrap_socket(raw, server_hostname=host)
        self.sock.settimeout(HTTP_TIMEOUT)

        key = base64.b64encode(os.urandom(16)).decode("ascii")
        handshake = (
            f"GET {path} HTTP/1.1\r\n"
            f"Host: {host}\r\n"
            f"Upgrade: websocket\r\n"
            f"Connection: Upgrade\r\n"
            f"Sec-WebSocket-Key: {key}\r\n"
            f"Sec-WebSocket-Version: 13\r\n"
            f"\r\n"
        )
        self.sock.sendall(handshake.encode("ascii"))

        resp = b""
        while b"\r\n\r\n" not in resp:
            chunk = self.sock.recv(4096)
            if not chunk:
                raise RuntimeError("WebSocket 握手连接被关闭")
            resp += chunk
            if len(resp) > 65536:
                raise RuntimeError("WebSocket 握手响应异常")
        head, _, rest = resp.partition(b"\r\n\r\n")
        status_line = head.split(b"\r\n", 1)[0].decode("latin-1", errors="replace")
        if " 101 " not in status_line:
            raise RuntimeError(f"WebSocket 握手失败：{status_line}\n{head.decode('latin-1', errors='replace')[:500]}")
        self._buf.extend(rest)

    def close(self) -> None:
        if self.sock is not None:
            try:
                self.send_frame(0x8, b"")
            except Exception:
                pass
            try:
                self.sock.close()
            except Exception:
                pass
            self.sock = None

    def send_frame(self, opcode: int, payload: bytes) -> None:
        assert self.sock is not None
        header = bytearray([0x80 | opcode])
        n = len(payload)
        if n < 126:
            header.append(0x80 | n)
        elif n < 65536:
            header.append(0x80 | 126)
            header += struct.pack(">H", n)
        else:
            header.append(0x80 | 127)
            header += struct.pack(">Q", n)
        mask = os.urandom(4)
        header += mask
        masked = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
        self.sock.sendall(bytes(header) + masked)

    def send_json(self, obj: dict) -> None:
        self.send_frame(0x1, json.dumps(obj, ensure_ascii=False).encode("utf-8"))

    def _recv_exact(self, n: int) -> bytes:
        assert self.sock is not None
        while len(self._buf) < n:
            chunk = self.sock.recv(max(4096, n - len(self._buf)))
            if not chunk:
                raise WebSocketClosed("连接已关闭")
            self._buf.extend(chunk)
        out = bytes(self._buf[:n])
        del self._buf[:n]
        return out

    def _recv_first(self, timeout: float) -> bytes | None:
        assert self.sock is not None
        if self._buf:
            b = bytes(self._buf[:1])
            del self._buf[:1]
            return b
        try:
            if self.sock.pending() == 0:
                readable, _, _ = select.select([self.sock], [], [], timeout)
                if not readable:
                    return None
        except (OSError, ValueError):
            raise WebSocketClosed("连接已关闭") from None
        try:
            chunk = self.sock.recv(4096)
        except (socket.timeout, TimeoutError):
            return None
        except ssl.SSLError as e:
            raise WebSocketClosed(f"SSL 错误：{e}") from None
        if not chunk:
            raise WebSocketClosed("连接已关闭")
        self._buf.extend(chunk)
        b = bytes(self._buf[:1])
        del self._buf[:1]
        return b

    def recv_text(self, timeout: float = 0.5) -> str | None:
        """读取一条完整文本消息；等待首字节超时返回 None（用于驱动心跳）。"""
        fragments = bytearray()
        while True:
            first = self._recv_first(timeout if not fragments else 10.0)
            if first is None:
                return None
            b0 = first[0]
            b1 = self._recv_exact(1)[0]
            fin = (b0 & 0x80) != 0
            opcode = b0 & 0x0F
            masked = (b1 & 0x80) != 0
            length = b1 & 0x7F
            if length == 126:
                length = struct.unpack(">H", self._recv_exact(2))[0]
            elif length == 127:
                length = struct.unpack(">Q", self._recv_exact(8))[0]
            mask = self._recv_exact(4) if masked else None
            data = self._recv_exact(length) if length else b""
            if mask:
                data = bytes(b ^ mask[i % 4] for i, b in enumerate(data))

            if opcode == 0x9:  # ping
                self.send_frame(0xA, data)
                continue
            if opcode == 0xA:  # pong
                continue
            if opcode == 0x8:  # close
                raise WebSocketClosed("服务端关闭连接")
            if opcode in (0x1, 0x2):
                fragments = bytearray(data)
            elif opcode == 0x0:
                fragments.extend(data)
            else:
                continue
            if fin:
                return fragments.decode("utf-8", errors="replace")


def save_to_config(path: Path, target_type: str, target_id: str) -> None:
    try:
        lines = path.read_text(encoding="utf-8-sig").splitlines()
    except OSError:
        lines = []
    updates = {"targetType": target_type, "targetId": target_id}
    seen: set[str] = set()
    out: list[str] = []
    for line in lines:
        stripped = line.strip()
        if "=" in stripped and not stripped.startswith("#"):
            k = stripped.split("=", 1)[0].strip()
            low = k.lower()
            if low in ("targettype", "targetid"):
                key = "targetType" if low == "targettype" else "targetId"
                out.append(f"{key}={updates[key]}")
                seen.add(low)
                continue
        out.append(line)
    if "targettype" not in seen:
        out.append(f"targetType={target_type}")
    if "targetid" not in seen:
        out.append(f"targetId={target_id}")
    path.write_text("\n".join(out).rstrip("\n") + "\n", encoding="utf-8")
    log(f"[已写入] {path} 的 targetType / targetId")


def main() -> int:
    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")  # type: ignore[attr-defined]
        sys.stderr.reconfigure(encoding="utf-8", errors="replace")  # type: ignore[attr-defined]
    except Exception:
        pass

    parser = argparse.ArgumentParser(description="临时获取 QQ 机器人单聊/群聊目标 OpenID")
    parser.add_argument(
        "--config",
        default=str(Path(__file__).resolve().parent.parent / "qqbot-test.txt"),
        help="配置文件路径（默认：仓库根目录 qqbot-test.txt）",
    )
    parser.add_argument("--save", action="store_true", help="收到 OpenID 后自动写回配置文件")
    args = parser.parse_args()
    cfg_path = Path(args.config)

    try:
        cfg = load_config(cfg_path)
        app_id = cfg_get(cfg, "appId")
        app_secret = cfg_get(cfg, "appSecret")
        if not app_id or not app_secret:
            raise ConfigError(f"{cfg_path} 中缺少 appId 或 appSecret")

        token = get_access_token(app_id, app_secret)
        gateway_url = get_gateway_url(token)
        ws = SimpleWebSocket(gateway_url)
        log("[3/3] 正在连接 WebSocket 网关…")
        ws.connect()

        heartbeat_sec = 45.0
        next_heartbeat = time.monotonic() + heartbeat_sec
        last_seq: int | None = None
        identified = False
        waiting_notice = False

        while True:
            now = time.monotonic()
            if identified and now >= next_heartbeat:
                ws.send_json({"op": 1, "d": last_seq})
                next_heartbeat = now + heartbeat_sec

            try:
                text = ws.recv_text(timeout=0.5)
            except WebSocketClosed as e:
                log(f"连接已断开：{e}")
                return 2
            if text is None:
                continue

            try:
                msg = json.loads(text)
            except json.JSONDecodeError:
                continue
            if isinstance(msg.get("s"), int):
                last_seq = msg["s"]
            op = msg.get("op")

            if op == 10:  # Hello
                hb_ms = (msg.get("d") or {}).get("heartbeat_interval") or 45000
                heartbeat_sec = max(5.0, float(hb_ms) / 1000.0)
                next_heartbeat = time.monotonic() + heartbeat_sec
                ws.send_json({
                    "op": 2,
                    "d": {
                        "token": f"QQBot {token}",
                        "intents": INTENTS_GROUP_AND_C2C,
                        "shard": [0, 1],
                        "properties": {
                            "$os": "windows",
                            "$browser": "smsforwarder-poc",
                            "$device": "pc",
                        },
                    },
                })
                identified = True
            elif op == 11:  # Heartbeat ACK
                continue
            elif op == 1:  # 服务端要求立即心跳
                ws.send_json({"op": 1, "d": last_seq})
            elif op == 7:  # Reconnect
                log("服务端要求重连，请重新运行脚本。")
                return 2
            elif op == 9:  # Invalid Session
                log("会话失效，重新 Identify…")
                ws.send_json({
                    "op": 2,
                    "d": {
                        "token": f"QQBot {token}",
                        "intents": INTENTS_GROUP_AND_C2C,
                        "shard": [0, 1],
                        "properties": {"$os": "windows", "$browser": "smsforwarder-poc", "$device": "pc"},
                    },
                })
                identified = True
            elif op == 0:  # Dispatch
                event_type = msg.get("t")
                d = msg.get("d") or {}
                if event_type == "READY":
                    log("已连接成功（READY）。")
                    log("")
                    log("请现在用手机 QQ 向机器人发送一条消息：")
                    log("  - 单聊：直接发送消息（需先添加机器人为好友）")
                    log("  - 群聊：在群里 @机器人 发送消息")
                    log("等待消息事件中…（Ctrl+C 取消）")
                    waiting_notice = True
                    continue

                if event_type == "C2C_MESSAGE_CREATE":
                    author = d.get("author") or {}
                    openid = author.get("user_openid") or author.get("id") or ""
                    if not openid:
                        log(f"收到单聊事件，但未解析到 user_openid：{json.dumps(d, ensure_ascii=False)[:500]}")
                        continue
                    log("")
                    log("[事件] 单聊消息 C2C_MESSAGE_CREATE")
                    log(f"  user_openid : {openid}")
                    log(f"  msg_id      : {d.get('id', '')}")
                    log(f"  content     : {d.get('content', '')}")
                    log("")
                    log("请将下面两行填入 qqbot-test.txt：")
                    log("  targetType=user")
                    log(f"  targetId={openid}")
                    if args.save:
                        save_to_config(cfg_path, "user", openid)
                    ws.close()
                    return 0

                if event_type in ("GROUP_AT_MESSAGE_CREATE", "GROUP_MESSAGE_CREATE"):
                    author = d.get("author") or {}
                    group_openid = d.get("group_openid") or ""
                    member_openid = author.get("member_openid") or ""
                    if not group_openid:
                        log(f"收到群聊事件，但未解析到 group_openid：{json.dumps(d, ensure_ascii=False)[:500]}")
                        continue
                    log("")
                    log(f"[事件] 群聊消息 {event_type}")
                    log(f"  group_openid        : {group_openid}")
                    log(f"  author.member_openid: {member_openid}")
                    log(f"  msg_id              : {d.get('id', '')}")
                    log(f"  content             : {d.get('content', '')}")
                    log("")
                    log("请将下面两行填入 qqbot-test.txt（群聊目标）：")
                    log("  targetType=group")
                    log(f"  targetId={group_openid}")
                    if args.save:
                        save_to_config(cfg_path, "group", group_openid)
                    ws.close()
                    return 0

                # 其它事件忽略
                if not waiting_notice:
                    continue

    except KeyboardInterrupt:
        log("\n已取消。")
        return 130
    except ConfigError as e:
        log(f"配置错误：{e}")
        return 1
    except RuntimeError as e:
        log(f"失败：{e}")
        return 1


if __name__ == "__main__":
    sys.exit(main())

#!/usr/bin/env python3
"""模拟第三方平台客户端，连接已经运行的 Firestation 站端 HTTP 接口。

示例：
    python -X utf8 tools/partner_client.py --password "$env:FIRE_ADMIN_PASSWORD"
    python -X utf8 tools/partner_client.py --scenario smoke --device-id S-A
    python -X utf8 tools/partner_client.py --scenario watch --rounds 5 --interval 2

普通明文联调模式只依赖 Python 标准库。脚本不会启动站端、数据库或 MQTT，
也不会调用站内 /api/v1 接口。
它只使用第三方协议中的 token 请求头和表单参数。
"""
from __future__ import annotations

import argparse
import base64
import getpass
import json
import os
import subprocess
import sys
import time
from datetime import datetime, timezone, timedelta
from typing import Any
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode, urlsplit, urlunsplit
from urllib.request import Request, urlopen

UTC8 = timezone(timedelta(hours=8))
BEGIN = "2000-01-01 00:00:00"
END = "2099-12-31 23:59:59"


def default_base_url() -> str:
    """优先接入告警控制联调发布的随机端口，找不到时使用固定站端端口。"""
    marker = os.path.join(os.path.dirname(os.path.dirname(__file__)), "target", "operations.port")
    try:
        with open(marker, encoding="ascii") as handle:
            port = handle.read().strip()
        if port.isdigit() and 0 < int(port) <= 65535:
            return f"http://127.0.0.1:{port}"
    except (FileNotFoundError, OSError, UnicodeError):
        pass
    return "http://127.0.0.1:18080"


class PartnerError(RuntimeError):
    """第三方 HTTP 调用失败。"""

    def __init__(self, status: int, path: str, payload: Any):
        self.status = status
        self.path = path
        self.payload = payload
        message = payload.get("message", "请求失败") if isinstance(payload, dict) else str(payload)
        super().__init__(f"HTTP {status} {path}: {message}")


def encrypt_credential(value: str, key: str, iv: str) -> str:
    """按 PartnerSession 的 AES-256-CBC/PKCS5Padding 规则加密登录字段。

    安全检测版需要安装 cryptography。普通联调站不设置 FIRE_PARTNER_KEY，
    此时会直接发送 UTF-8 表单字段。
    """
    try:
        from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
        from cryptography.hazmat.primitives import padding
    except ImportError as error:
        raise SystemExit(
            "检测到 FIRE_PARTNER_KEY/FIRE_PARTNER_IV，但当前 Python 没有 cryptography。"
            "请安装 cryptography，或在普通联调站清除这两个环境变量。"
        ) from error
    padder = padding.PKCS7(128).padder()
    padded = padder.update(value.encode("utf-8")) + padder.finalize()
    cipher = Cipher(algorithms.AES(key.encode("utf-8")), modes.CBC(iv.encode("utf-8")))
    encryptor = cipher.encryptor()
    encrypted = encryptor.update(padded) + encryptor.finalize()
    return base64.b64encode(encrypted).decode("ascii")


def read_clipboard() -> str:
    """从 Windows 剪贴板读取口令，避免在隐藏输入框里粘贴。"""
    if os.name != "nt":
        raise SystemExit("--clipboard 仅支持 Windows，请改用 --password 或交互输入。")
    try:
        result = subprocess.run(
            ["powershell.exe", "-NoProfile", "-NonInteractive", "-Command", "Get-Clipboard -Raw"],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            check=True,
        )
    except (OSError, subprocess.SubprocessError) as error:
        raise SystemExit(f"读取 Windows 剪贴板失败: {error}") from error
    password = result.stdout.rstrip("\r\n")
    if not password:
        raise SystemExit("Windows 剪贴板为空，请先复制联调窗口中的口令。")
    return password


class PartnerClient:
    """最小第三方平台 HTTP 客户端。"""

    def __init__(self, base_url: str, username: str, password: str, timeout: float = 15.0):
        parsed = urlsplit(base_url)
        if parsed.scheme not in {"http", "https"} or not parsed.netloc:
            raise ValueError("--base-url 必须是 http://host:port 或 https://host:port")
        self.base_url = urlunsplit((parsed.scheme, parsed.netloc, "", "", "")).rstrip("/")
        self.username = username
        self.password = password
        self.timeout = timeout
        self.token = ""
        self.key = os.environ.get("FIRE_PARTNER_KEY", "")
        self.iv = os.environ.get("FIRE_PARTNER_IV", "")
        if bool(self.key) != bool(self.iv) or (self.key and (len(self.key) != 32 or len(self.iv) != 16)):
            raise ValueError("FIRE_PARTNER_KEY 必须为 32 字节，FIRE_PARTNER_IV 必须为 16 字节，且必须同时设置")

    def _url(self, path: str, params: dict[str, Any] | None = None) -> str:
        if not path.startswith("/"):
            path = "/" + path
        if params:
            query = urlencode([(key, value) for key, value in params.items() if value is not None], doseq=True)
            return self.base_url + path + ("?" + query if query else "")
        return self.base_url + path

    def request(self, method: str, path: str, params: dict[str, Any] | None = None) -> Any:
        headers = {"Accept": "application/json", "User-Agent": "firestation-partner-simulator/1.0"}
        if self.token:
            headers["token"] = self.token
        body = None
        if method.upper() == "POST":
            headers["Content-Type"] = "application/x-www-form-urlencoded"
            body = urlencode([(key, value) for key, value in (params or {}).items() if value is not None]).encode("utf-8")
            url = self._url(path)
        else:
            url = self._url(path, params)
        request = Request(url, data=body, headers=headers, method=method.upper())
        try:
            with urlopen(request, timeout=self.timeout) as response:
                raw = response.read()
                status = response.status
        except HTTPError as error:
            raw = error.read()
            status = error.code
        except (URLError, TimeoutError, OSError) as error:
            raise PartnerError(0, path, str(error)) from error
        try:
            payload = json.loads(raw.decode("utf-8")) if raw else None
        except json.JSONDecodeError:
            payload = raw.decode("utf-8", errors="replace")
        if status < 200 or status >= 300:
            raise PartnerError(status, path, payload)
        return payload

    def login(self) -> str:
        username, password = self.username, self.password
        if self.key:
            username = encrypt_credential(username, self.key, self.iv)
            password = encrypt_credential(password, self.key, self.iv)
        payload = self.request("POST", "/sys/login", {"userName": username, "password": password})
        self.token = str(payload.get("token", "")) if isinstance(payload, dict) else ""
        if not self.token:
            raise PartnerError(200, "/sys/login", payload)
        return self.token

    def get(self, path: str, **params: Any) -> Any:
        return self.request("GET", path, params)

    def post(self, path: str, **params: Any) -> Any:
        return self.request("POST", path, params)


def print_result(label: str, payload: Any, as_json: bool) -> None:
    if as_json:
        print(json.dumps({"operation": label, "data": payload}, ensure_ascii=False, indent=2, default=str))
        return
    if label.startswith("W04"):
        values = payload.get("currentData", {}) if isinstance(payload, dict) else {}
        keys = ("smokeline", "errortype", "alarmtype", "status", "tempsign", "temperature", "humidity", "voltage")
        selected = {key: values.get(key) for key in keys if values.get(key) is not None}
        print(f"{label}: " + (json.dumps(selected, ensure_ascii=False) if selected else "无有效值"))
        return
    if label.startswith("W08"):
        if isinstance(payload, dict):
            channels = [payload.get(f"ioStatus_{index}") for index in range(4)]
            print(f"{label}: 通信={payload.get('ioStatus')}，通道1-4={channels}")
        else:
            print(f"{label}: {payload}")
        return
    if label.startswith("C03"):
        values = payload.get("currentData", []) if isinstance(payload, dict) else []
        if not isinstance(values, list):
            print(f"{label}: {values}")
            return
        groups: dict[str, list[str]] = {}
        for point in values:
            if not isinstance(point, dict):
                continue
            metric = str(point.get("metric", "unknown"))
            scope = point.get("scopeNo", "?")
            value = point.get("value")
            if value is None:
                value = point.get("protocolValue")
            if value is None:
                value = point.get("legacyValue")
            if value is None:
                value = point.get("raw")
            groups.setdefault(metric, []).append(f"{scope}={value}")
        print(f"{label}: {len(values)} 个点")
        for metric, points in groups.items():
            print(f"  {metric}: " + ", ".join(points))
        return
    if isinstance(payload, list):
        print(f"{label}: {len(payload)} 条")
    elif isinstance(payload, dict):
        if "Data" in payload and isinstance(payload["Data"], list):
            print(f"{label}: {len(payload['Data'])}/{payload.get('totalCount', '?')} 条")
        else:
            print(f"{label}: {json.dumps(payload, ensure_ascii=False, default=str)}")
    else:
        print(f"{label}: {payload}")


def first_device(payload: Any, requested: str | None) -> str | None:
    if requested:
        return requested
    if isinstance(payload, dict) and payload.get("Data"):
        return str(payload["Data"][0].get("id"))
    return None


def smoke_scenario(client: PartnerClient, device_id: str | None, as_json: bool, strict: bool) -> str | None:
    try:
        inventory = client.get("/device/deviceinfo/list", page=1, pageSize=100)
        print_result("W02 设备清单", inventory, as_json)
        device_id = first_device(inventory, device_id)
        if not device_id:
            print("W02 没有可用的极早期设备，跳过烟雾查询。")
            return None
        operations = [
            ("W03 设备摘要", lambda: client.get("/api/getIndexDeviceSummaryList")),
            ("W04 最近一次采集值", lambda: client.get("/index/getDeviceLastData", deviceId=device_id)),
            ("W05 烟雾历史", lambda: client.get("/index/getDeviceHistoryDataByIdList", deviceId=device_id, paramName="smokeline", beginDate=BEGIN, endDate=END)),
            ("W06 未确认告警", lambda: client.get("/index/getDeviceAlarmList")),
            ("W07 告警历史", lambda: client.get("/index/getAlramHistoryList", id=device_id, beginDate=BEGIN, endDate=END, page=1, pageSize=20)),
            ("W08 干接点状态", lambda: client.get("/index/getIOLastStatusData")),
        ]
        for label, call in operations:
            print_result(label, call(), as_json)
        return device_id
    except PartnerError as error:
        if strict:
            raise
        print(f"[跳过烟雾模块] {error}", file=sys.stderr)
        return device_id


def current_scenario(client: PartnerClient, device_id: str | None, loop_no: int | None, as_json: bool, strict: bool) -> str | None:
    try:
        inventory = client.get("/current/device/list", page=1, pageSize=100)
        print_result("C01 剩余电流设备清单", inventory, as_json)
        device_id = first_device(inventory, device_id)
        if not device_id:
            print("C01 没有可用的剩余电流设备，跳过剩余电流查询。")
            return None
        summary = client.get("/current/getIndexDeviceSummaryList")
        print_result("C02 设备摘要", summary, as_json)
        latest_params: dict[str, Any] = {"deviceId": device_id}
        if loop_no is not None:
            latest_params["loopNo"] = loop_no
        print_result("C03 最近一次采集值", client.get("/current/getDeviceLastData", **latest_params), as_json)
        loop_no = loop_no or 1
        history = client.get(
            "/current/getDeviceHistoryDataByIdList",
            deviceId=device_id,
            loopNo=loop_no,
            paramName="totalLeakage",
            beginDate=BEGIN,
            endDate=END,
        )
        print_result("C04 回路历史", history, as_json)
        print_result("C05 未确认告警", client.get("/current/getDeviceAlarmList"), as_json)
        print_result("C06 告警历史", client.get("/current/getAlarmHistoryList", id=device_id, beginDate=BEGIN, endDate=END, page=1, pageSize=20), as_json)
        return device_id
    except PartnerError as error:
        if strict:
            raise
        print(f"[跳过剩余电流模块] {error}", file=sys.stderr)
        return device_id


def watch_scenario(client: PartnerClient, rounds: int, interval: float, as_json: bool, strict: bool) -> None:
    smoke_inventory = None
    try:
        smoke_inventory = client.get("/device/deviceinfo/list", page=1, pageSize=100)
    except PartnerError as error:
        if strict:
            raise
        print(f"[提示] 烟雾模块不可用: {error}", file=sys.stderr)
    current_inventory = None
    try:
        current_inventory = client.get("/current/device/list", page=1, pageSize=100)
    except PartnerError as error:
        if strict:
            raise
        print(f"[提示] 当前模块不可用: {error}", file=sys.stderr)
    smoke_id = first_device(smoke_inventory, None)
    current_id = first_device(current_inventory, None)
    if not smoke_id and not current_id:
        raise PartnerError(200, "watch", "没有可轮询的设备")
    count = 0
    while rounds <= 0 or count < rounds:
        count += 1
        snapshot: dict[str, Any] = {"round": count, "time": datetime.now(UTC8).strftime("%Y-%m-%d %H:%M:%S")}
        if smoke_id:
            try:
                snapshot["smokeSummary"] = client.get("/api/getIndexDeviceSummaryList")
                snapshot["smokeLatest"] = client.get("/index/getDeviceLastData", deviceId=smoke_id)
            except PartnerError as error:
                if strict:
                    raise
                snapshot["smokeError"] = str(error)
        if current_id:
            try:
                snapshot["currentSummary"] = client.get("/current/getIndexDeviceSummaryList")
                snapshot["currentLatest"] = client.get("/current/getDeviceLastData", deviceId=current_id)
            except PartnerError as error:
                if strict:
                    raise
                snapshot["currentError"] = str(error)
        print(json.dumps(snapshot, ensure_ascii=False, default=str) if as_json else format_watch(snapshot))
        if rounds <= 0 or count < rounds:
            time.sleep(interval)


def format_watch(snapshot: dict[str, Any]) -> str:
    smoke = snapshot.get("smokeSummary", [])
    current = snapshot.get("currentSummary", [])
    smoke_state = ", ".join(f"{row.get('id')} 通信={row.get('comStatus')} 烟雾={row.get('smokeline')} 告警={row.get('alarmType')}" for row in smoke if isinstance(row, dict))
    current_state = ", ".join(f"{row.get('id')} 通信={row.get('comStatus')}" for row in current if isinstance(row, dict))
    return f"[{snapshot['time']}] {smoke_state or '无烟雾设备'} | {current_state or '无剩余电流设备'}"


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="模拟 Firestation V1.1 第三方平台客户端")
    parser.add_argument("--base-url", default=os.environ.get("FIRE_PARTNER_URL", default_base_url()), help="站端地址")
    parser.add_argument("--username", default=os.environ.get("FIRE_PARTNER_USER", "admin"), help="登录用户名")
    parser.add_argument("--password", help="登录口令，省略时使用 FIRE_ADMIN_PASSWORD 或交互输入")
    parser.add_argument("--clipboard", action="store_true", help="从 Windows 剪贴板读取口令，避免在隐藏输入框中粘贴")
    parser.add_argument("--scenario", choices=("all", "smoke", "current", "watch"), default="all", help="要执行的模拟场景")
    parser.add_argument("--device-id", help="指定设备 ID，省略时使用清单第一台设备")
    parser.add_argument("--loop-no", type=int, help="剩余电流回路号，默认 1")
    parser.add_argument("--rounds", type=int, default=1, help="watch 轮询次数，0 表示持续运行")
    parser.add_argument("--interval", type=float, default=2.0, help="watch 轮询间隔，单位秒")
    parser.add_argument("--timeout", type=float, default=15.0, help="单次 HTTP 超时")
    parser.add_argument("--strict", action="store_true", help="模块不可用或请求失败时返回非零退出码")
    parser.add_argument("--json", action="store_true", help="按 JSON 输出每个结果")
    return parser.parse_args()


def main() -> int:
    args = parse_args()
    if args.password and args.clipboard:
        raise SystemExit("--password 和 --clipboard 只能二选一")
    password = args.password or (read_clipboard() if args.clipboard else os.environ.get("FIRE_ADMIN_PASSWORD") or getpass.getpass("第三方平台口令: "))
    client = PartnerClient(args.base_url, args.username, password, args.timeout)
    try:
        token = client.login()
        print(f"登录成功，token 长度 {len(token)}，不会输出 token 内容。")
        if args.scenario == "smoke":
            smoke_scenario(client, args.device_id, args.json, args.strict)
        elif args.scenario == "current":
            current_scenario(client, args.device_id, args.loop_no, args.json, args.strict)
        elif args.scenario == "watch":
            watch_scenario(client, args.rounds, args.interval, args.json, args.strict)
        else:
            smoke_scenario(client, args.device_id, args.json, args.strict)
            # 两个模块通常使用不同设备编号。未明确指定模块时，当前模块从自己的清单选设备。
            current_scenario(client, None, args.loop_no, args.json, args.strict)
        return 0
    except (PartnerError, ValueError, KeyboardInterrupt) as error:
        if isinstance(error, KeyboardInterrupt):
            print("已停止。")
            return 130
        print(f"客户端失败: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())



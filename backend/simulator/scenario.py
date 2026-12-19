"""独立网关的报文与场景。不读站端代码、数据库、HTTP 或在途请求号。时间单位为 ms。"""
from collections import Counter
from dataclasses import dataclass
import heapq
import struct
import time


P, T, G, E = 1400, 500, 300, 2200
LINES = {"L1": "firetopic/sim-a/", "L2": "firetopic/sim-b/"}
# 分册 03 的手工样本同时约束从站、功能、起点、数量及校验字。
REQUESTS = {
    "S01": "010400010001600a", "S14": "0104000e0004900a",
    "C72": "02030048004105df", "C00": "020300000006c5fb",
}
# 原始字、旧 short 路径、协议对照。只用于离线核对，不能据此推定现场倍率。
WAVE = [(0, "0.000", "0.00"), (1000, "1.000", "10.00"), (32767, "32.767", "327.67"),
        (32768, "-32.768", "327.68"), (65535, "-0.001", "655.35")]
FAULTS = ("slave", "function", "short", "exception", "crc", "duplicate")


def seal(body):
    """寄存器使用网络序，Modbus 校验字最后单独按低字节在前拼接。"""
    crc = 65535
    for octet in body:
        crc ^= octet
        for _ in range(8):
            crc = (crc >> 1) ^ (0xA001 if crc & 1 else 0)
    return body + crc.to_bytes(2, "little")


class RequestInspector:
    @staticmethod
    def inspect(topic, frame):
        bus = next((k for k, v in LINES.items() if topic == v + "down"), None)
        if not bus:
            raise ValueError("UNKNOWN_TOPIC")
        if len(frame) != 8:
            raise ValueError("REQUEST_LENGTH")
        if seal(frame[:-2]) != frame:
            raise ValueError("REQUEST_CRC")
        slave, function, start, count = struct.unpack(">BBHH", frame[:-2])
        if function not in (3, 4):
            raise ValueError("NOT_READ")
        if slave not in ((1, 2) if bus == "L1" else (1,)):
            raise ValueError("UNKNOWN_DEVICE")
        for block, sample in REQUESTS.items():
            if (slave, function, start, count) == struct.unpack(">BBHH", bytes.fromhex(sample)[:6]):
                return bus, slave, block
        raise ValueError("UNKNOWN_RANGE")


class FrameFactory:
    @staticmethod
    def response(bus, block, action="normal"):
        if block == "S01":
            words = [777 if bus == "L2" else 123 if action == "nonzero" else 0]
        elif block == "S14":
            words = [0 if action == "positive" else 1, 325, 0, 2400]
        elif block == "C72":
            words = list(range(72, 137))
            if isinstance(action, int):
                words[93 - 72] = action
        elif block == "C00":
            words = [0, 0, 0, 0, 1, 2]
        else:
            raise ValueError(block)
        slave, function = (1, 4) if block.startswith("S") else (2, 3)
        # 语义故障在计算 CRC 之前改动。截断和坏 CRC 则从完全正常的帧开始，
        # 否则无法分清是功能码、结构还是校验引起拒收。
        if action == "exception":
            return seal(bytes([slave, function | 128, 2]))
        body = bytes([9 if action == "slave" else slave, 4 if action == "function" else function,
                      len(words) * 2]) + struct.pack(f">{len(words)}H", *words)
        frame = seal(body)
        if action == "short":
            return frame[:-3]
        if action == "crc":
            return frame[:-1] + bytes([frame[-1] ^ 1])
        if action == "ascii":
            return frame.hex().encode("ascii")
        if action == "no_crc":
            return body
        return frame


@dataclass(frozen=True)
class Step:
    bus: str
    block: str
    occurrence: int
    action: str | int
    delay: int = 0


# 每次只改变指定区块的一个条件。奇数次 C00 给有效基准，偶数次才注入故障。
# M04 关闭残留上界承诺，S01 和 C72 分别在窗口内外返回，不能再发同形请求。
SCENARIOS = {
    "M01": [Step("L1", "S14", 2, "positive")],
    "M02": [Step("L1", "C72", n, raw) for n, (raw, _, _) in enumerate(WAVE, 1)],
    "M03": [Step("L1", "C00", 2*n, fault) for n, fault in enumerate(FAULTS, 1)],
    "M04": [Step("L1", "S01", 1, "late", T + G//2), Step("L1", "C72", 1, "late", T + 2*G)],
    "M05": [Step("L1", "S01", n, "drop") for n in (1, 2)],
    "M06": [Step("L1", "S01", 1, "drop"), Step("L1", "S01", 2, "nonzero"),
            Step("L1", "S01", 3, "zero", T//2)],
    "M07": [Step("L1", "C00", 2*n, fault) for n, fault in enumerate(("ascii", "no_crc", "unknown"), 1)],
    "M08": [],
}


class ScenarioRunner:
    """单线程事件循环。仅把原始帧交给网络端，序号与出现次数只用于离线时间线。"""
    def __init__(self, case, clock=lambda: time.monotonic_ns() // 1_000_000):
        self.clock = clock
        self.reset(case)

    def reset(self, case):
        self.steps = {(s.bus, s.block, s.occurrence): s for s in SCENARIOS[case]}
        self.pending = []
        self.counts = Counter()
        self.serial = 0

    def receive(self, topic, frame):
        bus, slave, block = RequestInspector.inspect(topic, frame)
        key = (bus, slave, block)
        self.counts[key] += 1
        n = self.counts[key]
        step = self.steps.get((bus, block, n), Step(bus, block, n, "normal"))
        self.serial += 1
        meta = dict(seq=self.serial, bus=bus, slave=slave, block=block, occurrence=n, action=step.action,
                    delay_ms=step.delay)
        if step.action != "drop":
            up = "firetopic/sim-x/up" if step.action == "unknown" else LINES[bus] + "up"
            payload = FrameFactory.response(bus, block, step.action)
            due = self.clock() + step.delay
            for copy in range(2 if step.action == "duplicate" else 1):
                heapq.heappush(self.pending, (due, self.serial, copy, up, payload, meta))
        return meta

    def due(self):
        while self.pending and self.pending[0][0] <= self.clock():
            _, _, copy, topic, payload, meta = heapq.heappop(self.pending)
            yield topic, payload, dict(meta, copy=copy)

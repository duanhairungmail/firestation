"""持续状态的台架模拟。只解析传入的 RTU 字节，不打开串口，也不连接设备。"""
from dataclasses import dataclass, field
from current_replay import GROUPS, aggregate_flags
import heapq
import struct
import time
from datetime import datetime, timezone, timedelta

from scenario import LINES, seal
from peripherals import Peripherals, IO, METER

LEVELS = ("正常", "示警", "预警", "巡警", "火警1", "火警2")
PROFILES = ("V1.5", "申弘", "南瑞怡和")
MODES = {"ok": "正常回执", "reject": "设备拒绝", "timeout": "未执行·无回执",
         "lost": "已执行·丢回执", "late": "延迟回执", "duplicate": "重复回执",
         "wrong": "错址回执", "crc": "回执校验错"}
DEVICES = {"S-A": ("L1", 1), "C-A": ("L1", 2), "S-B": ("L2", 1)}
ROUTES = {v: k for k, v in DEVICES.items()}


def request(slave, function, address, value):
    """构造一个读请求或单字写。多字参数写用 write_words。"""
    if function == 16:
        return write_words(slave, address, (value,))
    return seal(struct.pack(">BBHH", slave, function, address, value))


def write_words(slave, address, words):
    count = len(words)
    if not 1 <= count <= 123:
        raise ValueError("WRITE_LENGTH")
    return seal(struct.pack(f">BBHHB{count}H", slave, 16, address, count, count * 2, *words))


def smoke_defaults():
    # 参数与模拟故障输入相互独立。时钟为可核对的台架寄存器快照，写入不会改动计算机时间。
    now = datetime.now(timezone(timedelta(hours=8)))
    clock = [20, now.year % 100, now.month, now.day, now.hour, now.minute, now.second]
    levels = [200, 5, 150, 5, 100, 5, 50, 5, 25, 5]
    return clock + levels * 2 + [8, 0, 18, 0, 1, 7, 2, 1, 1, 80, 0, 2]


@dataclass
class Smoke:
    profile: str
    level: int = 0
    faults: int = 0
    muted: bool = False
    test: int = 0
    online: bool = True
    resets: int = 0
    registers: list = field(default_factory=smoke_defaults)
    switches: list = field(default_factory=lambda: [1, 1, 1, 1, 1, 1, 0, 1, 0])

    @property
    def status(self):
        # 测试寄存器 1 到 5 的顺序与告警枚举相反。停止测试后保留原来的异常。
        level = max(self.level, 6 - self.test if 1 <= self.test <= 5 else 0)
        faults = self.faults | (4 if self.test == 6 else 0)
        return level, faults

    def read(self, fc, start, count):
        level, faults = self.status
        # 浓度仅供观察已有 S01 轮询的变化，判警依据独立的级别字。
        sample = (0, 80, 160, 240, 320, 400)[level]
        if self.profile == "申弘":
            if fc != 3:
                return None
            data = [level, faults, int(bool(faults)), 1, sample or 1]
            data += list(range(100, 90, -1)) + [1]
            data += list(struct.unpack(">6H", b"\x00SIM00000001"))
            return span(data, start - 16, count)
        if fc == 4:
            data = [sample, faults, level, int(bool(faults))]
            if self.profile == "V1.5":
                data += [100, 95, 90, 85, 80, 0, 0, 0, 0, 1, 325, 0, 2400]
            return span(data, start - 1, count)
        if self.profile == "V1.5" and fc == 3:
            self.registers[37] = self.test
            return span(self.registers, start - 1, count)
        if self.profile == "南瑞怡和" and fc == 3:
            if start in range(8, 28, 2) and count == 1:
                return [100 - (start - 8) // 2]
            if (start, count) == (32, 1):
                return [1]
        return None

    def parameter(self, fc, address, value, apply):
        if fc == 5:
            if address not in (1, 2, 3, 4, 5, 6, 9):
                return 2
            if value not in (0, 0xff00):
                return 3
            if apply:
                self.switches[address - 1] = int(bool(value))
            return 0
        if fc == 6:
            bounds = {34: (1, 3), 35: (0, 1), 36: (0, 1), 37: (20, 100), 39: (1, 4)}
            if address not in bounds:
                return 2
            low, high = bounds[address]
            if not low <= value <= high:
                return 3
            if apply:
                self.registers[address - 1] = value
            return 0
        if fc != 16 or (address, len(value)) not in ((1, 7), (8, 10), (18, 10), (28, 4)):
            return 2
        if address == 1:
            if value[0] != 20 or value[1] > 99:
                return 3
            try:
                datetime(2000 + value[1], *value[2:])
            except ValueError:
                return 3
        elif address == 28:
            if any(v > (59 if i % 2 else 23) for i, v in enumerate(value)):
                return 3
        elif any((v > 60 if i % 2 else not 1 <= v <= 255) for i, v in enumerate(value)):
            return 3
        if apply:
            self.registers[address - 1:address - 1 + len(value)] = value
        return 0

    def control(self, fc, address, value, apply):
        if self.profile == "申弘":
            return 1
        if (fc, address) == (5, 7):
            if value != 0xff00:
                return 3
            if apply:
                self.resets += 1
                self.muted = False
                self.test = 0
        elif self.profile == "V1.5" and (fc, address) == (5, 8):
            if value not in (0, 0xff00):
                return 3
            if apply:
                self.muted = value == 0  # 仅采用表28的极性模拟
        elif self.profile == "V1.5" and (fc, address) == (6, 38):
            if value > 6:
                return 3
            if apply:
                self.test = value
        else:
            return 2
        return 0


def span(data, offset, count):
    if 0 <= offset and offset + count <= len(data):
        return data[offset:offset + count]
    return None


@dataclass
class Current:
    # 简易模式沿用原台架的故障和六回路越限输入。回放模式独立保存 A/B 原字。
    faults: int = 0
    loops: int = 0
    online: bool = True
    resets: int = 0
    replay: bool = False
    alarm_a: int = 0
    alarm_b: int = 0
    settings: dict = field(default_factory=dict)
    # 简易模式单独保存参数。不要把回放模式中的同址数据带入联调站。
    parameters: dict = field(default_factory=dict)
    waves: dict = field(default_factory=dict)

    @property
    def status(self):
        return (self.alarm_a, self.alarm_b) if self.replay else (self.faults, self.loops)

    def set_wave(self, address, raw):
        if not self.replay or type(address) is not int or not 93 <= address <= 122:
            raise ValueError("请选择 93–122 的基波或谐波地址")
        if type(raw) is not int or not 0 <= raw <= 65535:
            raise ValueError("原字须为 0–65535 的整数")
        self.waves[address] = raw

    def read(self, fc, start, count):
        if fc != 3:
            return None
        if start < 6:
            return span([0, 0, 0, 0, *self.status], start, count)
        if self.replay:
            if start < 72 or start + count > 178:
                return None
            # 不删除 123/124 的占位。状态输入与测量原字独立，避免把关联字段当动作依据。
            return [self.settings.get(i, self.waves.get(i, i)) for i in range(start, start + count)]
        if 128 <= start and start + count <= 178:
            return [self.parameters.get(i, i) for i in range(start, start + count)]
        data = [self.parameters.get(i, i) for i in range(72, 137)]
        for i in range(6):
            if self.loops & (1 << i):
                data[75 - 72 + i] = 800 + i
        return span(data, start - 72, count)

    def parameter(self, fc, address, words, apply):
        if fc != 16 or (address, address + len(words) - 1) not in GROUPS:
            return 2
        if address == 176 and words[1] > 1000:
            return 3
        if apply:
            self.parameters.update(enumerate(words, address))
        return 0

    def control(self, fc, address, value, apply):
        if fc != 16:
            return 2
        words = value if isinstance(value, tuple) else (value,)
        if self.replay and any(lo <= address and address + len(words) - 1 <= hi for lo, hi in GROUPS):
            if apply:
                self.settings.update(enumerate(words, address))
            return 0
        if address != 11 or len(words) != 1:
            return 2
        # 旧页面的 reset 字符串不能证明实际写值。两种模式均沿用原台架约定。
        if words[0] != 1:
            return 3
        # 只记录模拟动作。故障、越限仍由各自的恢复输入解除。
        if apply:
            self.resets += 1
        return 0

    def aggregate(self):
        """辅控 V1.4 汇总样本，与设备本机 03 状态字分开。"""
        if self.replay:
            flags = aggregate_flags(*self.status)
        else:
            flags = (0x40 if self.loops else 0) | (0x80 if self.faults else 0)
        return seal(bytes([1, 1, 1, flags]))


class DeviceRunner:
    """单线程调度。局部操作和 MQTT 使用同一状态，回执按来源分流。"""
    def __init__(self, profile_a="V1.5", profile_b="V1.5", clock=None, *, current_replay=False):
        if profile_a not in PROFILES or profile_b not in PROFILES:
            raise ValueError("PROFILE")
        self.clock = clock or (lambda: time.monotonic_ns() // 1_000_000)
        self.devices = {"S-A": Smoke(profile_a), "S-B": Smoke(profile_b), "C-A": Current(replay=current_replay)}
        self.peripherals = Peripherals()
        self.next_mode = {}
        self.local_mode = {}
        self.pending = []
        self.local_pending = []
        self.serial = 0

    def inject(self, name, *, level=None, faults=None, loops=None, online=None, mode=None, local=False,
               alarm_a=None, alarm_b=None):
        device = self.devices[name]
        changes = {}
        if isinstance(device, Current):
            inactive = (loops, faults) if device.replay else (alarm_a, alarm_b)
            if any(value is not None for value in inactive):
                raise ValueError("CURRENT_PROFILE")
        for key, value, limit in (("level", level, 5), ("faults", faults, 65535), ("loops", loops, 63),
                                  ("alarm_a", alarm_a, 65535), ("alarm_b", alarm_b, 65535)):
            if value is not None:
                if not hasattr(device, key) or type(value) is not int or not 0 <= value <= limit:
                    raise ValueError(key)
                changes[key] = value
        if online is not None:
            if type(online) is not bool:
                raise ValueError("online")
            changes["online"] = online
        if mode is not None:
            if mode not in MODES:
                raise ValueError("mode")
            modes = self.local_mode if local else self.next_mode
            modes[name] = mode
        for key, value in changes.items():
            setattr(device, key, value)

    def receive(self, topic, frame, *, local=False):
        if topic in (METER, IO) and not local:
            kind, reply = self.peripherals.reply(topic, frame)
            self.serial += 1
            meta = dict(seq=self.serial, device=kind, function=frame[1], slave=frame[0],
                        action="read" if reply else "offline", applied=False)
            if reply:
                heapq.heappush(self.pending, (self.clock(), self.serial, 0, topic[:-4]+"up", reply, meta))
            return meta
        # 独立联调主题携带 FS1 和 16 字节请求号。严禁把此通道转接到串口。
        tagged = topic.endswith("/ops/down") and not local
        header = b""
        if tagged:
            if not frame.startswith(b"FS1") or len(frame) < 27:
                raise ValueError("OPS_HEADER")
            header, frame = frame[:19], frame[19:]
            topic = topic.removesuffix("ops/down") + "down"
        bus = next((k for k, v in LINES.items() if topic == v + "down"), None)
        if not bus:
            raise ValueError("UNKNOWN_TOPIC")
        if len(frame) < 8 or (frame[1] != 16 and len(frame) != 8):
            raise ValueError("REQUEST_LENGTH")
        if seal(frame[:-2]) != frame:
            raise ValueError("REQUEST_CRC")
        slave, fc, start, arg = struct.unpack(">BBHH", frame[:6])
        name = ROUTES.get((bus, slave))
        if not name:
            raise ValueError("UNKNOWN_DEVICE")
        if fc == 16:
            if not 1 <= arg <= 123 or frame[6] != 2 * arg or len(frame) != 9 + 2 * arg:
                raise ValueError("WRITE_LENGTH")
            if arg != 1 and not tagged and not (name == "C-A" and self.devices[name].replay):
                raise ValueError("WRITE_LENGTH")
            arg = struct.unpack(f">{arg}H", frame[7:-2])
        self.serial += 1
        dev = self.devices[name]
        # 回放 A/B 的位义与简易模式不同。返回专用标记，不把它当作一次正常采样或写入。
        if tagged and ((isinstance(dev, Smoke) and dev.profile != "V1.5")
                       or (isinstance(dev, Current) and dev.replay)):
            meta = dict(seq=self.serial, device=name, action="profile_mismatch")
            heapq.heappush(self.pending, (self.clock(), self.serial, 0, LINES[bus] + "ops/up",
                                         header + b"PROFILE", meta))
            return meta
        meta = dict(seq=self.serial, bus=bus, slave=slave, device=name, function=fc,
                    address=start, applied=False, action="read", delay_ms=0)
        if not dev.online:
            return dict(meta, action="offline")
        error = 0
        if fc in (3, 4):
            words = dev.read(fc, start, arg) if 1 <= arg <= 125 else None
            if words is None:
                error = 2 if 1 <= arg <= 125 else 3
            else:
                response = seal(bytes([slave, fc, arg * 2]) + struct.pack(f">{arg}H", *words))
        elif fc == 1 and isinstance(dev, Smoke) and dev.profile == "V1.5" and (start, arg) == (8, 1):
            response = seal(bytes([slave, fc, 1, int(not dev.muted)]))
        elif tagged and isinstance(dev, Smoke) and (fc, start, arg) == (1, 1, 9):
            dev.switches[7] = int(not dev.muted)
            bits = sum(v << i for i, v in enumerate(dev.switches))
            response = seal(bytes([slave, fc, 2, bits & 255, bits >> 8]))
        elif fc in (5, 6, 16):
            # 新增的参数设置只接受 FS1 模拟通道，原始主题和本地回放沿用原控制范围。
            setting = tagged and (fc, start) not in ((5, 7), (5, 8), (6, 38), (16, 11))
            execute = dev.parameter if setting else dev.control
            error = execute(fc, start, arg, False)
            if not error:
                modes = self.local_mode if local else self.next_mode
                mode = modes.pop(name, "ok")
                meta["action"] = mode
                if mode == "timeout":
                    return meta
                if mode == "reject":
                    error = 4
                else:
                    execute(fc, start, arg, True)
                    meta["applied"] = True
                    if mode == "lost":
                        return meta
                    response = seal(frame[:6]) if fc == 16 else frame
                    if mode == "late":
                        meta["delay_ms"] = 1500
                    elif mode == "wrong":
                        response = seal(b"\x09" + response[1:-2])
                    elif mode == "crc":
                        response = response[:-1] + bytes([response[-1] ^ 1])
        else:
            error = 1
        if error:
            meta.update(action="exception", exception=error)
            response = seal(bytes([slave, fc | 128, error]))
        # 面板自身的读写只在内存中收发，永远不向 MQTT 发布面板请求或回执。
        queue = self.local_pending if local else self.pending
        up = "local" if local else LINES[bus] + ("ops/up" if tagged else "up")
        response = header + response
        due = self.clock() + meta["delay_ms"]
        for index in range(2 if meta["action"] == "duplicate" else 1):
            heapq.heappush(queue, (due + index * 150, self.serial, index, up, response, meta))
        return meta

    def due(self, *, local=False):
        queue = self.local_pending if local else self.pending
        while queue and queue[0][0] <= self.clock():
            _, _, index, topic, frame, meta = heapq.heappop(queue)
            yield topic, frame, dict(meta, copy=index)

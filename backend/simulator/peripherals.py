"""固定接线的模拟专线。只允许三种完整读帧，面板只能改变下一次读取的样本。"""
import struct
from scenario import seal

METER = "firetopic/sim_meter/down"
IO = "firetopic/sim_io/down"
READS = {(METER, 1, 3, 0, 17): "dc", (METER, 2, 3, 0, 14): "ac", (IO, 1, 1, 0, 4): "io"}


class Peripherals:
    def __init__(self):
        self.states = dict(ac="normal", dc="normal", io="normal")
        self.mask = 4

    def reply(self, topic, frame):
        if len(frame) != 8 or seal(frame[:6]) != frame:
            raise ValueError("PERIPHERAL_FRAME")
        slave, fc, address, count = struct.unpack(">BBHH", frame[:6])
        kind = READS.get((topic, slave, fc, address, count))
        if not kind:
            raise ValueError("UNKNOWN_PERIPHERAL_READ")
        mode = self.states[kind]
        if mode == "offline":
            return kind, None
        if kind == "io":
            data = bytes([self.mask])
        else:
            low = mode == "low"
            if kind == "ac":
                words = [1, 0, 0, 32768, 0, 320, 1865 if low else 2283, 0, 1650, 0, 3616, 960, 5001, 0]
            else:
                words = [195 if low else 247, 0, 1850, 0, 457, 0, 2789, 0, 160, 0, 809, 0, 920, 0, 900, 1, 2]
            data = struct.pack(f">{count}H", *words)
        return kind, seal(bytes([slave, fc, len(data)]) + data)

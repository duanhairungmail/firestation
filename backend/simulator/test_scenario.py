"""固定预期取自分册 03、06。独立比对模拟器本身，不从站端输出拷贝预期。"""
from decimal import Decimal
import unittest

from scenario import (FrameFactory, G, LINES, REQUESTS, RequestInspector, ScenarioRunner,
                      T, WAVE, seal)


class ContractTest(unittest.TestCase):
    def test_fixed_samples(self):
        for block, action, fixed in (
            ("S01", "normal", "0104020000b930"),
            ("S14", "normal", "0104080001014500000960feab"),
            ("S14", "positive", "0104080000014500000960ee6b"),
            ("C00", "normal", "02030c0000000000000000000100020070"),
            ("C00", "exception", "02830230f1"),
        ):
            self.assertEqual(FrameFactory.response("L1", block, action).hex(), fixed)
        frame = FrameFactory.response("L1", "C72")
        self.assertEqual(len(frame), 135)
        self.assertEqual(frame.hex(), "020382" + "".join(f"{n:04x}" for n in range(72, 137)) + "694c")
        self.assertEqual(int.from_bytes(FrameFactory.response("L2", "S01")[3:5], "big"), 777)

    def test_downlinks(self):
        for block, sample in REQUESTS.items():
            self.assertEqual(RequestInspector.inspect(LINES["L1"]+"down", bytes.fromhex(sample)),
                             ("L1", 1 if block.startswith("S") else 2, block))

    def test_fail_closed(self):
        runner = ScenarioRunner("M01")
        for line, body, why in (
            ("L1", "010600010001", "NOT_READ"), ("L1", "030400010001", "UNKNOWN_DEVICE"),
            ("L2", "020300480041", "UNKNOWN_DEVICE"), ("L1", "010400000001", "UNKNOWN_RANGE"),
            ("L1", "010400010002", "UNKNOWN_RANGE"), ("L1", "01040001", "REQUEST_LENGTH"),
        ):
            with self.assertRaisesRegex(ValueError, why):
                runner.receive(LINES[line]+"down", seal(bytes.fromhex(body)))
        with self.assertRaisesRegex(ValueError, "UNKNOWN_TOPIC"):
            runner.receive(LINES["L1"]+"up", bytes.fromhex(REQUESTS["S01"]))
        with self.assertRaisesRegex(ValueError, "REQUEST_CRC"):
            runner.receive(LINES["L1"]+"down", bytes.fromhex("010400010001600b"))
        self.assertFalse(runner.counts or runner.pending)

    def test_single_fault(self):
        normal = FrameFactory.response("L1", "C00")
        for action in ("slave", "function"):
            frame = FrameFactory.response("L1", "C00", action)
            self.assertEqual(frame, seal(frame[:-2]))
            self.assertEqual(sum(a != b for a, b in zip(normal[:-2], frame[:-2])), 1)
        damaged = FrameFactory.response("L1", "C00", "crc")
        self.assertEqual(normal[:-1], damaged[:-1])
        self.assertNotEqual(normal[-1], damaged[-1])

    def test_virtual_clock_and_reset(self):
        now = 100
        runner = ScenarioRunner("M04", lambda: now)
        runner.receive(LINES["L1"]+"down", bytes.fromhex(REQUESTS["S01"]))
        now += T + G//2 - 1
        self.assertEqual(list(runner.due()), [])
        now += 1
        self.assertEqual(len(list(runner.due())), 1)
        runner.receive(LINES["L1"]+"down", bytes.fromhex(REQUESTS["C72"]))
        runner.reset("M08")
        now += 10000
        self.assertEqual(list(runner.due()), [])
        meta = runner.receive(LINES["L1"]+"down", bytes.fromhex(REQUESTS["C72"]))
        self.assertEqual((meta["occurrence"], meta["seq"]), (1, 1))

    def test_wave(self):
        runner = ScenarioRunner("M02")
        for raw, legacy, protocol in WAVE:
            runner.receive(LINES["L1"]+"down", bytes.fromhex(REQUESTS["C72"]))
            _, frame, _ = next(runner.due())
            word = frame[45:47]  # 3 + (93 - 72) * 2
            self.assertEqual(int.from_bytes(word, "big"), raw)
            self.assertEqual(Decimal(int.from_bytes(word, "big", signed=True))/1000, Decimal(legacy))
            self.assertEqual(Decimal(raw)/100, Decimal(protocol))


if __name__ == "__main__":
    unittest.main(verbosity=2)

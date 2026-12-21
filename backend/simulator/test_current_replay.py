"""独立黄金样本来自 JAR 的条件分支、旧页面转换和辅控抓帧。"""
import struct
import unittest

from current_replay import candidates, setting_word, wave_values
from devices import DeviceRunner, request, write_words
from scenario import LINES, seal


class CurrentReplayTest(unittest.TestCase):
    def setUp(self):
        self.runner = DeviceRunner(clock=lambda: 0, current_replay=True)
        self.dev = self.runner.devices["C-A"]

    def exchange(self, data):
        self.runner.receive(LINES["L1"] + "down", data)
        replies = list(self.runner.due())
        if not replies:
            return None
        self.assertEqual(len(replies), 1)
        frame = replies[0][1]
        self.assertEqual(frame, seal(frame[:-2]))
        return frame[:-2]

    def read(self, address, count=1):
        data = self.exchange(request(2, 3, address, count))
        self.assertEqual(data[:3], bytes([2, 3, count*2]))
        return struct.unpack(f">{count}H", data[3:])

    def test_every_status_bit_and_summary(self):
        suffixes = [[12, 15, 18, 21, 24, 27, 9, 10, 1, 2, 3, 4, 5, 6, 7, 8],
                    [13, 16, 19, 22, 25, 28, None, None, 11, 14, 17, 20, 23, 26, None, None]]
        for word in (0, 1):
            for bit in range(16):
                with self.subTest(word=word, bit=bit):
                    state = [0, 0]
                    state[word] = 1 << bit
                    self.runner.inject("C-A", alarm_a=state[0], alarm_b=state[1])
                    self.assertEqual(self.read(4, 2), tuple(state))
                    found = list(candidates(*state))
                    suffix = suffixes[word][bit]
                    self.assertEqual([x[2] for x in found], [] if suffix is None else [suffix])
                    flags = 64 if bit < 6 else 128 if word == 0 and bit == 7 else 0
                    self.assertEqual(self.dev.aggregate()[3], flags)

    def test_independent_recovery_and_unknown_bits(self):
        self.runner.inject("C-A", alarm_a=0x100, alarm_b=3)
        self.assertEqual(list(candidates(*self.dev.status)), [
            ("A", 8, 1, "ua"), ("B", 0, 13, "io_loop_1"), ("B", 1, 16, "io_loop_2")])
        for a, b, frame in [(0x100, 3, "010101405078"), (0x180, 2, "010101c051d8"),
                            (0x180, 0, "010101805028"), (0x100, 0xc0c0, "010101005188")]:
            self.runner.inject("C-A", alarm_a=a, alarm_b=b)
            self.assertEqual(self.dev.aggregate().hex(), frame)
            self.assertEqual(self.exchange(request(2, 16, 11, 1)), bytes.fromhex("0210000b0001"))
            self.assertEqual(self.read(4, 2), (a, b))
        self.assertEqual(self.dev.resets, 4)
        self.runner.inject("C-A", online=False)
        self.assertIsNone(self.exchange(request(2, 3, 4, 2)))
        self.runner.inject("C-A", online=True)
        self.assertEqual(self.read(4, 2), (0x100, 0xc0c0))

    def test_settings_and_group_boundaries(self):
        for addr, value, word in [(128,"220.5",2205), (136,"230",2300), (176,"-3.2",468),
                                  (177,"65.5",655), (131,"12",12), (145,"65535",65535)]:
            self.assertEqual(setting_word(addr, value), word)
        for invalid in ["-1", "0.01", "9999", "nan", "inf", "abc"]:
            with self.assertRaises(ValueError):
                setting_word(128, invalid)
        for lo, hi in [(128,133), (134,139), (140,151), (152,163), (164,175), (176,177)]:
            words = tuple(range(lo+1000, hi+1001))
            data = write_words(2, lo, words)
            self.assertEqual(self.exchange(data), data[:6])
            self.assertEqual(self.read(lo, len(words)), words)
            self.assertEqual(self.exchange(write_words(2, hi, [1, 2])), bytes([2, 144, 2]))
            self.assertEqual(self.read(hi), (hi+1000,))
        self.assertEqual(self.read(72,65)[56:], tuple(range(1128,1137)))

    def test_invalid_writes_and_dropped_ack(self):
        self.runner.inject("C-A", mode="reject")
        for frame in [seal(bytes.fromhex("021000800002020001")), seal(bytes.fromhex("02100080000000"))]:
            with self.assertRaises(ValueError):
                self.exchange(frame)
        for addr in [4, 10, 93, 127, 178, 225]:
            self.assertEqual(self.exchange(request(2, 16, addr, 22)), bytes([2, 144, 2]))
        self.assertEqual(self.exchange(request(2, 16, 11, 0)), bytes([2, 144, 3]))
        cmd = write_words(2, 176, [468, 655])
        self.assertEqual(self.exchange(cmd), bytes([2, 144, 4]))
        self.assertEqual(self.read(176, 2), (176, 177))
        for mode, expected in [("timeout", (176, 177)), ("lost", (468, 655))]:
            self.runner.inject("C-A", mode=mode)
            self.assertIsNone(self.exchange(cmd))
            self.assertEqual(self.read(176, 2), expected)

    def test_raw_measurements_and_profile_isolation(self):
        for address in range(93, 123):
            self.dev.set_wave(address, 65535)
        self.assertEqual(self.read(72, 65)[21:54], (65535,)*30 + (123, 124, 125))
        self.assertEqual(wave_values(65535), (-0.001, 655.35))
        self.assertEqual(wave_values(1000), (1, 10))
        for addr, raw in [(92,1), (123,1), (94,65536), (94,-1)]:
            with self.assertRaises(ValueError):
                self.dev.set_wave(addr, raw)
        self.runner.inject("C-A", alarm_b=0x4000)
        for bad in [dict(alarm_b=65536), dict(alarm_a=-1), dict(faults=1), dict(loops=1)]:
            with self.assertRaises(ValueError):
                self.runner.inject("C-A", **bad)
        self.dev.replay = False
        self.assertEqual(self.read(4,2), (0, 0))
        self.assertEqual(self.read(94), (94,))
        self.assertEqual(self.exchange(request(2,16,128,1)), bytes([2,144,2]))
        self.dev.replay = True
        self.assertEqual(self.read(4,2), (0, 0x4000))


if __name__ == "__main__":
    unittest.main()

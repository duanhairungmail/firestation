"""持续设备的离线契约和本机链路回归。设 SIM_EMQX=1 启用临时 EMQX。"""
import os
import struct
import time
import unittest

from devices import DeviceRunner, MODES, request, write_words
from scenario import LINES, REQUESTS, seal


class SimulatorTest(unittest.TestCase):
    def setUp(self):
        self.now = 0
        self.runner = DeviceRunner(clock=lambda: self.now)

    def exchange(self, frame, bus="L1"):
        self.runner.receive(LINES[bus] + "down", frame)
        responses = list(self.runner.due())
        if not responses:
            return None
        self.assertEqual(len(responses), 1)
        topic, reply, meta = responses[0]
        self.assertEqual(topic, LINES[bus] + "up")
        self.assertEqual(meta["bus"], bus)
        return reply

    def words(self, *params, bus="L1"):
        data = self.exchange(request(*params), bus)
        self.assertEqual(data, seal(data[:-2]))
        self.assertEqual(data[:3], bytes([params[0], params[1], params[3]*2]))
        return struct.unpack(f">{params[3]}H", data[3:-2])

    def test_original_read_plan(self):
        for key, count in zip(("S01", "S14", "C72", "C00"), (1, 4, 65, 6)):
            frame = self.exchange(bytes.fromhex(REQUESTS[key]))
            self.assertEqual((frame[2], len(frame)), (count*2, 5+count*2))
            self.assertEqual(frame, seal(frame[:-2]))

    def test_alarm_fault_partial_recovery(self):
        for level in range(6):
            for bit in range(16):
                self.runner.inject("S-A", level=level, faults=1 << bit)
                self.assertEqual(self.words(1, 4, 2, 3), (1 << bit, level, 1))
        self.runner.inject("S-A", faults=0x8001)
        self.assertEqual(self.words(1, 4, 2, 3), (0x8001, 5, 1))
        self.runner.inject("S-A", faults=1)
        self.assertEqual(self.words(1, 4, 2, 3), (1, 5, 1))
        self.runner.inject("S-A", faults=0, level=0)
        self.assertEqual(self.words(1, 4, 2, 3), (0, 0, 0))

    def test_isolated_offline(self):
        self.runner.inject("S-B", online=False, level=3, faults=2048)
        self.assertIsNone(self.exchange(request(1, 4, 1, 4), "L2"))
        self.assertIsNone(self.exchange(request(1, 5, 7, 65280), "L2"))
        self.assertEqual(self.runner.devices["S-B"].resets, 0)
        self.assertEqual(self.words(1, 4, 2, 3), (0, 0, 0))
        self.runner.inject("S-B", online=True)
        self.assertEqual(self.words(1, 4, 2, 3, bus="L2"), (2048, 3, 1))

    def test_profiles(self):
        self.runner = DeviceRunner("申弘", "南瑞怡和")
        for name in ["S-A", "S-B"]:
            self.runner.inject(name, level=4, faults=2048)
        self.assertEqual(self.words(1, 3, 16, 22)[:4], (4, 2048, 1, 1))
        reset = request(1, 5, 7, 65280)
        self.assertEqual(self.exchange(reset)[:3], bytes([1, 0x85, 1]))
        self.assertEqual(self.exchange(reset, "L2"), reset)
        self.assertEqual(self.words(1, 4, 2, 3, bus="L2"), (2048, 4, 1))
        self.assertEqual(self.words(1, 3, 16, 1, bus="L2"), (96,))

    def test_current_loop_aggregate(self):
        dev = self.runner.devices["C-A"]
        for loops, faults, fixed in [(0, 0, "010101005188"), (33, 0, "010101405078"),
                                     (33, 1, "010101c051d8"), (0, 1, "010101805028")]:
            self.runner.inject("C-A", loops=loops, faults=faults)
            self.assertEqual(dev.aggregate().hex(), fixed)
        for i in range(6):
            self.runner.inject("C-A", loops=1 << i, faults=0x8000)
            self.assertEqual(self.words(2, 3, 4, 2), (0x8000, 1 << i))
            values = self.words(2, 3, 72, 65)
            self.assertEqual(values[i+3], 800+i)
            self.assertEqual(values[53], 125)
        self.assertEqual(self.exchange(request(2, 16, 11, 1)), seal(bytes.fromhex("0210000b0001")))
        self.assertEqual(self.words(2, 3, 4, 2), (0x8000, 32))

    def test_controls_do_not_clear_external_inputs(self):
        self.runner.inject("S-A", level=2, faults=1)
        for value in (1, 2, 3, 4, 5, 6, 0):
            cmd = request(1, 6, 38, value)
            self.assertEqual(self.exchange(cmd), cmd)
            self.assertEqual(self.words(1, 3, 38, 1), (value,))
        for fc, addr, val in ((6, 38, 6), (5, 8, 0)):
            self.exchange(request(1, fc, addr, val))
        self.assertEqual(self.words(1, 4, 2, 3), (5, 2, 1))
        self.assertEqual(self.exchange(request(1, 1, 8, 1))[3], 0)
        self.exchange(request(1, 5, 7, 65280))
        self.assertEqual(self.exchange(request(1, 1, 8, 1))[3], 1)
        self.assertEqual(self.words(1, 4, 2, 3), (1, 2, 1))

    def test_bad_input_never_applies_or_consumes_mode(self):
        self.runner.inject("C-A", mode="reject")
        for frame in [request(2, 16, 11, 1)[:-1], seal(bytes.fromhex("0210000b0002020001")),
                      request(2, 16, 11, 1)[:-2]+b"xx"]:
            with self.assertRaises(ValueError):
                self.exchange(frame)
        for addr, val, code in [(10, 1, 2), (11, 0, 3)]:
            self.assertEqual(self.exchange(request(2, 16, addr, val))[:3], bytes([2, 144, code]))
        self.assertEqual(self.exchange(request(2, 16, 11, 1))[:3], bytes([2, 144, 4]))
        self.assertEqual(self.runner.devices["C-A"].resets, 0)
        for args in (dict(level=6), dict(faults=-1), dict(loops=64), dict(mode="bad")):
            with self.assertRaises(ValueError):
                self.runner.inject("C-A", **args)

    def test_receipt_modes_and_readback(self):
        cmd = request(1, 5, 7, 65280)
        for mode in MODES:
            with self.subTest(mode=mode):
                self.runner.inject("S-A", mode=mode)
                old = self.runner.devices["S-A"].resets
                self.words(1, 4, 1, 4)
                result = self.exchange(cmd)
                self.assertEqual(self.runner.devices["S-A"].resets - old, int(mode not in ("timeout","reject")))
                if mode in ("timeout", "lost", "late"):
                    self.assertIsNone(result)
                elif mode == "wrong":
                    self.assertEqual(result[0], 9)
                elif mode == "crc":
                    self.assertNotEqual(seal(result[:-2]), result)
                elif mode == "reject":
                    self.assertEqual(result, seal(bytes([1, 133, 4])))
                else:
                    self.assertEqual(result, cmd)
                self.assertEqual(self.exchange(cmd), cmd)
                self.now += 149
                self.assertFalse(list(self.runner.due()))
                self.now += 1
                copies = list(self.runner.due())
                self.assertEqual(len(copies), int(mode == "duplicate"))
                self.now += 1350
                self.assertEqual([x[1] for x in self.runner.due()], [cmd] if mode=="late" else [])

    def test_local_commands_never_publish(self):
        self.runner.inject("S-B", mode="reject")
        self.runner.receive(LINES["L2"]+"down", request(1, 5, 8, 0), local=True)
        self.assertFalse(list(self.runner.due()))
        self.assertEqual(self.exchange(request(1, 1, 8, 1), "L2")[3], 0)
        self.assertEqual(next(self.runner.due(local=True))[0], "local")
        self.assertEqual(self.exchange(request(1, 5, 8, 65280), "L2"), seal(bytes([1, 133, 4])))
        self.assertEqual(self.exchange(request(1, 1, 8, 1), "L2")[3], 0)

    @unittest.skipUnless(os.getenv("SIM_EMQX") == "1", "需临时 EMQX 和 paho")
    def test_loopback(self):
        import paho.mqtt.client as mqtt
        from broker import broker, TARGET
        from gateway import Gateway, TraceRecorder
        trace = TraceRecorder(TARGET / f"devices-{time.time_ns()}.jsonl")
        self.runner = DeviceRunner()
        with broker() as (port, _), Gateway(port, "LIVE", trace, runner=self.runner) as gw:
            station = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id="firestation-W-SC")
            events = []
            station.on_subscribe = lambda *args: events.append("ready")
            station.on_message = lambda c, u, m: events.append((m.topic, m.payload))

            def take():
                end = time.monotonic()+4
                while not events and time.monotonic() < end:
                    station.loop(timeout=.01)
                    gw.tick()
                self.assertTrue(events)
                return events.pop(0)

            def send(bus, frame, reply):
                station.publish(LINES[bus]+"down", frame)
                self.assertEqual(take(), (LINES[bus]+"up", reply))

            station.connect("127.0.0.1", port)
            try:
                station.subscribe([(line+"up", 0) for line in LINES.values()])
                self.assertEqual(take(), "ready")
                self.runner.inject("S-A", level=4, faults=1)
                send("L1", request(1,4,2,3), seal(bytes.fromhex("010406000100040001")))
                self.runner.inject("S-B", mode="reject")
                send("L2", request(1,5,7,65280), seal(bytes.fromhex("018504")))
                cmd = request(1,6,38,6)
                send("L2", cmd, cmd)
                send("L2", request(1,4,2,3), seal(bytes.fromhex("010406000400000001")))
                self.runner.inject("S-A", faults=0, level=0)
                send("L1", request(1,4,2,3), seal(bytes.fromhex("010406000000000000")))
                self.runner.inject("C-A", loops=3, faults=16)
                send("L1", request(2,3,4,2), seal(bytes.fromhex("02030400100003")))
                send("L1", request(2,16,11,1), seal(bytes.fromhex("0210000b0001")))
                self.runner.devices["C-A"].replay = True
                self.runner.inject("C-A", alarm_a=0x0180, alarm_b=3)
                send("L1", request(2, 3, 4, 2), seal(bytes.fromhex("02030401800003")))
                send("L1", write_words(2, 176, [468, 655]), seal(bytes.fromhex("021000b00002")))
                send("L1", request(2, 3, 176, 2), seal(bytes.fromhex("02030401d4028f")))
            finally:
                station.disconnect()


if __name__ == "__main__":
    unittest.main(verbosity=2)

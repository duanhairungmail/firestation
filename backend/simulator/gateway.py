"""独立模拟网关 CLI。仅连接 IPv4 回环地址，凭据从进程环境传入。"""
import argparse
import json
import os
from pathlib import Path
import time

import paho.mqtt.client as mqtt
from scenario import LINES, SCENARIOS, ScenarioRunner


class TraceRecorder:
    """只留模拟主题和完整二进制帧的十六进制表示。禁止记录连接报文、口令或 Cookie。"""
    def __init__(self, path):
        path.parent.mkdir(parents=True, exist_ok=True)
        self.path = path
        self.start = time.monotonic_ns()
        self.rows = []

    def record(self, event, **fields):
        row = dict(utc_ms=time.time_ns() // 1_000_000, mono_us=(time.monotonic_ns()-self.start)//1000,
                   event=event, **fields)
        self.rows.append(row)
        with self.path.open("a", encoding="utf-8") as stream:
            print(json.dumps(row, ensure_ascii=False), file=stream)


class Gateway:
    """Paho 的网络循环、回调和延迟出队串行运行，切换场景时销毁整个客户端。"""
    def __init__(self, port, case, trace, *, runner=None, allow_missing=False):
        self.port = port
        self.allow_missing = allow_missing
        self.trace = trace
        self.runner = runner if runner is not None else ScenarioRunner(case)
        self.topics = [prefix + "down" for prefix in LINES.values()]
        if runner is not None:
            self.topics.extend(prefix + "ops/down" for prefix in LINES.values())
        if hasattr(runner, "peripherals"):
            from peripherals import IO, METER
            self.topics.extend([IO, METER])
        self.ready = False
        self.client = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id="gateway-03",
                                  clean_session=True, protocol=mqtt.MQTTv311)
        if os.getenv("SIM_MQTT_USER"):
            self.client.username_pw_set(os.environ["SIM_MQTT_USER"], os.getenv("SIM_MQTT_PASSWORD"))
        self.client.on_message = self.on_message
        self.client.on_subscribe = self.on_subscribe
        self.client.on_connect = self.on_connect

    def on_connect(self, client, userdata, flags, reason, properties):
        if reason.is_failure or flags.session_present:
            raise ConnectionError("CONNACK")
        client.subscribe([(topic, 0) for topic in self.topics])

    def on_subscribe(self, client, userdata, mid, reasons, properties):
        if [code.value for code in reasons] != [0] * len(self.topics):
            raise ConnectionError("SUBACK")
        self.trace.record("SUBACK", topics=self.topics, qos=0)
        self.ready = True

    def on_message(self, client, userdata, message):
        # 不符合契约即失败退出，既不应答，也不把异常命令带入场景计数。
        try:
            if message.retain or message.qos != 0:
                raise ValueError("FLAGS")
            meta = self.runner.receive(message.topic, message.payload)
        except ValueError as error:
            # 人工面板只模拟预设硬件。新档案没有对应硬件时保持无应答，验收仍严格验帧。
            if self.allow_missing and str(error) == "UNKNOWN_DEVICE":
                self.trace.record("unconnected", topic=message.topic)
                return
            self.trace.record("FAIL", reason=str(error), length=len(message.payload))
            raise
        self.trace.record("down", topic=message.topic, length=len(message.payload),
                          hex=message.payload.hex(), **meta)

    def send(self, topic, payload, retain=False, **meta):
        info = self.client.publish(topic, payload, qos=0, retain=retain)
        if info.rc != mqtt.MQTT_ERR_SUCCESS:
            raise ConnectionError(info.rc)
        self.trace.record("up", topic=topic, length=len(payload), hex=payload.hex(), retain=retain, **meta)

    def tick(self):
        if self.client.loop(timeout=.01) != mqtt.MQTT_ERR_SUCCESS:
            raise ConnectionError("模拟器 MQTT 离线")
        for topic, payload, meta in self.runner.due():
            self.send(topic, payload, **meta)

    def __enter__(self):
        self.client.connect("127.0.0.1", self.port, keepalive=30)
        until = time.monotonic() + 5
        try:
            while not self.ready:
                if time.monotonic() > until:
                    raise TimeoutError("模拟器订阅超时")
                self.tick()
            return self
        except BaseException:
            self.client.disconnect()
            raise

    def __exit__(self, *exc):
        self.client.disconnect()
        self.runner.pending.clear()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("case", choices=SCENARIOS)
    parser.add_argument("--port", required=True, type=int)
    parser.add_argument("--seconds", type=int, default=60)
    args = parser.parse_args()
    trace = TraceRecorder(Path("target") / f"{args.case}-{time.time_ns()}.jsonl")
    with Gateway(args.port, args.case, trace) as gateway:
        end = time.monotonic() + args.seconds
        while time.monotonic() < end:
            gateway.tick()
    print(trace.path)

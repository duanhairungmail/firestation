"""在 Windows 上逐例运行真实 EMQX、独立 Python 网关、Java 站端和全新 MySQL。"""
import argparse
import base64
from collections import Counter
from contextlib import contextmanager
import json
import select
import socket
import subprocess
import threading
import time

from broker import broker, HOST, TARGET, SHA256
from gateway import Gateway, TraceRecorder
from lab import app, mysql, wait_for
from scenario import FrameFactory, P, T, G, E, LINES, SCENARIOS, WAVE

# 手算本轮全部增量，包含故障前基准和非目标区块。每例重新启动站端、重建临时库。
# 元组分别表示下行数、成功批次、测点条数、最新指针数。
EXPECTED = {
    "M01": (8, 8, 110, 4), "M02": (20, 20, 275, 4), "M03": (48, 43, 650, 4),
    "M04": (4, 2, 6, 2), "M05": (10, 8, 110, 4), "M06": (11, 10, 160, 4),
    "M07": (24, 21, 324, 4), "M08": (12, 12, 165, 4),
}


@contextmanager
def link(port):
    """透明转发字节，用于切断站端自己的 TCP 连接。模拟器与 EMQX 保持在线。
    不读 MQTT 内容，不造 SUBACK，不向站端提供任何用于认领的额外标记。
    """
    offline, stopped = threading.Event(), threading.Event()
    with socket.socket() as listener:
        listener.bind((HOST, 0))
        listener.listen()
        listener.settimeout(.05)

        def relay():
            while not stopped.is_set():
                try:
                    client, _ = listener.accept()
                except TimeoutError:
                    continue
                with client:
                    if offline.is_set():
                        continue
                    try:
                        with socket.create_connection((HOST, port), 2) as server:
                            while not (stopped.is_set() or offline.is_set()):
                                readable = select.select([client, server], [], [], .02)[0]
                                for src in readable:
                                    data = src.recv(16384)
                                    if not data:
                                        raise EOFError
                                    (server if src is client else client).sendall(data)
                    except (EOFError, OSError):
                        continue

        worker = threading.Thread(target=relay, daemon=True)
        worker.start()
        try:
            yield listener.getsockname()[1], offline
        finally:
            stopped.set()
            worker.join(3)


def exercise(case, gw, api, offline, query, period):
    trace = gw.trace
    state = api.login()
    trace.record("station", run_id=state["runId"], P=period, T=T, G=G, E=E)
    down = EXPECTED[case][0]
    end = time.monotonic() + 50
    checkpoints = set()

    def snapshot(label, valid, count):
        state = api.call("station")
        current = state["plans"][0]["freshSampleId"]
        smoke = [r for r in api.call("devices/S-A/history") if r["block"] == "S01"]
        trace.record(label, state=state["brokerState"], fresh=current, history=len(smoke),
                     server_ms=state["serverTime"], received_ms=smoke[0]["receivedAt"] if smoke else None)
        assert bool(current) == valid and len(smoke) == count, label
        return state["serverTime"] - smoke[0]["receivedAt"] if smoke else 0

    while time.monotonic() < end:
        gw.tick()
        n = gw.runner.serial
        if case == "M06" and n == 1 and n not in checkpoints:
            snapshot("UNKNOWN", False, 0)
            checkpoints.add(n)
        # 在整轮落库后断开，防止把传输中断与事务提交中断混为同一试验。
        if (case == "M06" and n == 7 or case == "M08" and n in (4, 8)) and n not in checkpoints:
            checkpoints.add(n)
            wait_for(lambda: len(api.call("devices/C-A/history")) == (4 if case == "M06" else n//2), 3)
            if case == "M06":
                assert snapshot("VALID", True, 1) < E
            offline.set()
            wait_for(lambda: api.call("station")["brokerState"] == "OFFLINE", 3)
            trace.record("OFFLINE")
            if case == "M06":
                assert snapshot("LAST_VALID", False, 1) < E
                # 断线时投递非零帧，重新订阅后必须仍无新样本。
                gw.send(LINES["L1"]+"up", FrameFactory.response("L1", "S01", "nonzero"), action="offline")
                time.sleep((E + 100)/1000)
                assert snapshot("EXPIRED", False, 1) >= E
            offline.clear()
            wait_for(lambda: api.call("station")["brokerState"] == "SUBSCRIBED", 8)
            trace.record("RECONNECTED")
            if case == "M06":
                assert snapshot("STILL_EXPIRED", False, 1) >= E
        if n >= down and not gw.runner.pending:
            # 末笔可能故意不返回合法响应，检查超时事件后再封存结果。
            if case == "M07":
                wait_for(lambda: query("SELECT COUNT(*) FROM acquisition_event WHERE reason='TIMEOUT'") == "3", 1.2)
            else:
                wait_for(lambda: int(query("SELECT COUNT(*) FROM sample_batch")) >= EXPECTED[case][1], 1)
            until = time.monotonic() + .15
            while time.monotonic() < until:
                gw.tick()
            if case == "M06":
                snapshot("VALID_ZERO", True, 2)
            assert not api.call("station")["pausedBuses"]
            # SQL/HTTP 对账可能跨过下一轮周期。先切断试验专用连接，再排空网络回调，
            # 避免下一轮下行在清理保留帧时才出现，造成时间线和统计口径不一致。
            trace.record("END_INPUT")
            offline.set()
            wait_for(lambda: api.call("station")["brokerState"] == "OFFLINE", 3)
            for _ in range(5):
                gw.tick()
            assert gw.runner.serial == down
            return
    raise TimeoutError((case, gw.runner.serial))


def verify(case, trace, api, query, log):
    """测试结束后独立查询 SQL 与 HTTP，按线路、区块、实际出现顺序核对整帧。
    模拟端序号从未发到 MQTT；这里的映射只为离线验证服务。
    """
    rows = trace.rows
    downs = [r for r in rows if r["event"] == "down"]
    ups = [r for r in rows if r["event"] == "up" and "seq" in r]
    counts = tuple(int(query(f"SELECT COUNT(*) FROM {table}")) for table in
                   ("sample_batch", "sample_value", "latest_block"))
    actual = (len(downs), *counts)
    assert actual == EXPECTED[case], (case, actual)
    reasons = Counter()
    for line in query("SELECT reason,SUM(event_count) FROM acquisition_event GROUP BY reason").splitlines():
        key, count = line.split()
        reasons[key] = int(count)
    station_lines = log.read_text(encoding="utf-8").splitlines()
    # 独立核对每个主题抵达站端的字节数与次数。M03 最后一包是副本，
    # 必须实际看见两次接收；M07 未订阅主题则不应触发任何接收回调。
    received = [line.split("MQTT receive ", 1)[1] for line in station_lines if "MQTT receive " in line]
    expected_receives = [f"topic={r['topic']} bytes={r['length']}" for r in ups if r["action"] != "unknown"]
    assert Counter(received) == Counter(expected_receives), (case, received)
    trace.record("received", counts=dict(Counter(received)))
    logs = [line.split("MQTT ", 1)[1] for line in station_lines
            if "MQTT " in line and any(k in line for k in ("SUBACK topic=", "discard topic=", "hold bus="))]
    events = query("SELECT bus_id,reason,started_at,ended_at,event_count FROM acquisition_event ORDER BY started_at")
    trace.record("station_evidence", mqtt=logs, reasons=dict(reasons), events=events.splitlines())
    assert logs.count("SUBACK topic=firetopic/sim-a/up qos=0") == {"M06": 2, "M08": 3}.get(case, 1)
    assert logs.count("SUBACK topic=firetopic/sim-b/up qos=0") == int(case == "M05")
    samples = []
    for device in ["S-A", "C-A"] + (["S-B"] if case == "M05" else []):
        samples.extend(api.call(f"devices/{device}/history"))
    assert len(samples) == counts[0] == len({s["sampleId"] for s in samples})
    # 双向原帧、SQL 归属、每块序号和历史接口四方对账。额外比较实际测点，防止原帧正确但字节序错误。
    sql_frames = query("SELECT sample_id,bus_id,device_id,block_code,block_seq,HEX(raw_frame) FROM sample_batch")
    assert set(sql_frames.splitlines()) == {
        "\t".join([s["sampleId"], s["busId"], s["deviceId"], s["block"], str(s["blockSeq"]),
                   base64.b64decode(s["rawFrame"]).hex().upper()]) for s in samples}
    values = {}
    for line in query("SELECT sample_id,address,raw_uint16 FROM sample_value ORDER BY address").splitlines():
        sid, address, raw = line.split()
        values.setdefault(sid, {})[int(address)] = int(raw)
    valid = {"normal", "duplicate", "positive", "nonzero", "zero"}
    expected = {(r["bus"], r["block"], r["occurrence"]): r["hex"] for r in ups
                if r["action"] in valid or isinstance(r["action"], int)}
    assert len(expected) == counts[0]
    for s in sorted(samples, key=lambda s: s["receivedAt"]):
        key = (s["busId"], s["block"], s["blockSeq"])
        frame = base64.b64decode(s["rawFrame"])
        assert frame.hex() == expected.pop(key), key
        points = values[s["sampleId"]]
        for addr, value in points.items():
            start = 3 + 2*(addr - {"S01": 1, "S14": 14, "C72": 72, "C00": 0}[s["block"]])
            assert value == int.from_bytes(frame[start:start+2], "big")
        trace.record("commit", key=key, sample=s["sampleId"], received_ms=s["receivedAt"], points=points)
    assert not expected
    latest = query("SELECT device_id,block_code,block_seq FROM latest_block")
    assert set(latest.splitlines()) == {
        f"{s['deviceId']}\t{s['block']}\t{s['blockSeq']}" for s in samples
        if not any(t["deviceId"] == s["deviceId"] and t["block"] == s["block"]
                   and t["blockSeq"] > s["blockSeq"] for t in samples)}
    l1 = [r for r in downs if r["bus"] == "L1"]
    order = [r["block"] for r in l1]
    if case == "M04":
        assert order == ["S01", "C72", "S14", "C00"]
        assert all(f"hold bus=L1 block={block} reason=AMBIGUOUS" in logs for block in ("S01", "C72"))
        for i in (0, 1):
            # 以站端 TIMEOUT 记录的开始时间核对隔离窗口，模拟器收到请求时已发生网络耗时。
            started = sorted(int(row.split("\t")[2]) for row in events.splitlines() if "\tTIMEOUT\t" in row)
            assert l1[i+1]["utc_ms"] - started[i] >= T+G
            delay = (ups[i]["mono_us"] - l1[i]["mono_us"])/1000
            assert T < delay < T + G if i == 0 else delay > T + G
    elif case == "M05":
        assert order == ["S01", "C72", "C00"]*2
        assert [r["block"] for r in downs if r["bus"] == "L2"] == ["S01", "S14"]*2
        assert all(s["busId"] == "L2" and s["deviceId"] == "S-B" and values[s["sampleId"]] == {1:777}
                   for s in samples if s["block"] == "S01")
        assert any(r["bus"] == "L2" and r["mono_us"] < l1[1]["mono_us"] for r in downs)
    elif case == "M06":
        assert [values[s["sampleId"]][1] for s in sorted(samples, key=lambda x: x["blockSeq"])
                if s["block"] == "S01"] == [123, 0]
        assert order == ["S01", "C72", "C00"] + ["S01", "S14", "C72", "C00"]*2
    else:
        assert order == ["S01", "S14", "C72", "C00"]*(len(order)//4)
    if case == "M01":
        assert [values[s["sampleId"]][14] for s in sorted(samples, key=lambda x: x["blockSeq"])
                if s["block"] == "S14"] == [1, 0]
        assert all(values[s["sampleId"]] == {1: 0} for s in samples if s["block"] == "S01")
    if case == "M02":
        actual_words = [values[s["sampleId"]][93] for s in sorted(samples, key=lambda x: x["blockSeq"])
                        if s["block"] == "C72"]
        assert actual_words == [0, 1000, 32767, 32768, 65535]
        trace.record("wave", comparisons=WAVE, raw=actual_words)
    if case == "M03":
        for reason in ("WRONG_SLAVE", "WRONG_FUNCTION", "SHORT_FRAME", "EXCEPTION_2", "BAD_CRC"):
            assert reasons[reason] == 1, reasons
        assert len([r for r in ups if r["action"] == "duplicate"]) == 2
    if case == "M07":
        assert reasons["WRONG_SLAVE"] == reasons["SHORT_FRAME"] == 1
        assert any("reason=RETAINED" in item for item in logs), logs
    assert reasons["TIMEOUT"] == {"M03": 4, "M04": 2, "M05": 2, "M06": 1, "M07": 3}.get(case, 0)
    trace.record("PASS", expected=EXPECTED[case], actual=actual, latest=latest.splitlines())
    print(case, actual, dict(reasons), "PASS", flush=True)


def run(case, folder, port):
    trace = TraceRecorder(folder / (case + ".jsonl"))
    extra = [f"--station.timeout-ms={T}", f"--station.guard-ms={G}", f"--station.expiry-ms={E}",
             "--logging.level.cn.firestation.acquisition=DEBUG"]
    if case == "M04":
        extra.append("--simulation.bounded-residual=false")
    log = TARGET / f"{case}.log"
    with mysql() as (db, sql), link(port) as (station_port, offline):
        def query(statement):
            return sql("USE firestation_sim_sc; " + statement + ";").stdout.strip()
        if case == "M05":
            extra.append("--spring.config.additional-location=file:./simulator/two-lines.yml")
            query((TARGET.parent / "db/03-line2.sql").read_text(encoding="utf-8"))
        query(f"UPDATE bus SET timeout_ms={T},guard_ms={G}")
        initial = [int(query(f"SELECT COUNT(*) FROM {table}")) for table in
                   ("sample_batch", "sample_value", "latest_block", "acquisition_event")]
        assert initial == [0, 0, 0, 0]
        trace.record("initial", counts=initial)
        with Gateway(port, case, trace) as gw:
            if case == "M07":
                # MQTT 3.1.1 对已在线订阅者实时转发时会清 RETAIN。先预置再启动站端，
                # 才能真正验证带 RETAIN 标志的重放，不能用在线发布冒充这一用例。
                gw.send(LINES["L1"]+"up", FrameFactory.response("L1", "S01", "nonzero"),
                        retain=True, action="seed")
            try:
                # M05 要求两条独立线路恰好各跑两轮。04 增加了同站同码的异常帧保护，
                # 慢线需经历 T、两段 G 及 SQL，对账也要在快线第三轮之前完成。
                # M07 末笔故意超时后也需等 SQL 对账。两例均保留原超时、保护窗口和增量断言。
                period = 1900 if case in ("M05", "M07") else P
                with app(db, station_port, extra=extra, name=log.name, period=period) as api:
                    exercise(case, gw, api, offline, query, period)
                    verify(case, trace, api, query, log)
            finally:
                if case == "M07":
                    gw.send(LINES["L1"]+"up", b"", retain=True, action="clear")
                    gw.tick()
                    assert gw.runner.serial == EXPECTED[case][0]


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("验收依赖断言，禁止 -O")
    parser = argparse.ArgumentParser()
    parser.add_argument("cases", nargs="*")
    args = parser.parse_args()
    folder = TARGET / ("m03-" + time.strftime("%Y%m%d-%H%M%S"))
    folder.mkdir()
    print(folder, flush=True)
    with broker() as (port, pid):
        listeners = [line.split()[1] for line in subprocess.check_output(["netstat", "-ano"]).decode(
            errors="replace").splitlines() if "LISTENING" in line and line.split()[-1] == str(pid)]
        assert f"{HOST}:{port}" in listeners and all(s.startswith(HOST+":") for s in listeners)
        (folder / "broker.json").write_text(json.dumps(dict(emqx="4.4.19", sha256=SHA256, port=port,
            listeners=listeners, protocol="MQTT 3.1.1", clean=True, qos=0), indent=2))
        for case in args.cases or SCENARIOS:
            if case not in SCENARIOS:
                raise ValueError(case)
            run(case, folder, port)

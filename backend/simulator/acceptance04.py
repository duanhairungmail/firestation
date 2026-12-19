"""分册 04 进程级验收。复用隔离 EMQX、回环转发器、独立网关及一次性 MySQL。
精确到纳秒的 T02、等长计划 T04 和暂停消费者 T07 由 RequestSlotTest 使用同一生产槽验证。
"""
from collections import Counter
import sys
import time

from acceptance import link
from broker import broker, TARGET
from gateway import Gateway, TraceRecorder
from lab import app, mysql, wait_for
from scenario import FrameFactory, LINES, Step, seal

# 各项依次为 P/T/G/E（毫秒），以及下行、批次、明细、最新指针的预期增量。
CASES = {
    "T01": ((3000, 1100, 200, 5000), (6, 6, 60, 6)),
    "T03": ((1800, 550, 200, 8500), (16, 14, 216, 4)),
    "T05": ((3000, 800, 300, 5000), (1, 1, 1, 1)),
    "T06": ((100, 350, 200, 2000), (15, 10, 250, 2)),
    "T07": ((700, 400, 150, 1000), (4, 4, 55, 4)),
}


def records(log, marker):
    """日志时间可能晚于事件，排序一律用站端登记的纳秒数。只导出调度字段。"""
    for line in log.read_text(encoding="utf-8", errors="replace").splitlines():
        if marker + " " in line:
            yield {key: int(value) if value.isdecimal() else value
                   for key, value in (p.split("=", 1) for p in line.split(marker + " ", 1)[1].split())}


def compare(case, trace, query, log):
    begins = sorted(records(log, "BUS_BEGIN"), key=lambda r: r["start"])
    ends = list(records(log, "BUS_END"))
    finished = {r["request"]: r for r in ends}
    actual = (len(begins), *(int(query("SELECT COUNT(*) FROM " + name))
                             for name in ("sample_batch", "sample_value", "latest_block")))
    assert CASES[case][1] == actual, actual
    assert len(finished) == len(ends) == len(begins) == len({r["request"] for r in begins})
    sql = query("SELECT request_id,sample_id,bus_id,block_code,block_seq,received_at,HEX(raw_frame) FROM sample_batch")
    rows = {line.split()[0]: line.split()[1:] for line in sql.splitlines()}
    events = query("SELECT reason,SUM(event_count) FROM acquisition_event GROUP BY reason")
    counts = Counter({r.split()[0]: int(r.split()[1]) for r in events.splitlines()})
    latest = query("SELECT device_id,block_code,block_seq,sample_id FROM latest_block ORDER BY 1,2").splitlines()
    active, peaks, edges = Counter(), Counter(), []
    rounds = list(records(log, "BUS_ROUND"))
    for b in begins:
        end = finished[b["request"]]
        assert end["bus"] == b["bus"] and b["start"] < end["end"]
        edges.extend([(b["start"], 1, b["bus"]), (end["end"], -1, b["bus"])])
        trace.record("request", **b, outcome=end["outcome"], end=end["end"], received=end["received"],
                     sample=end["sample"], sql=rows.get(b["request"]))
        if end["outcome"] == "COMMITTED":
            assert b["start"] <= end["received"] < b["deadline"]
            sid, bus, block, seq, received, raw = rows.pop(b["request"])
            assert (sid, bus, block, int(seq)) == (end["sample"], b["bus"], b["block"], b["seq"])
            assert bytes.fromhex(raw) == FrameFactory.response(bus, block)
        else:
            assert b["request"] not in rows
    assert not rows
    for _, delta, bus in sorted(edges):
        active[bus] += delta
        peaks[bus] = max(peaks[bus], active[bus])
        peaks["all"] = max(peaks["all"], sum(active.values()))
    assert peaks["L1"] == 1 and not any(active.values())
    assert len([r for r in trace.rows if r["event"] == "down"]) == len(begins)
    for r in rounds:
        trace.record("round", **r)
    order = [r["block"] for r in begins if r["bus"] == "L1"]
    if case == "T01":
        assert order == ["S01", "S14", "C72", "C00"]
        assert peaks["L2"] == 1 and peaks["all"] == 2
        l2 = [r for r in begins if r["bus"] == "L2"]
        assert [r["block"] for r in l2] == ["S01", "S14"]
        first = next(r for r in begins if r["bus"] == "L1")
        assert finished[l2[-1]["request"]]["end"] < finished[first["request"]]["received"]
    elif case == "T03":
        assert [end["outcome"] for end in ends][3::4] == ["COMMITTED", "TIMEOUT", "EXCEPTION_2", "COMMITTED"]
        for reason in ("WRONG_SLAVE", "WRONG_FUNCTION", "SHORT_FRAME", "ODD_BYTE_COUNT", "BYTE_COUNT",
                       "LENGTH", "OVERSIZE", "TIMEOUT", "EXCEPTION_2"):
            assert counts[reason] == 1, counts
        assert counts["BAD_CRC"] == 2 and counts["ALREADY_ENDED"] + counts["NO_REQUEST"] == 1
    elif case == "T05":
        assert counts["ALREADY_ENDED"] == 1
    elif case == "T06":
        assert order == ["S01", "C72", "C00"] * 5 and counts["TIMEOUT"] == 5
        assert len(rounds) >= 4 and all(r["pending"] == 1 and r["merged"] > 0 for r in rounds[:4])
        for i in range(0, 15, 3):
            assert begins[i+1]["start"] - begins[i]["deadline"] >= CASES[case][0][2]*1_000_000
        # 首站始终缺测，观测期只给下界。后站按两次成功接收的间隔逐块核算。
        gaps = {}
        for block in ("C72", "C00"):
            times = [finished[b["request"]]["received"] for b in begins if b["block"] == block]
            gaps[block] = max(y-x for x, y in zip(times, times[1:]))/1e6
        trace.record("load_ms", complete_rounds=[r["duration"]/1e6 for r in rounds[:4]],
                     max_wait=max(b["wait"] for b in begins)/1e6, max_interval=gaps,
                     missing_at_least=(ends[-1]["end"]-begins[0]["start"])/1e6)
    elif case == "T07":
        assert counts["NO_REQUEST"] == 5, counts
    trace.record("PASS", expected=CASES[case][1], actual=actual, peaks=dict(peaks), counts=dict(counts), latest=latest)
    print(case, actual, dict(peaks), dict(counts), "PASS", flush=True)


def exercise(case, gw, api, offline, query, log):
    trace = gw.trace
    state = api.login()
    trace.record("station", run=state["runId"], timings_ms=CASES[case][0])
    steps = {
        "T01": [Step("L1", "S01", 1, "normal", 650)],
        "T03": [Step("L1", "C00", 2, "drop"), Step("L1", "C00", 3, "exception"),
                Step("L1", "C00", 4, "duplicate")],
        "T05": [Step("L1", "S01", 1, "duplicate")],
        "T06": [Step("L1", "S01", n, "drop") for n in range(1, 6)],
    }
    gw.runner.steps = {(s.bus, s.block, s.occurrence): s for s in steps.get(case, [])}
    target = CASES[case][1][0]
    deadline = time.monotonic() + 30
    seen = set()
    while gw.runner.serial < target or gw.runner.pending:
        if time.monotonic() > deadline:
            raise TimeoutError(case)
        gw.tick()
        n = gw.runner.serial
        if case == "T03" and n in (8, 12) and n not in seen:
            seen.add(n)
            # 两个失败轮次均需保留第一轮旧指针与同一采集时间。最后一轮再给双份正常帧。
            old = query("SELECT sample_id,received_at FROM sample_batch WHERE block_code='C00'")
            assert len(old.splitlines()) == 1
            assert api.call("station")["plans"][3]["freshSampleId"] == old.split()[0]
            trace.record("baseline", seq=n, sample_time=old)
            if n == 8:
                ok = FrameFactory.response("L1", "C00")
                frames = [FrameFactory.response("L1", "C00", kind) for kind in ("slave", "function", "short", "crc")]
                frames += [seal(ok[:2]+b"\x0b"+ok[3:-3]), seal(ok[:2]+b"\x0a"+ok[3:-4]),
                           ok+b"\x00", ok*8, bytes.fromhex("02830230f0")]
                for payload in frames:
                    gw.send(LINES["L1"]+"up", payload, action="noise")
            else:
                assert old == next(r["sample_time"] for r in trace.rows if r["event"] == "baseline")
    if case == "T05":
        # 只针对该临时库增加的触发器暂停 INSERT。确认事务正在进行且尚未可见，再切断 MQTT。
        wait_for(lambda: query("SELECT COUNT(*) FROM information_schema.processlist WHERE STATE='User sleep'") == "1", 2)
        assert query("SELECT COUNT(*) FROM sample_batch") == "0"
        trace.record("in_transaction", visible=0)
    else:
        wait_for(lambda: len(list(records(log, "BUS_END"))) == target, 3)
    if case == "T07":
        # 无界通道已发的四个特征均被阻止。有效期过后向空闲接收器重复投递旧帧。
        before = query("SELECT sample_id,received_at FROM sample_batch WHERE block_code='S01'")
        time.sleep(1.1)
        for _ in range(5):
            gw.send(LINES["L1"]+"up", FrameFactory.response("L1", "S01"), action="expired")
        until = time.monotonic()+1
        while time.monotonic() < until:
            gw.tick()
        assert gw.runner.serial == target
        assert not any(p["freshSampleId"] for p in api.call("station")["plans"])
        assert before == query("SELECT sample_id,received_at FROM sample_batch WHERE block_code='S01'")
        trace.record("expired", unchanged=before)
    offline.set()
    wait_for(lambda: api.call("station")["brokerState"] == "OFFLINE", 2)
    trace.record("offline")
    wait_for(lambda: len(list(records(log, "BUS_END"))) == target, 4)
    if case == "T05":
        assert not api.call("station")["plans"][0]["freshSampleId"]
        offline.clear()
        wait_for(lambda: api.call("station")["brokerState"] == "SUBSCRIBED", 8)
        assert not api.call("station")["plans"][0]["freshSampleId"]
        trace.record("reconnected", fresh=None)
        offline.set()
        wait_for(lambda: api.call("station")["brokerState"] == "OFFLINE", 2)
    time.sleep(.2)
    compare(case, trace, query, log)


def run(case, folder, port):
    trace = TraceRecorder(folder / (case + ".jsonl"))
    log = TARGET / (case + ".log")
    (period, timeout, guard, expiry), _ = CASES[case]
    extra = [f"--station.timeout-ms={timeout}", f"--station.guard-ms={guard}", f"--station.expiry-ms={expiry}",
             "--logging.level.cn.firestation.acquisition=DEBUG"]
    with mysql() as (db, sql), link(port) as (mqtt_port, offline):
        def query(statement):
            return sql("USE firestation_sim_sc; " + statement + ";").stdout.strip()
        if case == "T01":
            extra.append("--spring.config.additional-location=file:./simulator/two-lines.yml")
            query((TARGET.parent / "db/03-line2.sql").read_text(encoding="utf-8"))
        if case == "T05":
            query("CREATE TRIGGER hold_insert BEFORE INSERT ON sample_batch FOR EACH ROW SET @held=SLEEP(1.5)")
        if case == "T07":
            extra.append("--simulation.bounded-residual=false")
        query(f"UPDATE bus SET timeout_ms={timeout},guard_ms={guard}")
        initial = [int(query("SELECT COUNT(*) FROM " + table))
                   for table in ("sample_batch", "sample_value", "latest_block", "acquisition_event")]
        assert initial == [0]*4
        trace.record("initial", counts=initial, mysql=query("SELECT VERSION()"))
        with Gateway(port, "M08", trace) as gw, app(db, mqtt_port, extra=extra, name=log.name, period=period) as api:
            exercise(case, gw, api, offline, query, log)


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("请保留 Python 断言")
    folder = TARGET / ("t04-" + time.strftime("%Y%m%d-%H%M%S"))
    folder.mkdir()
    print(folder, flush=True)
    with broker() as (port, pid):
        for case in sys.argv[1:] or CASES:
            if case not in CASES:
                raise ValueError(case)
            run(case, folder, port)

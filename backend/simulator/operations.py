"""临时运行整套模拟后端。--serve 打开设备面板，默认执行 HTTP + MQTT + MySQL 回归。"""
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import json
import subprocess
import sys
import threading
import time
import tempfile
from pathlib import Path
from uuid import uuid4
from unittest.mock import patch

from broker import broker
from devices import DeviceRunner
from gateway import Gateway, TraceRecorder
from lab import migrate_device_ids, print_roles, ADMIN, ROOT, TARGET, app, mysql, wait_for
from launcher import open_clients, operations_port, operations_slot


def open_client(port):
    desktop = '--browser' not in sys.argv
    browser = '--desktop' not in sys.argv
    open_clients(port, browser=browser, desktop=desktop)


def station(db, port):
    return app(db, port, name='operations.log', period=500, extra=['--simulation.operations-enabled=true', '--simulation.peripherals-enabled=true',
               '--spring.config.additional-location=file:./simulator/two-lines.yml'])


@contextmanager
def pumping(gateway):
    stop = threading.Event()

    def loop():
        while not stop.is_set():
            gateway.tick()

    with ThreadPoolExecutor(max_workers=1) as pool:
        job = pool.submit(loop)
        try:
            yield
        finally:
            stop.set()
            job.result()


def check_parameters(api, runner):
    revision = api.call("station")["networkRevision"]

    def read(device, group, status=200):
        result = api.call(f"devices/{device}/reads", "POST", dict(revision=revision, group=group), status)
        if status == 200:
            return result["data"]

    def payload(snapshot, changes):
        values = [str((word - f["offset"]) / f["scale"]) for word, f in zip(snapshot["words"], snapshot["fields"])]
        for index, value in changes.items():
            values[index] = str(value)
        return dict(group=snapshot["group"], revision=revision, requestId=str(uuid4()),
                    expected=snapshot["words"], values=values)

    read("S-A", "I0", 400)
    read("C-A", "CLOCK", 400)
    for device, group, changes, expected in [
            ("S-A", "DAY", {0: 231, 9: 0}, {0: 231, 9: 0}),
            ("S-B", "NIGHT", {2: 222}, {2: 222}),
            ("S-A", "SWITCH", {6: 1}, {6: 1}),
            ("S-A", "OPTIONS", {4: 3}, {4: 3}),
            ("S-A", "SCHEDULE", {1: 30}, {1: 30}),
            ("S-A", "CLOCK", {1: 28, 2: 2, 3: 29}, {1: 28, 2: 2, 3: 29}),
            ("C-A", "I0", {5: 0, 11: 65535}, {5: 0, 11: 65535}),
            ("C-A", "IR", {1: 50}, {1: 50}),
            ("C-A", "OPEN", {10: 12}, {10: 12}),
            ("C-A", "UNDER", {0: 220.5}, {0: 2205}),
            ("C-A", "OVER", {2: 260}, {2: 2600}),
            ("C-A", "ENV", {0: -3.2, 1: 65.5}, {0: 468, 1: 655})]:
        original = read(device, group)
        body = payload(original, changes)
        path = f"devices/{device}/settings"
        result = api.call(path, "POST", body)["data"]
        assert result["receipt"]["outcome"] == "VERIFIED", result
        assert result["receipt"] == api.call(path, "POST", body)["data"]["receipt"]
        actual = [expected.get(i, v) for i, v in enumerate(original["words"])]
        assert result["readback"]["words"] == read(device, group)["words"] == actual
        api.call(path, "POST", body | dict(requestId=str(uuid4())), 409)
    assert read("S-B", "DAY")["words"][0] != 231
    assert read("S-A", "NIGHT")["words"][2] != 222
    for device, group, changes in [("S-A","COMM",{0:2}), ("C-A","MODEL",{0:2}),
                                   ("S-A","CLOCK",{1:27}), ("S-A","DAY",{1:61}),
                                   ("S-A","SWITCH",{0:0,1:0}), ("C-A","ENV",{1:"1.23"})]:
        api.call(f"devices/{device}/settings", "POST", payload(read(device, group), changes), 400)
    path = "devices/C-A/settings"
    body = payload(read("C-A","ENV"), {0:0})
    api.call(path,"POST",body | dict(revision=revision-1),409)
    api.call(path,"POST",body | dict(address=11),400)
    runner.inject("C-A",mode="lost")
    lost = api.call(path,"POST",body)["data"]
    assert lost["receipt"]["outcome"]=="TIMEOUT" and lost["readback"]["words"]==[500,655]
    assert api.call("controls/"+body["requestId"])["data"]==lost["receipt"]
    api.call(path,"POST",body | dict(values=["1","65.5"]),409)
    runner.inject("C-A",mode="reject")
    rejected = api.call(path,"POST",payload(read("C-A","ENV"), {0:1}))["data"]
    assert rejected["receipt"]["outcome"]=="REJECTED" and read("C-A","ENV")["words"]==[500,655]
    # 测试设备应答但未保存，以及设备写完后暂时拒绝回读。
    dev = runner.devices["C-A"]
    with patch.object(dev, "parameter", return_value=0):
        mismatch = api.call(path, "POST", payload(read("C-A", "ENV"), {0:1}))["data"]
        assert mismatch["receipt"]["outcome"] == "MISMATCH" and mismatch["readback"]["words"] == [500,655]
    original_read = dev.read
    def fail_readback(fc, start, count):
        if start == 176 and dev.parameters[176] == 510:
            return None
        return original_read(fc, start, count)
    with patch.object(dev, "read", side_effect=fail_readback):
        unverified = api.call(path, "POST", payload(read("C-A", "ENV"), {0:1}))["data"]
        assert unverified["receipt"]["outcome"] == "READBACK_FAILED" and unverified["readback"] is None
    assert read("C-A", "ENV")["words"] == [510,655]
    print("PASS 两类参数组读写、原字换算、跨线隔离、越界、冲突、去重、回读与丢回执", flush=True)


def check_alarm_config(api, runner, alarms):
    revision = api.call("station")["networkRevision"]
    assert api.call("alarm-references")["levels"] == [80, 25, 0, 150, 200]
    assert api.call("alarm-references", "PUT", dict(revision=1, levels=[]))["revision"] == 2
    template = dict(module="smoke", type="SMOKE_LEVEL", content="{设备} {范围} 报警级别 {级别}", revision=0)
    api.call("alarm-templates", "POST", template | dict(content="{未知}"), 400)
    tid = api.call("alarm-templates", "POST", template)["id"]
    tpath = "alarm-templates/" + tid
    body = dict(module="smoke", deviceId="S-B", type="SMOKE_LEVEL", loopNo=0, threshold=4, sound=True,
                enabled=True, templateId=tid, templateRevision=1, revision=0, networkRevision=revision)
    for fields in [dict(type="FAULT_16"), dict(threshold=6), dict(threshold=1.5), dict(loopNo=1),
                   dict(deviceId="C-A"), dict(extra=0)]:
        api.call("alarm-rules", "POST", body | fields, 400)
    api.call("alarm-rules", "POST", body | dict(networkRevision=revision-1), 409)
    for level in [0, 3, 4, 5]:
        result = api.call("alarm-rules/preview", "POST", body | dict(words=[999, 0, level, 0]))
        if level:
            assert result["policy"]["sound"] == (level >= 4)
            assert result["policy"]["content"] == (f"S-B 整机 报警级别 {level}" if level >= 4 else "")
        else:
            assert not result["signal"]
    assert not alarms()
    rid = api.call("alarm-rules", "POST", body)["id"]
    path = "alarm-rules/" + rid
    api.call("alarm-rules", "POST", body, 409)
    api.call(path, "DELETE", dict(revision=1), 409)
    api.call(tpath, "DELETE", dict(revision=1), 409)
    assert api.call("alarm-rules?deviceId=S-B&type=SMOKE_LEVEL") == [api.call(path)]
    assert api.call("alarm-templates?module=smoke&type=SMOKE_LEVEL") == [api.call(tpath)]
    runner.inject("S-B", level=4)
    wait_for(lambda: len(alarms()) == 1)
    event = alarms()[0]
    assert event["ruleId"] == rid and event["content"] == "S-B 整机 报警级别 4" and event["sound"]
    assert event["ruleVersion"] == "SIM-OPS-1/R1/T1"
    changed = template | dict(revision=1, content="新版 {信号}")
    api.call(tpath, "PUT", changed)
    api.call(tpath, "PUT", changed, 409)
    api.call(path, "PUT", body | dict(revision=1), 409)
    body.update(revision=1, templateRevision=2, sound=False)
    api.call(path, "PUT", body)
    api.call(path, "PUT", body, 409)
    wait_for(lambda: alarms()[0]["occurrences"] >= 2)
    assert alarms()[0]["content"] == event["content"] and alarms()[0]["sound"]
    runner.inject("S-B", level=5)
    wait_for(lambda: alarms() and alarms()[0]["type"] == "SMOKE_LEVEL_5")
    assert alarms()[0]["content"] == "新版 SMOKE_LEVEL_5" and not alarms()[0]["sound"]
    runner.inject("S-B", level=0)
    wait_for(lambda: not alarms())
    api.call(path, "PUT", body | dict(revision=2, enabled=False, templateId=None, templateRevision=0))
    api.call(path, "DELETE", dict(revision=3), 409)
    api.call(tpath, "DELETE", dict(revision=2), 409)
    assert api.call("alarms/"+event["alarmId"])["data"]["alarm"]["content"] == event["content"]
    loop = body | dict(deviceId="C-A", module="current", type="CURRENT_LIMIT", threshold=1, loopNo=6,
                       templateId=None, templateRevision=0, revision=0)
    api.call("alarm-rules", "POST", loop | dict(templateId=tid, templateRevision=2), 409)
    api.call("alarm-rules/preview", "POST", loop | dict(words=[0,0,0,0,0,64]), 400)
    assert not api.call("alarm-rules/preview", "POST", loop | dict(words=[0,0,0,0,0,1]))["signal"]
    assert api.call("alarm-rules/preview", "POST", loop | dict(words=[0,0,0,0,0,32]))["signal"] == "CURRENT_LIMIT"
    unused = api.call("alarm-rules", "POST", loop | dict(enabled=False))
    api.call("alarm-rules/"+unused["id"], "DELETE", dict(revision=1))
    assert not api.call("alarm-rules?deviceId=C-A")
    api.call("alarm-rules", "POST", loop)
    runner.inject("C-A", loops=33)
    wait_for(lambda: len(alarms()) == 2)
    assert {a["loopNo"]:a["sound"] for a in alarms()} == {1: True, 6: False}
    runner.inject("C-A", loops=0)
    wait_for(lambda: not alarms())
    print("PASS 参考值同库重启、规则预览、模板与版本冲突、历史快照、六路范围和声音", flush=True)


def check(db, port, runner):
    def alarms(view="active", query=""):
        return api.call("alarms/" + view + query)["data"]["items"]

    def state(name):
        return next(row["state"] for row in api.call("operations/status")["data"] if row["deviceId"] == name)

    def control(device, action, request=None, status=200):
        payload = dict(action=action, requestId=request or str(uuid4()))
        result = api.call("devices/" + device + "/controls", "POST", payload, status)
        if status == 200:
            return result["data"]

    with station(db, port) as api:
        api.call("alarm-rules", status=401)
        api.call("alarm-references", "PUT", dict(revision=0, levels=[]), 401)
        api.call("alarms/history", status=401)
        api.call("devices/S-A/reads", "POST", dict(group="DAY", revision=0), 401)
        control("S-A", "MUTE", status=401)
        api.login()
        wait_for(lambda: all(x["state"] == "VALID" for x in api.call("operations/status")["data"]))
        assert not alarms()
        api.call("alarms/history?deviceId=BAD", status=404)
        api.call("alarms/history?loopNo=7", status=400)
        api.call("alarms/history?limit=1&limit=2", status=400)
        control("S-A", "CLEAR", status=400)
        control("C-A", "MUTE", status=400)
        device = dict(stationId="W-SC", revision=0, name="极早期一号", gatewayId="GW1", slave=1, location="东区")
        api.call("devices/S-A", "PUT", device)
        def position(revision,location,**extra):
            api.call("devices/C-A/position","PATCH",dict(stationId="W-SC",revision=revision,location=location,**extra))
        position(1,"电流主柜")
        position(2,"六路原址",loopNo=6)
        runner.inject("S-A", level=4, faults=0x8004)
        runner.inject("C-A", loops=33, faults=2)
        wait_for(lambda: len(alarms()) == 6 and all(a["occurrences"] >= 2 for a in alarms()))
        assert len(alarms(query="?deviceId=C-A&loopNo=6")) == 1
        assert sum(s["active"] for s in api.call("alarms/stats")["data"]) == 6
        assert api.call("alarms/history?limit=2")["data"]["hasMore"]
        assert len(alarms("history", "?offset=2&limit=5")) == 4
        fire = next(a["alarmId"] for a in alarms() if a["type"] == "SMOKE_LEVEL_4")
        api.call("devices/S-A", "DELETE", dict(stationId="W-SC", revision=3), 409)
        api.call("devices/S-A", "PUT", device | dict(location="西区", revision=3))
        loops = api.call("devices/C-A/loops")
        loops[-1]["enabled"]=False
        api.call("devices/C-A/loops","PUT",dict(stationId="W-SC",revision=4,loops=loops),409)
        position(4,"六路新址",loopNo=6)
        position(5,"新主柜")
        locations={a["loopNo"]:a["location"] for a in alarms(query="?deviceId=C-A")}
        assert locations=={0:"电流主柜",1:None,6:"六路原址"},locations
        assert api.call("alarms/" + fire)["data"]["alarm"]["location"] == "东区"
        path = f"alarms/{fire}/confirm"
        # 发送空 JSON 对象。两次确认必须保留第一次时间。
        first = api.call(path, "POST", {})["data"]
        assert api.call(path, "POST", {})["data"]["confirmedAt"] == first["confirmedAt"]
        assert len(alarms("unconfirmed")) == 5 and len(alarms()) == 6
        runner.inject("S-A", faults=4)
        wait_for(lambda: len(alarms()) == 5)
        assert len(alarms("unconfirmed")) == 5
        runner.devices["C-A"].replay = True
        wait_for(lambda: state("C-A") == "PROFILE_MISMATCH")
        assert len(alarms()) == 5
        control("C-A", "CLEAR", status=409)
        runner.devices["C-A"].replay = False
        wait_for(lambda: state("C-A") == "VALID")
        runner.inject("S-A", online=False)
        wait_for(lambda: state("S-A") == "TIMEOUT")
        assert len(alarms()) == 5
        control("S-A", "RESET", status=409)
        runner.inject("S-A", online=True)
        wait_for(lambda: state("S-A") == "VALID")
        print("PASS 登录、过滤、重复、确认、部分恢复、离线保留", flush=True)
        result = control("S-A", "RESET")
        rid = result["requestId"]
        assert result["outcome"] == "ACKNOWLEDGED" and runner.devices["S-A"].resets == 1
        assert control("S-A", "RESET", rid) == result and runner.devices["S-A"].resets == 1
        control("C-A", "CLEAR", rid, 409)
        assert len(alarms()) == 5
        assert control("C-A", "CLEAR")["outcome"] == "ACKNOWLEDGED"
        for mode, outcome in [("reject","REJECTED"), ("timeout","TIMEOUT"), ("lost","TIMEOUT"),
                              ("late","TIMEOUT"), ("duplicate","ACKNOWLEDGED"),
                              ("wrong","INVALID_REPLY"), ("crc","INVALID_REPLY")]:
            runner.inject("S-A", mode=mode)
            got = control("S-A", "MUTE")
            assert got["outcome"] == outcome, (mode, got)
            if mode in ("timeout", "lost"):
                assert runner.devices["S-A"].muted == (mode == "lost")
        assert control("S-A", "UNMUTE")["outcome"] == "ACKNOWLEDGED"
        assert len(api.call("devices/S-A/controls")["data"]["items"]) == 9
        assert control("S-B", "MUTE")["outcome"] == "ACKNOWLEDGED"
        assert runner.devices["S-B"].muted and not runner.devices["S-A"].muted
        runner.inject("S-A", faults=0)
        runner.inject("C-A", loops=0, faults=0)
        wait_for(lambda: len(alarms()) == 1)
        print("PASS 设备作用范围、请求去重、8 种回执与控制流水", flush=True)
        check_parameters(api, runner)
        api.call("alarm-references", "PUT", dict(revision=0, levels=[0,1,2,3,65536]), 400)
        api.call("alarm-references", "PUT", dict(revision=0, levels=[80,25,0,150,200]))
        api.call("alarm-references", "PUT", dict(revision=0, levels=[]), 409)

    with station(db, port) as api:
        api.login()
        wait_for(lambda: state("S-A") == "VALID")
        assert api.call("controls/" + rid)["data"] == result
        assert control("S-A", "RESET", rid) == result and runner.devices["S-A"].resets == 1
        assert alarms()[0]["alarmId"] == fire and alarms()[0]["confirmedBy"] == "admin"
        runner.inject("S-A", level=0)
        wait_for(lambda: not alarms())
        detail = api.call("alarms/" + fire)["data"]
        assert [x["kind"] for x in detail["changes"]] == ["OPEN","CONFIRM","RECOVER"]
        assert detail["alarm"]["recoveredAt"] is not None
        runner.inject("S-A", level=4)
        wait_for(lambda: len(alarms()) == 1)
        assert alarms()[0]["alarmId"] != fire and len(alarms("history")) == 7
        runner.inject("S-A", level=0)
        wait_for(lambda: not alarms())
        assert control("S-A", "TEST_FAULT")["outcome"] == "ACKNOWLEDGED"
        wait_for(lambda: len(alarms()) == 1 and alarms()[0]["type"] == "FAULT_2")
        assert control("S-A", "TEST_STOP")["outcome"] == "ACKNOWLEDGED"
        wait_for(lambda: not alarms())
        api.call("devices/S-A", "DELETE", dict(stationId="W-SC", revision=6))
        assert alarms("history", "?deviceId=S-A")
        assert api.call("devices/S-A/controls")["data"]["items"]
        control("S-A", "MUTE", status=404)
        check_alarm_config(api, runner, alarms)
        print("PASS 同库重启、历史流水、再次触发、测试控制后独立状态恢复", flush=True)


def check_ui(api, runner, desktop_port):
    # 测试进程通过匿名管道改变内存设备。站端没有供网页注入异常的接口。
    with subprocess.Popen(['node', ROOT / 'tests/operations-ui.mjs'], stdin=subprocess.PIPE,
                          stdout=subprocess.PIPE, text=True, encoding='utf-8') as process:
        watchdog = threading.Timer(180, process.kill)
        watchdog.start()
        try:
            print(json.dumps(dict(port=api.port, desktopPort=desktop_port, password=ADMIN)), file=process.stdin, flush=True)
            for line in process.stdout:
                if not line.startswith('INJECT '):
                    print(line, end='', flush=True)
                    continue
                changes = json.loads(line[7:])
                for name, fields in changes.items():
                    if name == 'C-A' and 'replay' in fields:
                        runner.devices[name].replay = fields.pop('replay')
                    if fields:
                        runner.inject(name, **fields)
                print('OK', file=process.stdin, flush=True)
            if process.wait():
                raise RuntimeError('前端联调测试失败')
        finally:
            watchdog.cancel()
            if process.poll() is None:
                process.kill()


def main(publish=None):
    runner = DeviceRunner()
    trace = TraceRecorder(TARGET / f"operations-{time.time_ns()}.jsonl")
    print(trace.path, flush=True)
    with mysql() as (db, sql), broker() as (port, _), Gateway(
            port, "LIVE", trace, runner=runner, allow_missing="--serve" in sys.argv) as gw:
        sql("USE firestation_sim_sc;\n" + (ROOT / 'db/03-line2.sql').read_text(encoding='utf-8'))
        if "--serve" in sys.argv:
            print(migrate_device_ids(db, apply=True), flush=True)
            from panel import Panel, tk
            with station(db, port) as api:
                print(f"临时模拟站 http://127.0.0.1:{api.port}/  admin 临时口令 {ADMIN}", flush=True)
                print_roles()
                print("关闭联调面板将停止站端并释放临时库。", flush=True)
                root = tk.Tk()
                Panel(root, runner, gw)
                publish(api.port)
                root.after(100, lambda: open_client(api.port))
                root.mainloop()
        elif "--test-ui" in sys.argv:
            with pumping(gw), station(db, port) as api:
                # 测试在独立目录发布端口，不能覆盖用户正在使用的面板。
                with tempfile.TemporaryDirectory(dir=TARGET) as folder:
                    path = Path(folder)
                    with operations_slot(path) as register:
                        register(api.port)
                        result = subprocess.check_output(
                            [sys.executable, '-B', '-X', 'utf8', 'tests/check_launcher.py', folder],
                            cwd=ROOT, text=True, timeout=15)
                        assert int(result) == api.port
                    assert operations_port(path) is None
                    check_ui(api, runner, int(result))
        else:
            with pumping(gw):
                check(db, port, runner)


if __name__ == "__main__":
    if '--serve' in sys.argv:
        with operations_slot() as publish:
            if publish:
                main(publish)
            else:
                port = operations_port()
                if not port:
                    raise SystemExit('原联调面板已关闭，请重新启动联调。')
                print(f'复用联调站 http://127.0.0.1:{port}/ ，请使用原联调窗口的口令。', flush=True)
                open_client(port)
    else:
        main()

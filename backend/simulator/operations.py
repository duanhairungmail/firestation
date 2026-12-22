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

from broker import broker
from devices import DeviceRunner
from gateway import Gateway, TraceRecorder
from lab import ADMIN, ROOT, TARGET, app, mysql, wait_for
from launcher import open_clients, operations_port, operations_slot


def station(db, port):
    return app(db, port, name='operations.log', period=500, extra=['--simulation.operations-enabled=true',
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
        api.call("alarms/history", status=401)
        control("S-A", "MUTE", status=401)
        api.login()
        wait_for(lambda: all(x["state"] == "VALID" for x in api.call("operations/status")["data"]))
        assert not alarms()
        api.call("alarms/history?deviceId=BAD", status=404)
        api.call("alarms/history?loopNo=7", status=400)
        api.call("alarms/history?limit=1&limit=2", status=400)
        control("S-A", "CLEAR", status=400)
        control("C-A", "MUTE", status=400)
        device = dict(stationId="W-SC", revision=0, name="极早期一号", busId="L1", slave=1, location="东区")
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
        print("PASS 同库重启、历史流水、再次触发、测试控制后独立状态恢复", flush=True)


def open_client(port):
    open_clients(port, browser='--desktop' not in sys.argv, desktop='--browser' not in sys.argv)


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
            from panel import Panel, tk
            with station(db, port) as api:
                print(f"临时模拟站 http://127.0.0.1:{api.port}/  admin 临时口令 {ADMIN}", flush=True)
                print("关闭模拟器面板将停止站端并释放临时库。", flush=True)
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

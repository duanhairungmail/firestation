"""在回环地址启动临时 MySQL、JAR 和固定帧 MQTT 对端。--serve 用于人工联调。"""
import json
import os
import re
import select
import socket
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from p01 import HOST, REQUESTS, REPLIES, app, mysql, subscribe, exchange, wait_for, packet
from lab import print_roles, ADMIN, TARGET, station_archive
from launcher import open_clients, operations_port, station_running
from scenario import seal
from peripherals import Peripherals, IO, METER


def simulate(listener, stop=None, observed=None):
    """入口临时站允许重新订阅。仅对已知读块套用样帧，不响应写入和任意寄存器。"""
    rack = Peripherals()
    templates = {bytes.fromhex(req)[1:6]: bytes.fromhex(reply)[1:-2]
                 for req, reply in zip(REQUESTS, REPLIES)}
    while not stop or not stop.is_set():
        if not select.select([listener], [], [], .2)[0]:
            continue
        conn, _ = listener.accept()
        with conn:
            conn.settimeout(5)
            try:
                kind, body = packet(conn)
                if kind != 0x10 or body[7:8] != b'\x02':
                    continue
                conn.sendall(bytes.fromhex('20020000'))
                topics = set()
                while not stop or not stop.is_set():
                    if not select.select([conn], [], [], .2)[0]:
                        continue
                    kind, body = packet(conn)
                    if kind == 0xc0 and not body:
                        conn.sendall(b'\xd0\x00')
                    elif kind == 0x82:
                        topic = body[4:-1]
                        if (topic not in (b"firetopic/sim_meter/up", b"firetopic/sim_io/up") and not re.fullmatch(rb'firetopic/sim-[a-z0-9-]{1,24}/up', topic)
                                or body[2:4] != len(topic).to_bytes(2) or body[-1:] != b'\x00'):
                            break
                        topics.add(topic)
                        conn.sendall(b'\x90\x03' + body[:2] + b'\x00')
                    elif kind == 0x30:
                        offset = 2 + int.from_bytes(body[:2])
                        down, frame = body[2:offset], body[offset:]
                        up = down.removesuffix(b'/down') + b'/up'
                        if (up not in topics or not down.endswith(b'/down') or len(frame) != 8
                                or not 1 <= frame[0] <= 247 or seal(frame[:6]) != frame):
                            continue
                        if down in (METER.encode(), IO.encode()):
                            _, reply = rack.reply(down.decode(), frame)
                        elif frame[1:6] in templates:
                            reply = seal(frame[:1] + templates[frame[1:6]])
                        else:
                            continue
                        if observed is not None:
                            observed.add((down, frame.hex()))
                        data = len(up).to_bytes(2) + up + reply
                        n = len(data)
                        size = bytes([n]) if n < 128 else bytes([128 + n % 128, n // 128])
                        conn.sendall(b'\x30' + size + data)
                    else:
                        break
            except (EOFError, OSError, AssertionError):
                # 计划切换会关闭旧连接，继续服务同一临时库。
                continue


def open_client(port):
    desktop = '--desktop' in sys.argv
    open_clients(port, desktop=desktop, browser=not desktop)


def launch(folder=TARGET):
    configured = os.environ.get('FIRE_HTTP_PORT')
    if configured:
        port = int(configured)
        if not 1 <= port <= 65535:
            raise ValueError('FIRE_HTTP_PORT 无效')
        open_client(port)
        return

    active = operations_port(folder)
    if active:
        print(f'连接告警联调站 http://{HOST}:{active}/ ，请使用联调窗口的临时口令。', flush=True)
        open_client(active)
        return

    if os.name != 'nt':
        run(True, open_client)
        return

    # 两个 Windows 入口共用一个临时站。启动期间串行检查端口，文件中只记录端口号。
    import msvcrt
    TARGET.mkdir(exist_ok=True)
    with (TARGET / 'launcher.port').open('a+b') as state:
        def acquire():
            state.seek(0)
            try:
                msvcrt.locking(state.fileno(), msvcrt.LK_NBLCK, 1)
                return True
            except PermissionError:
                return False

        # 首次建库可能超过 Windows 默认文件锁等待时间。
        wait_for(acquire, timeout=60)
        previous = state.read().strip()
        if previous.isdigit() and 0 < int(previous) <= 65535 and station_running(int(previous)):
            open_client(int(previous))
            return
        if station_running(18080):
            open_client(18080)
            return
        if not station_archive().is_file():
            raise SystemExit('请先在 backend 构建站端 JAR，详见 README.md。')

        def ready(port):
            state.truncate(0)
            state.write(str(port).encode('ascii'))
            state.close()  # 站端就绪即释放锁，另一个入口可直接连接。
            open_client(port)

        run(True, ready)


def browser(api, mode):
    subprocess.run(['node', Path(__file__).with_suffix('.mjs')],
                   input=json.dumps(dict(port=api.port, password=ADMIN, mode=mode)),
                   text=True, check=True, timeout=90)


def check_profile(db, port, sql):
    """重启后验证落库、版本竞争和安装配置隔离。仅在自动测试的临时库运行。"""
    path = 'station/profile'
    with app(db, port, name='integration-profile.log') as api:
        api.call(path, status=401)
        api.call(path, 'PUT', {}, 401)
        station = api.login()
        assert station['name'] == '北区变电站二期' and station['profileRevision'] == 2
        profile = api.call(path)
        fields = profile['fields']
        assert fields['code'] == 'NORTH-01' and fields['address'] == '北区一号配电楼'
        body = dict(stationId='W-SC', revision=2, fields=fields)
        for patch in (dict(stationId='W-C'), dict(revision=4.5), dict(mode='S')):
            api.call(path, 'PUT', body | patch, 400)
        for patch in (dict(name=' '), dict(code=''), dict(name='站'*101), dict(user=None),
                      dict(password='forbidden'), dict(server='https://user:pass@example.org'),
                      dict(mqtt='tcp://host:70000'), dict(server='http://host/?token=x')):
            api.call(path, 'PUT', body | dict(fields=fields | patch), 400)
        assert api.call(path) == profile
        # 两个并发写者均基于版本 2，最多新增一行。
        def save(name):
            result = api.call(path, 'PUT', body | dict(fields=fields | dict(name=name)), (200, 409))
            return result.get('revision', result.get('reason'))
        with ThreadPoolExecutor(max_workers=2) as pool:
            assert set(pool.map(save, ['站点甲', '站点乙'])) == {3, 'PROFILE_CONFLICT'}
        api.call(path, 'PUT', body, 409)
        assert api.call('station')['name'] == api.call(path)['fields']['name']
        rows = sql("SELECT COUNT(*), COUNT(DISTINCT request_id) FROM firestation_sim_sc.station_profile "
                   "WHERE updated_by='admin' AND station_id='W-SC';").stdout.split()
        assert rows == ['3', '3']
        # 档案表不可用时，监测仍有快照，写入失败也不能发布新站名。
        sql('RENAME TABLE firestation_sim_sc.station_profile TO firestation_sim_sc.profile_offline;')
        api.call(path, 'PUT', body | dict(revision=3), 503)
        assert api.call('station')['profileRevision'] == 3
        sql('RENAME TABLE firestation_sim_sc.profile_offline TO firestation_sim_sc.station_profile;')
        assert api.call(path)['revision'] == 3
        print('站点档案权限、校验、并发、重启、审计与故障恢复通过')


def run(serve=False, on_ready=None):
    with mysql() as (db, sql), socket.socket() as listener:
        listener.bind((HOST, 0))
        listener.listen()
        listener.settimeout(15)
        port = listener.getsockname()[1]
        # 固定帧逐条核对读请求，意外下行直接终止夹具。
        with app(db, port, period=3000 if serve else 250, name='integration.log',
                 extra=['--simulation.peripherals-enabled=true'] if serve else []) as api:
            api.login()
            if serve:
                print(f'本机临时模拟站 http://{HOST}:{api.port}/  账号 admin  临时口令 {ADMIN}', flush=True)
                print_roles()
                print('按 Ctrl+C 停止并释放临时实例。', flush=True)
                if on_ready:
                    on_ready(api.port)
                return simulate(listener)
            with subscribe(listener, api) as conn:
                with ThreadPoolExecutor(max_workers=1) as executor:
                    rounds = 0
                    live = None
                    while rounds < 22 or (live and not live.done()):
                        for i, reply in enumerate(REPLIES):
                            exchange(conn, i, reply)
                        rounds += 1
                        if rounds == 2:
                            live = executor.submit(browser, api, 'live')
                    live.result()
                wait_for(lambda: all(p['freshSampleId'] for p in api.call('station')['plans']))
            # 主动断开模拟对端，确认站端仍能核对已入库历史，且不再把旧样本标为有效。
            wait_for(lambda: api.call('station')['brokerState'] == 'OFFLINE')
            listener.close()
            browser(api, 'sc')
        check_profile(db, port, sql)
        for mode in ('c', 's'):
            with app(db, port, mode, name=f'integration-{mode}.log',
                     extra=['--admin.session-lifetime=4s']) as api:
                api.login()
                assert api.call('station/profile')['revision'] == 0
                browser(api, mode)


if __name__ == '__main__':
    try:
        if '--serve' in sys.argv and ('--open' in sys.argv or '--desktop' in sys.argv):
            launch()
        else:
            run('--serve' in sys.argv)
    except KeyboardInterrupt:
        print('临时联调结束')

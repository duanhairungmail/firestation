"""仅使用临时 MySQL 和本机 MQTT 测试对端，核对正式配置、停采、只读接入及重启。"""
import contextlib
import json
import os
from pathlib import Path
import secrets
import select
import socket
import subprocess
import sys
import tempfile

from p01 import HOST, REPLIES, exchange, packet
from lab import ADMIN, JAVA, ROOT, TARGET, Client, mysql, port, station_archive, wait_for

sys.path.insert(0, str(ROOT / 'tools'))
from prepare_station import installation

PASSWORD = secrets.token_hex(16)
READ = ('--production.acquisition=read-only', '--production.residual-limit-ms=180',
        '--production.smoke-models=Fixture15', '--production.current-models=Fixture6')


@contextlib.contextmanager
def station(folder, db, mqtt, *extra, failure=None):
    http = port()
    logfile = TARGET / 'production-test.log'
    args = [JAVA, '-jar', station_archive(), '--spring.profiles.active=production',
            '--spring.config.location=classpath:/', '--spring.config.import=file:./station.properties', f'--server.port={http}',
            f'--station.db-port={db}', f'--station.broker-port={mqtt}', *extra]
    env = dict(os.environ, FIRE_DB_USER='station_prod_lab01', FIRE_DB_PASSWORD=PASSWORD,
               FIRE_ADMIN_PASSWORD=ADMIN, FIRE_MQTT_USER='test', FIRE_MQTT_PASSWORD=PASSWORD)
    with logfile.open('w') as log:
        proc = subprocess.Popen(args, cwd=folder, env=env, stdout=log, stderr=log)
        try:
            def ready():
                if proc.poll() is not None:
                    raise RuntimeError(f'启动失败，请查看 {logfile}')
                try:
                    with socket.create_connection((HOST, http), .3):
                        return True
                except OSError:
                    return False
            if failure:
                assert proc.wait(timeout=25) != 0 and failure in logfile.read_text(encoding='utf-8'), failure
                yield None
            else:
                wait_for(ready)
                yield Client(http)
        finally:
            if proc.poll() is None:
                proc.terminate()
                proc.wait(timeout=10)
            output = logfile.read_text(encoding='utf-8')
            assert PASSWORD not in output and ADMIN not in output


def subscribe(listener, api, UP):
    conn, _ = listener.accept()
    conn.settimeout(8)
    kind, body = packet(conn)
    assert kind == 0x10 and body[7] == 0xc2 and body.endswith(PASSWORD.encode())
    conn.sendall(bytes.fromhex('20020000'))
    kind, body = packet(conn)
    assert kind == 0x82 and body[4:] == UP + b'\x00'
    conn.sendall(b'\x90\x03' + body[:2] + b'\x00')
    wait_for(lambda: api.call('station')['brokerState'] == 'SUBSCRIBED')
    return conn


def run():
    for engine in ('mysql', 'opengauss'):
        for mode in ('S', 'C', 'SC'):
            sql, _ = installation(engine, 'LAB01', mode)
            assert not any(k in sql for k in ('sim_', 'sim-', 'INSERT INTO device ', 'INSERT INTO gateway'))
            assert f"'LAB01','{mode}','Asia/Shanghai'" in sql
    sql, config = installation('mysql', 'LAB01', 'SC')
    setup = ("CREATE DATABASE firestation_prod_lab01;\n"
             f"CREATE USER 'station_prod_lab01'@'localhost' IDENTIFIED BY '{PASSWORD}';\n" + sql)
    with mysql(install_sql=setup) as (db, _), tempfile.TemporaryDirectory(dir=TARGET) as folder, socket.socket() as listener:
        Path(folder, 'station.properties').write_text(config, encoding='utf-8')
        listener.bind((HOST, 0))
        listener.settimeout(12)
        mqtt = listener.getsockname()[1]
        def launch(*options, failure=None):
            return station(folder, db, mqtt, *options, failure=failure)

        with launch() as api:
            api.call('network/uplinks',status=401)
            live = api.call('live/station')
            assert live['stationId'] == 'LAB01' and live['simulation'] is False and live['pollingEnabled'] is False
            assert not api.login()['plans']
            subprocess.run(['node', '-e', "require('../frontend/electron/station.cjs').stationUrl(process.argv[1],false)",
                            str(api.port)], cwd=ROOT, check=True)
            subprocess.run(['node', 'tests/production-ui.mjs'], cwd=ROOT, check=True, timeout=45,
                           input=json.dumps(dict(port=api.port, password=ADMIN)), text=True)
            version = dict(stationId='LAB01', revision=1)
            def add(path, fields, status=200):
                result = api.call(path, 'POST', version | fields, status)
                if status == 200:
                    version['revision'] += 1
                return result
            gateway = api.call('network')['gateways'][0]
            gid = gateway['id']
            UP, DOWN = f'firetopic/{gid}/up'.encode(), f'firetopic/{gid}/down'.encode()
            assert gateway['code']=='G1' and gateway['key']==gid
            assert gateway['up']==UP.decode() and gateway['down']==DOWN.decode()
            add('gateways', dict(code='G2',name='东侧',key='East_01',port=1,timeoutMs=1200,guardMs=200),400)
            smoke = dict(id='SD1', name='极早期', gatewayId=gid, slave=1, module='smoke', model='Fixture15')
            add('devices', smoke | dict(model=''), 400)
            add('devices', smoke | dict(model='SIM-C6'), 400)
            added = add('devices', smoke)['devices'][0]
            sid = added['id']
            assert not added['enabled'] and added['code']=='SD1' and len(sid)==32 and sid != gid
            fields = dict(smoke, enabled=True, code='SMOKE-01')
            del fields['id']
            api.call(f'devices/{sid}', 'PUT', version | fields)
            assert api.call(f'devices/{sid}')['code'] == 'SMOKE-01'
            version['revision'] += 1
            add('devices', dict(code='CD2', name='剩余电流', gatewayId=gid, slave=2, module='current',
                                enabled=True, model='Fixture6'))
            cid = next(d['id'] for d in api.call('network')['devices'] if d['code']=='CD2')
            assert len(cid)==32 and cid not in (sid, gid)
            listener.listen()
            with subscribe(listener, api, UP) as conn:
                assert len(api.call('station')['plans']) == 4
                for i, (frame, expected) in enumerate(((REPLIES[0][:-2]+'ff','BAD_CRC'), (REPLIES[0],'VALID')), 1):
                    data = len(UP).to_bytes(2) + UP + bytes.fromhex(frame)
                    conn.sendall(bytes([0x30,len(data)]) + data)
                    wait_for(lambda: api.call('network/uplinks').get(UP.decode(),{}).get('messages') == i)
                    assert api.call('network/uplinks')[UP.decode()]['result'] == expected
                assert not select.select([conn], [], [], 1)[0], '建档模式出现下行'
                assert not api.call(f'devices/{sid}/frames')
            print('空库建档、正式客户端核验、认证订阅、禁止模拟标识、停采通过', flush=True)

        for args, message in [
                (('--simulation.operations-enabled=true',), '禁止启用模拟操作'),
                (('--station.schema=firestation_sim_sc',), '独立生产库'),
                (('--station.mode=C',), 'module 未启用'),
                (('--simulation.peripherals-enabled=true',), '禁止启用模拟操作'),
                (READ[:1], 'residual-limit-ms'),
                (READ[:2], '适配清单'),
                ((READ[0], '--production.residual-limit-ms=201', *READ[2:]), '隔离时间不足')]:
            with launch(*args, failure=message):
                assert not select.select([listener], [], [], 0)[0], '校验失败仍连接 MQTT'
        print('七项错误配置均在接入前拒绝', flush=True)

        # 按正式入口的方式从安装文件读取采集开关，不靠命令行覆盖。
        active = config.replace('acquisition=commissioning','acquisition=read-only').replace(
            'residual-limit-ms=0','residual-limit-ms=180').replace(
            '# production.smoke-models=', 'production.smoke-models=Fixture15').replace(
            '# production.current-models=', 'production.current-models=Fixture6')
        Path(folder, 'station.properties').write_text(active, encoding='utf-8')
        with launch() as api:
            state = api.login()
            assert state['pollingEnabled'] and not any(state[k] for k in
                ('simulation','operationsEnabled','peripheralsEnabled','alarmConfigEnabled'))
            with subscribe(listener, api, UP) as conn:
                for index, response in enumerate(REPLIES):
                    exchange(conn, index, response, up=UP, down=DOWN)
                wait_for(lambda: all(p['freshSampleId'] for p in api.call('station')['plans']))
                assert len(api.call(f'devices/{cid}/latest')['blocks'][0]['reading']['points']) == 48
                api.call(f'devices/{sid}/controls', 'POST', {}, (404,405))
                api.call(f'devices/{sid}', 'PUT', version | fields | dict(code='SMOKE-02'), 409)
                api.call(f'devices/{sid}', 'PUT', version | fields | dict(enabled=False), 409)
                assert api.call('network')['revision'] == version['revision']
                assert api.call('logs')['items']
                preview = api.call('retention/preview', 'POST', dict(stationId='LAB01',version=1,
                                   measurements=3,alarms=3,logs=3))
                assert [r['total'] for r in preview['items'][:2]] == [4,0]
            print('四个只读请求、原字落库、禁止控制与换线、日志及保留预览通过', flush=True)

        Path(folder, 'station.properties').write_text(config, encoding='utf-8')
        with launch() as api:
            assert not api.login()['pollingEnabled']
            with subscribe(listener, api, UP) as conn:
                for device in (sid, cid):
                    assert len(api.call(f'devices/{device}/frames')) == 2
                    assert all(b['freshness'] != 'FRESH' for b in api.call(f'devices/{device}/latest')['blocks'])
                assert not select.select([conn], [], [], 1)[0]
            print('切回建档保留历史、无新下行、旧样本不计在线通过')


if __name__ == '__main__':
    run()

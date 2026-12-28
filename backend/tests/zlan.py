"""独立的随机端口、正式空库和模拟 ZLAN。禁止使用现场网卡。"""
import json
import os
import socket
import subprocess
import tempfile
from pathlib import Path
from production import (HOST, ADMIN, PASSWORD, TARGET, READ, ROOT, REPLIES,
                        installation, mysql, packet, port, station, wait_for)

PATH = 'station/mqtt'


def field(data):
    return len(data).to_bytes(2) + data


def send(conn, kind, data):
    size = len(data)
    length = bytes([size]) if size < 128 else bytes([size % 128 + 128, size // 128])
    conn.sendall(bytes([kind]) + length + data)


def gateway(mqtt, password, expected=0, name=b'zlan-1'):
    conn = socket.create_connection((HOST, mqtt), 5)
    payload = field(b'MQTT') + bytes.fromhex('04c2003c') + field(name) + field(b'shared') + field(password.encode())
    send(conn, 0x10, payload)
    assert packet(conn) == (0x20, bytes([0, expected]))
    return conn


def subscribe(conn, topic, code=0):
    send(conn, 0x82, b'\x00\x01' + field(topic) + b'\x00')
    assert packet(conn) == (0x90, bytes([0, 1, code]))


def run():
    ddl, config = installation('mysql', 'LAB01', 'SC')
    setup = ("CREATE DATABASE firestation_prod_lab01;\n"
             f"CREATE USER 'station_prod_lab01'@'localhost' IDENTIFIED BY '{PASSWORD}';\n" + ddl)
    with mysql(install_sql=setup) as (db, _), tempfile.TemporaryDirectory(dir=TARGET) as folder:
        Path(folder, 'station.properties').write_text(config, encoding='utf-8')
        mqtt = port()
        edit = dict(enabled=True, stationId='LAB01', username='shared', address=HOST, revision='0')
        secret = '  站端 / 密码 + #%  '
        with station(folder, db, mqtt) as api:
            api.call(PATH, status=401)
            api.call(PATH, 'PUT', edit, 401)
            api.login()
            assert not api.call(PATH)['enabled']
            for patch in (dict(password=''), dict(password='x'*129), dict(address='0.0.0.0', password='1')):
                api.call(PATH, 'PUT', edit | patch, 400)
            with socket.socket() as busy:
                busy.bind((HOST, mqtt))
                busy.listen()
                api.call(PATH, 'PUT', edit | dict(password='1'), 409)
            assert not api.call(PATH)['enabled']
            version = dict(stationId='LAB01', revision=0)
            def add(path, **fields):
                api.call(path, 'POST', version | fields)
                version['revision'] += 1
            add('gateways', code='G1', name='东侧', port=1, timeoutMs=1200, guardMs=200)
            gid=api.call('gateways')[0]['id']
            UP, DOWN = f'firetopic/{gid}/up'.encode(), f'firetopic/{gid}/down'.encode()
            add('devices', code='SD1', name='极早期', gatewayId=gid, slave=1, module='smoke', enabled=True, model='Fixture15')
            add('devices', code='CD2', name='剩余电流', gatewayId=gid, slave=2, module='current', enabled=True, model='Fixture6')
            if os.getenv('ZLAN_UI'):
                subprocess.run(['node', 'tests/production-ui.mjs'], cwd=ROOT, check=True, timeout=55,
                               input=json.dumps(dict(port=api.port, password=ADMIN, mqtt=mqtt)), text=True)
                saved = api.call(PATH)
            else:
                saved = api.call(PATH, 'PUT', edit | dict(password='1'))
            assert saved['listening'] and saved['passwordSet'] and 'password' not in saved
            api.call(PATH, 'PUT', edit | dict(password='2'), 409)
            wait_for(lambda: api.call('station')['brokerState'] == 'SUBSCRIBED')
            with gateway(mqtt, 'wrong', 4), gateway(mqtt, '1') as conn:
                subscribe(conn, UP, 128)
                subscribe(conn, b'firetopic/+/down', 128)
                subscribe(conn, DOWN)
                with gateway(mqtt, '1', name=b'zlan-2') as other:
                    subscribe(other, DOWN, 128)
                assert api.call(PATH)['subscribers'] == {DOWN.decode(): 'zlan-1'}
                send(conn, 0x30, field(UP) + bytes.fromhex(REPLIES[0]))
                wait_for(lambda: api.call('network/uplinks').get(UP.decode(), {}).get('result') == 'VALID')
                edit['revision'] = saved['revision']
                saved = api.call(PATH, 'PUT', edit | dict(password=secret))
                assert conn.recv(1) == b''
            with gateway(mqtt, '1', 4), gateway(mqtt, secret) as conn:
                subscribe(conn, DOWN)
            assert secret.encode() not in Path(folder, 'mqtt-LAB01.vault').read_bytes()
            assert secret not in json.dumps([saved, api.call(PATH), api.call('logs'), api.call('station/profile')],
                                            ensure_ascii=False)
            print('内置 MQTT 登录、端口冲突、主题权限、改密断开、上行核线、凭据保护通过', flush=True)
        assert secret not in (TARGET / 'production-test.log').read_text(encoding='utf8')
        with station(folder, db, mqtt, *READ) as api:
            api.login()
            wait_for(lambda: api.call(PATH)['listening'])
            api.call(PATH, 'PUT', edit | dict(revision=saved['revision'], password='2'), 409)
            with gateway(mqtt, secret) as conn:
                subscribe(conn, DOWN)
                from p01 import REQUESTS
                for _ in range(8):
                    kind, data = packet(conn)
                    assert kind == 0x30 and data.startswith(field(DOWN))
                    index = REQUESTS.index(data[len(field(DOWN)):].hex())
                    send(conn, 0x30, field(UP) + bytes.fromhex(REPLIES[index]))
                    if all(p['freshSampleId'] for p in api.call('station')['plans']):
                        break
                wait_for(lambda: all(p['freshSampleId'] for p in api.call('station')['plans']))
            print('重启加密配置、采集模式锁定、四个读块双向透传与入库通过')
        with station(folder, db, mqtt) as api:
            api.login()
            api.call(PATH, 'PUT', dict(stationId='LAB01', revision=saved['revision'], enabled=False))
            assert not api.call(PATH)['listening']
            with socket.socket() as sock:
                assert sock.connect_ex((HOST, mqtt)) != 0
            print('关闭内置服务、释放端口通过')


if __name__ == '__main__':
    run()

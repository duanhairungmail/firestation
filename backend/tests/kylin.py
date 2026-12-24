"""K-S/K-C/K-SC 回归。只启动本轮自己初始化的回环 openGauss，不接受已有实例地址。"""
import base64
import contextlib
import functools
import http.client
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile
import zipfile
from urllib.parse import urlencode

import d02
import p01
from lab import ADMIN, ROOT, TARGET, JAVA, HOST, APP_SECRETS, _runtime_grants, app, port, wait_for

DRIVERS = ROOT / 'drivers'
launch = functools.partial(app, drivers=DRIVERS)
SC = 'firestation_sim_sc'


def secret():
    return 'Fg7!' + secrets.token_hex(12)


@contextlib.contextmanager
def cluster():
    # 用独立 socket 目录执行管理 SQL。站端只能经回环 TCP、口令和逐表授权访问。
    with tempfile.TemporaryDirectory(prefix='og-') as folder:
        data = Path(folder) / 'data'
        key = Path(folder) / 'init.pass'
        key.write_text(secret() + '\n', encoding='ascii')
        db = port()
        with (TARGET / 'kylin-db.log').open('w') as log:
            def control(*args):
                subprocess.run([*args, '-D', data], stdout=log, stderr=log, check=True, timeout=90)

            control('gs_initdb', '--nodename=firetest', '--encoding=UTF8', '--locale=C',
                    '--dbcompatibility=PG', '--pwfile=' + str(key))
            key.unlink()
            (data / 'pg_hba.conf').write_text('local all all trust\nhost all all 127.0.0.1/32 sha256\n')
            with (data / 'postgresql.conf').open('a') as cfg:
                cfg.write(f"""
port={db}
listen_addresses='127.0.0.1'
unix_socket_directory='{data}'
max_process_memory=3GB
shared_buffers=128MB
clog_buffers=16MB
csnlog_buffers=16MB
cstore_buffers=16MB
max_connections=60
max_prepared_transactions=60
""")

            def query(statement, database=SC):
                result = subprocess.run(['gsql', '-X', '-h', data, '-p', str(db), '-d', database,
                                         '-Atq', '-F', ' ', '-v', 'ON_ERROR_STOP=1'],
                                        input='SET client_min_messages=warning;\n' + statement.rstrip(';\n') + ';\n',
                                        capture_output=True, text=True, timeout=25)
                if result.returncode or 'ERROR:' in result.stderr:
                    reason = result.stderr.partition('\n')[0] or f'gsql exit {result.returncode}'
                    raise RuntimeError('建库或查询失败 ' + reason[:180])
                return result.stdout.strip()

            def start():
                control('gs_ctl', 'start', '-Z', 'single_node', '-l', TARGET / 'kylin-server.log', '-w')
                assert query('SELECT 1', 'postgres') == '1'

            def stop():
                control('gs_ctl', 'stop', '-m', 'fast', '-w')

            try:
                start()
                yield db, query, stop, start
            finally:
                if (data / 'postmaster.pid').exists():
                    stop()


def prepare(query):
    print(query("SELECT version(); SHOW sql_compatibility; SHOW server_encoding", 'postgres'))
    files = ['opengauss/02.sql', '02-seed.sql', '04-simulation.sql', '05-station-profile.sql',
             '06-network.sql', '07-loop-profile.sql', '08-alarm-config.sql', '09-peripherals.sql',
             '10-maintenance.sql', '11-floor.sql', 'opengauss/11-image.sql', '12-users.sql']
    ddl = '\n'.join((ROOT / 'db' / name).read_text(encoding='utf8') for name in files)
    fixture = secret()
    # 夹具需 ALTER 权限注入约束，独立于三个站端账号。
    query(f"CREATE USER fixture PASSWORD '{fixture}'", 'postgres')
    for mode in ('s', 'c', 'sc'):
        name = 'firestation_sim_' + mode
        APP_SECRETS[mode] = secret()
        query(f"CREATE DATABASE {name} DBCOMPATIBILITY='PG'", 'postgres')
        query(f"CREATE USER station_{mode} PASSWORD '{APP_SECRETS[mode]}'", 'postgres')
        query(ddl, name)
        query(f'REVOKE CONNECT ON DATABASE {name} FROM PUBLIC; '
              f'GRANT CONNECT ON DATABASE {name} TO station_{mode}, fixture; '
              'REVOKE CREATE ON SCHEMA public FROM PUBLIC; GRANT USAGE ON SCHEMA public TO fixture, station_' + mode +
              '; GRANT ALL PRIVILEGES ON ALL TABLES IN SCHEMA public TO fixture;\n' +
              _runtime_grants({mode: APP_SECRETS[mode]}, opengauss=True), name)
        assert query("SELECT count(*) FROM pg_tables WHERE schemaname='public'", name) == '32'
        assert query('SELECT station_id FROM station', name) == 'K-' + mode.upper()
        print(name, '32 tables OK')
    for mode in APP_SECRETS:
        name = 'firestation_sim_' + mode
        assert query(f"""SELECT has_table_privilege('station_{mode}','sample_batch','INSERT'),
                        has_table_privilege('station_{mode}','sample_batch','DELETE'),
                        has_schema_privilege('station_{mode}','public','CREATE')
                        """, name) == 't f f'
        for other in APP_SECRETS:
            access = query(f"SELECT has_database_privilege('station_{mode}','firestation_sim_{other}','CONNECT')", name)
            assert access == ('t' if mode == other else 'f')
        print(name, 'runtime privileges OK')
    return fixture


def cases(db, fixture):
    # 从被测 JAR 取应用类和依赖，JUnit 仅在夹具类路径中。
    source = ROOT / 'src/test/java/cn/firestation/DatabaseCases.java'
    if not source.exists():
        source = ROOT / 'tests/DatabaseCases.java'
    with tempfile.TemporaryDirectory(dir=TARGET) as folder:
        with zipfile.ZipFile(TARGET / 'firestation-0.1.0.jar') as archive:
            archive.extractall(folder, [x for x in archive.namelist() if x.startswith('BOOT-INF/')])
        cp = f'{folder}:{folder}/BOOT-INF/classes:{folder}/BOOT-INF/lib/*:{ROOT}/testlib/*:{DRIVERS}/*'
        subprocess.run([JAVA.with_name('javac'), '-encoding', 'UTF-8', '-cp', cp, '-d', folder, source], check=True)
        subprocess.run([JAVA, '-Dtest.kylin=true', '-cp', cp, 'cn.firestation.DatabaseCases',
                        str(db), *p01.REPLIES, d02.HIGH], check=True,
                       env=dict(os.environ, FIRE_DB_USER='fixture', FIRE_DB_PASSWORD=fixture))


def rejected(db, query):
    # 仍为空库时验证拒启，恢复后才能进行写入测试。
    for name, change, restore, marker in (
        ('version', 'UPDATE station SET schema_version=3', 'UPDATE station SET schema_version=2', 'schema_version=2'),
        ('site', "ALTER TABLE station RENAME TO good_station; "
                 "CREATE TABLE station AS SELECT * FROM good_station; UPDATE station SET station_id='K-S'; "
                 "GRANT SELECT ON station TO station_sc",
         'DROP TABLE station; ALTER TABLE good_station RENAME TO station', 'schema_version=2'),
        ('points', "DELETE FROM point_definition WHERE block_code='S01'",
         "INSERT INTO point_definition(profile_version,block_code,address,metric_key,scope_no,rule_version) "
         "VALUES('SMOKE-V15-R1','S01',1,'smokeline',0,'SMOKE-V15-R1')", 'point_definition')):
        query(change)
        try:
            with launch(db, port(), failure=marker, name='k-' + name + '.log'):
                print(name, 'rejected OK')
        finally:
            query(restore)


def business(api, state, modules):
    assert len(api.call('devices')['items']) == len(modules)
    for module, device, block, size in [('smoke', 'S-A', 'S14', 3), ('current', 'C-A', 'C72', 48)]:
        if module not in modules:
            api.call('devices?module=' + module, status=403)
            continue
        path = f'devices/{device}/history?block={block}'
        latest = api.call(f'devices/{device}/latest')['blocks']
        batch = api.call(path)['items'][0]
        assert next(b['reading'] for b in latest if b['block'] == block) == batch
        assert len(batch['points']) == size
        if module == 'current':
            assert len(api.call(path + '&loopNo=6')['items'][0]['points']) == 8
        else:
            assert api.call(path + '&metric=temperature')['items'][0]['points'][0]['value'] == -3.25

    # 浏览器会话与第三方令牌各自登录。停用模块拒绝列举，启用模块仍禁止设备写入。
    def partner(path, expected, token='', form=None):
        conn = http.client.HTTPConnection(HOST, api.port, timeout=10)
        try:
            conn.request('POST' if form is not None else 'GET', path, None if form is None else urlencode(form),
                         {'Content-Type': 'application/x-www-form-urlencoded', 'token': token})
            reply = conn.getresponse()
            assert reply.status == expected, (path, reply.status)
            return json.loads(reply.read())
        finally:
            conn.close()

    token = partner('/sys/login', 200, form=dict(userName='admin', password=ADMIN))['token']
    for module, prefix, listing, device, address in [
        ('smoke', '/index', '/device/deviceinfo/list', 'S-A', 1),
        ('current', '/current', '/current/device/list', 'C-A', 2)
    ]:
        data = partner(listing, 200 if module in modules else 403, token)
        if module in modules:
            assert data['totalCount'] == 1
        for method, fields in [('resetAlarm', dict(reset=1, resetPwd='test-only')),
                               ('writeDeviceData', dict(switcha=0))]:
            path = prefix + '/' + method
            form = dict(fields, id=device, deviceType=module, address=address, deviceProtocal='modbus')
            partner(path, 401, form=form)
            result = partner(path, 403, token, form)
            assert result['success'] is False
            if module in modules:
                assert result['message'] == '设备写入未开放'

    profile = api.call('station/profile')
    name = '麒麟验证站 ' + state['stationId']
    edit = dict(stationId=state['stationId'], revision=profile['revision'],
                fields=dict(profile['fields'], name=name))
    assert api.call('station/profile', 'PUT', edit)['fields']['name'] == name
    api.call('station/profile', 'PUT', edit, 409)
    print(state['stationId'], 'latest/history, profile, partner lists and write refusal OK')


def modes(db):
    for mode, indexes, modules in [('s', [0, 1], ['smoke']), ('c', [2, 3], ['current']),
                                   ('sc', [0, 1, 2, 3], ['smoke', 'current'])]:
        with socket.socket() as listener:
            listener.bind((HOST, 0))
            listener.listen()
            listener.settimeout(15)
            topic = b'firetopic/sim-' + (b'a' if mode == 'sc' else mode.encode())
            with launch(db, listener.getsockname()[1], mode, name='k-' + mode + '.log') as api:
                state = api.login()
                assert state['stationId'] == 'K-' + mode.upper() and state['modules'] == modules
                assert [p['block'] for p in state['plans']] == [['S01', 'S14', 'C72', 'C00'][i] for i in indexes]
                if mode != 'sc':
                    hidden = 'S-A' if mode == 'c' else 'C-A'
                    api.call(f'devices/{hidden}/frames', status=404)
                with p01.subscribe(listener, api, up=topic + b'/up') as conn:
                    for i in indexes:
                        p01.exchange(conn, i, p01.REPLIES[i], up=topic + b'/up', down=topic + b'/down')
                    wait_for(lambda: all(p['freshSampleId'] for p in api.call('station')['plans']))
                    for i in indexes:
                        device = 'S-A' if i < 2 else 'C-A'
                        rows = api.call(f'devices/{device}/frames')
                        row = next(r for r in rows if r['block'] == state['plans'][indexes.index(i)]['block'])
                        assert base64.b64decode(row['rawFrame']).hex() == p01.REPLIES[i]
                        assert row['runId'] == state['runId']
                assert len(api.call('network')['devices']) == len(modules)
                business(api, state, modules)
                assert api.call('logs?limit=10')['items']
                settings = api.call('settings')
                change = dict(settings['display'], stationId=state['stationId'], version=settings['version'],
                              refreshSeconds=5, smokeSize=4)
                saved = api.call('settings', 'PUT', change)
                api.call('settings', 'PUT', change, 409)
                draft = dict(stationId=state['stationId'], version=saved['version'], measurements=3, alarms=12, logs=1)
                assert len(api.call('retention/preview', 'POST', draft)['items']) == 3
                print(state['stationId'], 'login, modules, MQTT, history, network, logs, settings OK')
        # 使用新的监听端口，避免上个进程的重连请求留在队列中。
        with socket.socket() as listener:
            listener.bind((HOST, 0))
            listener.listen()
            listener.settimeout(15)
            with launch(db, listener.getsockname()[1], mode, name='k-' + mode + '-restart.log') as api:
                again = api.login()
                assert again['runId'] != state['runId'] and all(p['freshSampleId'] is None for p in again['plans'])
                assert api.call('settings') == saved
                assert again['name'] == '麒麟验证站 ' + again['stationId']
                assert api.call('devices/' + ('C-A' if mode == 'c' else 'S-A') + '/frames')
                print(again['stationId'], 'restart OK')
                if os.getenv('KYLIN_BROWSER'):
                    from kylin_browser import dashboard
                    # 重启后重新采集，浏览器必须从真实站端加载新数据。
                    with p01.subscribe(listener, api, up=topic + b'/up') as conn:
                        for i in indexes:
                            p01.exchange(conn, i, p01.REPLIES[i], up=topic + b'/up', down=topic + b'/down')
                        wait_for(lambda: all(p['freshSampleId'] for p in api.call('station')['plans']))
                        dashboard(api, mode)


if __name__ == '__main__':
    if not __debug__ or os.getenv('FIRE_SIM_CHECK') == '1':
        raise SystemExit('请启用断言并取消 FIRE_SIM_CHECK')
    with cluster() as (db, query, stop, start):
        fixture = prepare(query)
        rejected(db, query)
        cases(db, fixture)
        d02.explain(query)
        with socket.socket() as listener:
            d02.outage(db, listener, query, stop, start, launch)
        modes(db)
    print('PASS Kylin openGauss')

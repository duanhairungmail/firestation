"""阶段 01～03 共用的本地临时 MySQL、JAR 进程和只读 HTTP 探针。"""
import contextlib
import hashlib
import http.client
import json
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import tempfile
import time

ROOT = Path(__file__).resolve().parents[1]
TARGET = ROOT / 'target'
HOST = '127.0.0.1'
JAVA = Path(os.environ['JAVA_HOME']) / 'bin' / 'java'
ADMIN = secrets.token_hex(18)
ROLE_PASSWORDS = {role: secrets.token_hex(10) for role in ('oper', 'audit')}


def print_roles():
    for account, password in ROLE_PASSWORDS.items():
        print(f'账号 {account}  临时口令 {password}', flush=True)


def role_fixtures():
    # 各次启动独立生成口令，仅向临时站库写入加盐后的验证值。
    sql = []
    for role, name in [('oper', '操作员'), ('audit', '审计员')]:
        salt = secrets.token_bytes(16)
        digest = hashlib.pbkdf2_hmac('sha256', ROLE_PASSWORDS[role].encode(), salt, 600000)
        sql.append(f"INSERT INTO station_user VALUES ('{role}','{name}','{role}',"
                   f"'{salt.hex()}','{digest.hex()}','{secrets.token_hex(16)}');")
    return '\n'.join(sql)


DB_SECRET = secrets.token_hex(18)
APP_SECRETS = {mode: secrets.token_hex(18) for mode in ('sc', 's', 'c')}


def port():
    with socket.socket() as sock:
        sock.bind((HOST, 0))
        return sock.getsockname()[1]


def wait_for(check, timeout=20):
    until = time.monotonic() + timeout
    while time.monotonic() < until:
        result = check()
        if result:
            return result
        time.sleep(.08)
    raise TimeoutError(check)


def _runtime_grants(secrets_by_mode, *, opengauss=False):
    """双库共用逐表权限。openGauss 使用当前库的 public 模式。"""
    config_tables = ('station', 'device', 'bus', 'gateway', 'device_loop', 'point_definition')
    runtime_tables = ('sample_batch', 'sample_value', 'latest_block', 'acquisition_event',
                      'sim_alarm', 'sim_alarm_log', 'sim_control', 'station_profile', 'network_change', 'loop_profile',
                      'alarm_reference', 'alarm_rule', 'alarm_template', 'alarm_snapshot',
                      'peripheral_state', 'peripheral_sample', 'meter_alarm', 'io_link', 'peripheral_issue',
                      'station_settings', 'station_log', 'station_user', 'floor_area', 'floor_plan', 'floor_mark')
    grants = []
    for mode, secret in secrets_by_mode.items():
        user = f"station_{mode}" if opengauss else f"'station_{mode}'@'localhost'"
        schema = 'public' if opengauss else f'firestation_sim_{mode}'
        if not opengauss:
            grants.append(f"CREATE USER {user} IDENTIFIED BY '{secret}';")
        for table in config_tables + runtime_tables + ('floor_state',):
            rights = 'SELECT'
            if table in runtime_tables:
                rights += ', INSERT'
            editable = {'bus': 'port_no,timeout_ms,guard_ms',
                        'device': 'bus_id,gateway_id,slave_addr,name', 'device_loop': 'location,enabled'}
            if table == 'gateway':
                rights += ', INSERT, DELETE'
            if table in editable:
                rights += f', INSERT, UPDATE ({editable[table]}), DELETE'
            if table == 'peripheral_state':
                rights = 'SELECT, UPDATE (latest_seq,low_count,interrupted,active_id,smoke_view,current_view,revision)'
            if table == 'floor_state':
                rights += ', UPDATE (revision)'
            if table == 'station_user':
                rights += ', UPDATE (display_name,role_code,salt_hex,verifier,revision), DELETE'
            if table == 'floor_area':
                rights += ', UPDATE (parent_id,area_name), DELETE'
            if table == 'floor_plan':
                rights += ', UPDATE (plan_name,image_version,mime_type,width_px,height_px,image_data), DELETE'
            if table == 'floor_mark':
                rights += ', DELETE'
            if table == 'io_link':
                rights += ', UPDATE (channel_no)'
            if table == 'meter_alarm':
                rights += ', UPDATE (recovered_at,confirmed_at,confirmed_by)'
            if table == 'latest_block':
                rights += ', UPDATE (block_seq, sample_id)'
            if table == 'alarm_reference':
                rights = 'SELECT, UPDATE (level_values,revision,updated_at)'
            if table == 'alarm_rule':
                rights += ', UPDATE (threshold,template_id,sound_enabled,enabled,revision,updated_at,removed)'
            if table == 'alarm_template':
                rights += ', UPDATE (content,revision,updated_at,removed)'
            if table == 'sim_alarm':
                rights += ', UPDATE (active_key,last_at,occurrences,last_batch,last_frame,confirmed_at,confirmed_by,recovered_at)'
            if table == 'sim_control':
                rights += ', UPDATE (finished_at,outcome,response_frame)'
            grants.append(f"GRANT {rights} ON {schema}.{table} TO {user};")
    return '\n'.join(grants)


def _mysql_tools():
    """双击启动时资源管理器可能仍持有旧 PATH，先查安装目录再启动临时实例。"""
    if os.name != 'nt':
        return 'mysqld', 'mysql'

    directories = []
    if os.environ.get('MYSQL_BIN'):
        directories.append(Path(os.environ['MYSQL_BIN']))
    server = shutil.which('mysqld.exe')
    if server:
        directories.append(Path(server).parent)

    import winreg
    try:
        with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, r'SOFTWARE\MySQL AB\MySQL Server 8.0') as key:
            location, _ = winreg.QueryValueEx(key, 'Location')
            directories.append(Path(location) / 'bin')
    except OSError:
        pass
    for folder in directories:
        server, client = folder / 'mysqld.exe', folder / 'mysql.exe'
        if folder.is_absolute() and server.is_file() and client.is_file():
            return server, client
    raise SystemExit('找不到 MySQL 服务端或客户端。请将 MYSQL_BIN 设为同时包含 mysqld.exe 和 mysql.exe 的 bin 目录。')


@contextlib.contextmanager
def mysql(*, allow_restart=False, install_sql=None):
    server, client = _mysql_tools()
    # 不读取系统 my.ini，不连接本机常驻实例。初始化文件只存在于独立临时目录。
    with tempfile.TemporaryDirectory(dir=TARGET) as directory:
        folder = Path(directory)
        db_port = port()
        args = [server, '--no-defaults', '--datadir=' + str(folder / 'data'),
                '--mysqlx=OFF', '--bind-address=' + HOST, '--port=' + str(db_port),
                '--skip-log-bin', '--performance-schema=OFF', '--innodb-buffer-pool-size=32M']
        logfile = TARGET / ('mysql-check.log' if os.getenv('FIRE_SIM_CHECK') == '1' else 'mysql-p01.log')
        init = folder / 'init.sql'
        root_secret = secrets.token_hex(24)
        init.write_text(f"ALTER USER 'root'@'localhost' IDENTIFIED BY '{root_secret}';\n"
                        f"CREATE USER 'p01'@'localhost' IDENTIFIED BY '{DB_SECRET}';\n"
                        "GRANT SHUTDOWN ON *.* TO 'p01'@'localhost';\n"
                        + ''.join(f"GRANT ALL ON firestation_sim_{m}.* TO 'p01'@'localhost';\n"
                                  for m in ('sc', 's', 'c')), encoding='utf-8')

        def sql(statement, *, check=True, user='p01', password=DB_SECRET):
            return subprocess.run([client, '--no-defaults', '--protocol=TCP', '-h', HOST, '-P', str(db_port),
                                   '--connect-timeout=2', '-u' + user, '-BN', '--default-character-set=utf8mb4'],
                                  input=statement, capture_output=True, text=True, encoding='utf-8',
                                  errors='replace', env=dict(os.environ, MYSQL_PWD=password), check=check)

        with logfile.open('w') as log:
            subprocess.run(args + ['--initialize-insecure', '--console'], stdout=log, stderr=log, check=True)
            process = subprocess.Popen(args + ['--init-file=' + str(init), '--console'], stdout=log, stderr=log)
            try:
                def ready():
                    if process.poll() is not None:
                        raise RuntimeError('MySQL 启动失败，请查看 target/mysql-p01.log')
                    return sql('SELECT 1;', check=False).returncode == 0
                wait_for(ready)
                ddl = '\n'.join((ROOT / f).read_text(encoding='utf-8') for f in
                                ('db/mysql/02.sql', 'db/02-seed.sql', 'db/04-simulation.sql',
                                 'db/05-station-profile.sql', 'db/06-network.sql', 'db/07-loop-profile.sql',
                                 'db/08-alarm-config.sql', 'db/09-peripherals.sql', 'db/10-maintenance.sql',
                                 'db/11-floor.sql', 'db/mysql/11-image.sql', 'db/12-users.sql'))
                ddl += '\n' + role_fixtures()
                for mode in ('sc', 's', 'c'):
                    db = 'firestation_sim_' + mode
                    result = sql(f"CREATE DATABASE {db}; USE {db};\n" + ddl, check=False)
                    if result.returncode:
                        raise RuntimeError(result.stderr)
                # 使用初始化阶段预建的夹具授权账号执行，运行进程不会继承管理权限。
                sql(_runtime_grants(APP_SECRETS), user='root', password=root_secret)
                # 正式站回归也只在这个随机端口的临时实例安装空库，不接触系统服务。
                if install_sql:
                    result = sql(install_sql, user='root', password=root_secret, check=False)
                    if result.returncode:
                        raise RuntimeError(result.stderr)
                for mode, secret in APP_SECRETS.items():
                    rights = sql('SHOW GRANTS;', user='station_' + mode, password=secret).stdout
                    assert all((' ON *.* ' in line and line.startswith('GRANT USAGE ')) or
                               (f'ON `firestation_sim_{mode}`.' in line and
                                ('DELETE' not in line or any(f'.`{t}` TO ' in line for t in ('device','device_loop','gateway','bus','floor_area','floor_plan','floor_mark','station_user'))) and
                                not any(p in line for p in (' ALL ', 'CREATE', 'SHUTDOWN', 'DROP', 'GRANT OPTION')))
                               for line in rights.splitlines()), rights
                # 仅阶段 02 的断库用例拿到临时实例的生命周期操作。重启沿用数据目录，
                # 不重放创建用户、建表或种子 SQL，也不向系统服务发任何指令。
                def offline():
                    sql('SHUTDOWN;')
                    process.wait(timeout=12)

                def resume():
                    nonlocal process
                    assert process.poll() is not None
                    process = subprocess.Popen(args + ['--console'], stdout=log, stderr=log)
                    wait_for(ready)

                yield (db_port, sql, offline, resume) if allow_restart else (db_port, sql)
            finally:
                if process.poll() is None:
                    sql('SHUTDOWN;', check=False)
                    try:
                        process.wait(timeout=10)
                    except subprocess.TimeoutExpired:
                        process.terminate()
                        process.wait()


class Client:
    def __init__(self, http_port):
        self.port = http_port
        self.cookie = ''

    def call(self, path, method='GET', data=None, status=200):
        conn = http.client.HTTPConnection(HOST, self.port, timeout=5)
        try:
            conn.request(method, '/api/v1/' + path, json.dumps(data) if data is not None else None,
                         {'Cookie': self.cookie, 'Content-Type': 'application/json'})
            response = conn.getresponse()
            raw = response.read()
            expected = status if isinstance(status, tuple) else (status,)
            assert response.status in expected, (path, response.status, raw[:250])
            if response.getheader('Set-Cookie'):
                self.cookie = response.getheader('Set-Cookie').split(';')[0]
            return json.loads(raw) if raw else None
        finally:
            conn.close()

    def login(self):
        self.call('station', status=401)
        self.call('session', 'POST', {'account': 'admin', 'password': ADMIN}, 204)
        return self.call('station')


def station_archive():
    # Windows 上已运行的站端会锁定 JAR。只在新版旁路包更新时选用它，正常重新打包后自动回到默认文件。
    default = TARGET / 'firestation-0.1.0.jar'
    staged = TARGET / 'firestation-0.1.0.next.jar'
    if staged.is_file() and (not default.is_file() or staged.stat().st_mtime_ns > default.stat().st_mtime_ns):
        return staged
    return default


def migrate_device_ids(db_port, *, apply=False, mode='sc'):
    args = [JAVA, '-Dloader.main=cn.firestation.storage.DeviceIdMigration', '-cp', station_archive(),
            'org.springframework.boot.loader.launch.PropertiesLauncher', 'mysql', str(db_port), 'W-' + mode.upper()]
    if apply:
        args.append('--apply')
    return subprocess.run(args, env=dict(os.environ, FIRE_DB_USER='p01', FIRE_DB_PASSWORD=DB_SECRET),
                          check=True, capture_output=True, text=True, encoding='utf-8').stdout


@contextlib.contextmanager
def app(db_port, mqtt_port, mode='sc', failure=None, *, extra=(), name=None, period=2000, drivers=None):
    http_port = port()
    # 仅回归任务使用独立产物，告警控制联调使用默认站端。
    checking = os.getenv('FIRE_SIM_CHECK') == '1'
    archive = TARGET / 'firestation-check.jar' if checking else station_archive()
    station_log = TARGET / ('station-check.log' if checking else 'station-test.log')
    launch = ['-jar', archive] if drivers is None else [
        f'-Dloader.path={drivers}', '-cp', archive, 'org.springframework.boot.loader.launch.PropertiesLauncher']
    profile = ('w-' if drivers is None else 'k-') + mode
    args = [JAVA, *launch, '--spring.profiles.active=' + profile,
            f'--station.db-port={db_port}', f'--station.broker-port={mqtt_port}', f'--server.port={http_port}',
            f'--station.period-ms={period}', f'--logging.file.name={station_log}']
    args.extend(extra)
    logpath = TARGET / (name or f'p01-{mode}.log')
    env = dict(os.environ, FIRE_DB_USER='station_' + mode, FIRE_DB_PASSWORD=APP_SECRETS[mode], FIRE_ADMIN_PASSWORD=ADMIN)
    for key in ('FIRE_MQTT_USER', 'FIRE_MQTT_PASSWORD'):
        env.pop(key, None)
    with logpath.open('w') as log:
        proc = subprocess.Popen(args, cwd=ROOT, env=env, stdout=log, stderr=log)
        try:
            if failure:
                assert proc.wait(timeout=25) != 0 and failure in logpath.read_text(encoding='utf-8')
                yield None
                return

            def ready():
                if proc.poll() is not None:
                    raise RuntimeError(f'后端启动失败，查看 {logpath}')
                try:
                    with socket.create_connection((HOST, http_port), .3):
                        return True
                except OSError:
                    return False
            wait_for(ready)
            yield Client(http_port)
        finally:
            if proc.poll() is None:
                proc.terminate()
                proc.wait(timeout=10)
            output = logpath.read_text(encoding='utf-8')
            assert ADMIN not in output and DB_SECRET not in output and APP_SECRETS[mode] not in output

"""阶段 01～03 共用的本地临时 MySQL、JAR 进程和只读 HTTP 探针。"""
import contextlib
import http.client
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile
import time

ROOT = Path(__file__).resolve().parents[1]
TARGET = ROOT / 'target'
HOST = '127.0.0.1'
JAVA = Path(os.environ['JAVA_HOME']) / 'bin' / 'java'
ADMIN = secrets.token_hex(18)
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


@contextlib.contextmanager
def mysql(*, allow_restart=False):
    # 不读取系统 my.ini，不连接本机常驻实例。初始化文件只存在于独立临时目录。
    with tempfile.TemporaryDirectory(dir=TARGET) as directory:
        folder = Path(directory)
        db_port = port()
        args = ['mysqld', '--no-defaults', '--datadir=' + str(folder / 'data'),
                '--mysqlx=OFF', '--bind-address=' + HOST, '--port=' + str(db_port),
                '--skip-log-bin', '--performance-schema=OFF', '--innodb-buffer-pool-size=32M']
        logfile = TARGET / 'mysql-p01.log'
        init = folder / 'init.sql'
        root_secret = secrets.token_hex(24)
        init.write_text(f"ALTER USER 'root'@'localhost' IDENTIFIED BY '{root_secret}';\n"
                        f"CREATE USER 'p01'@'localhost' IDENTIFIED BY '{DB_SECRET}';\n"
                        "GRANT SHUTDOWN ON *.* TO 'p01'@'localhost';\n"
                        + ''.join(f"GRANT ALL ON firestation_sim_{m}.* TO 'p01'@'localhost';\n"
                                  for m in ('sc', 's', 'c')), encoding='utf-8')

        def sql(statement, *, check=True, user='p01', password=DB_SECRET):
            return subprocess.run(['mysql', '--no-defaults', '--protocol=TCP', '-h', HOST, '-P', str(db_port),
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
                ddl = '\n'.join((ROOT / f).read_text(encoding='utf-8') for f in ('db/mysql/02.sql', 'db/02-seed.sql'))
                for mode in ('sc', 's', 'c'):
                    db = 'firestation_sim_' + mode
                    result = sql(f"CREATE DATABASE {db}; USE {db};\n" + ddl, check=False)
                    if result.returncode:
                        raise RuntimeError(result.stderr)
                # 运行账号不能建表、停库或跨站点写入。按表授权，避免库名下划线作为通配符。
                grants = []
                for mode, secret in APP_SECRETS.items():
                    user = f"'station_{mode}'@'localhost'"
                    grants.append(f"CREATE USER {user} IDENTIFIED BY '{secret}';")
                    for table in ('station', 'device', 'bus', 'gateway', 'device_loop', 'point_definition',
                                  'sample_batch', 'sample_value', 'latest_block', 'acquisition_event'):
                        rights = 'SELECT'
                        if table in ('sample_batch', 'sample_value', 'latest_block', 'acquisition_event'):
                            rights += ', INSERT'
                        if table == 'latest_block':
                            rights += ', UPDATE (block_seq, sample_id)'
                        grants.append(f"GRANT {rights} ON firestation_sim_{mode}.{table} TO {user};")
                # 使用初始化阶段预建的夹具授权账号执行，运行进程不会继承管理权限。
                sql('\n'.join(grants), user='root', password=root_secret)
                for mode, secret in APP_SECRETS.items():
                    rights = sql('SHOW GRANTS;', user='station_' + mode, password=secret).stdout
                    assert all((' ON *.* ' in line and line.startswith('GRANT USAGE ')) or
                               (f'ON `firestation_sim_{mode}`.' in line and
                                not any(p in line for p in (' ALL ', 'CREATE', 'SHUTDOWN', 'DELETE', 'DROP', 'GRANT OPTION')))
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
            conn.request(method, '/api/v1/' + path, json.dumps(data) if data else None,
                         {'Cookie': self.cookie, 'Content-Type': 'application/json'})
            response = conn.getresponse()
            raw = response.read()
            assert response.status == status, (path, response.status, raw[:250])
            if response.getheader('Set-Cookie'):
                self.cookie = response.getheader('Set-Cookie').split(';')[0]
            return json.loads(raw) if raw else None
        finally:
            conn.close()

    def login(self):
        self.call('station', status=401)
        self.call('session', 'POST', {'account': 'admin', 'password': ADMIN}, 204)
        return self.call('station')


@contextlib.contextmanager
def app(db_port, mqtt_port, mode='sc', failure=None, *, extra=(), name=None, period=2000):
    http_port = port()
    args = [JAVA, '-jar', TARGET / 'firestation-0.1.0.jar', '--spring.profiles.active=w-' + mode,
            f'--station.db-port={db_port}', f'--station.broker-port={mqtt_port}', f'--server.port={http_port}',
            f'--station.period-ms={period}', f'--logging.file.name={TARGET / "station-test.log"}']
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

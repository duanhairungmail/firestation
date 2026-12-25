"""Windows 单用户常驻站。运行副本与数据库独立于项目和 Maven 的 target。"""
import argparse
import ctypes
import http.client
import json
import logging
import msvcrt
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess as sp
import sys
import time

HOME = Path(os.environ['LOCALAPPDATA']) / 'Firestation' / 'production'
HOST = '127.0.0.1'
HIDDEN = sp.CREATE_NO_WINDOW
PYTHONW = Path(sys.executable).with_name('pythonw.exe')
STOP = HOME / 'stop.request'
STATE = HOME / 'shutdown.json'
LOCK = HOME / 'station.lock'
CONFIG = HOME / 'instance.json'
VAULT = HOME / 'credentials.dpapi'


class Blob(ctypes.Structure):
    _fields_ = [('size', ctypes.c_uint32), ('data', ctypes.c_void_p)]


def protect(data, decrypt=False):
    # DPAPI 默认绑定当前登录用户。禁止弹窗，后台解密失败时直接拒启。
    buffer = ctypes.create_string_buffer(data)
    src = Blob(len(data), ctypes.addressof(buffer))
    dst = Blob()
    api = ctypes.windll.crypt32
    transform = api.CryptUnprotectData if decrypt else api.CryptProtectData
    if not transform(ctypes.byref(src), None, None, None, None, 1, ctypes.byref(dst)):
        raise ctypes.WinError()
    try:
        return ctypes.string_at(dst.data, dst.size)
    finally:
        ctypes.windll.kernel32.LocalFree(ctypes.c_void_p(dst.data))


def credentials():
    return json.loads(protect(VAULT.read_bytes(), True))


def check_free(port):
    with socket.socket() as sock:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        sock.bind((HOST, port))


def environment():
    # 隔离开发终端中遗留的 Spring、模拟站和数据库变量。
    return {k: v for k, v in os.environ.items() if not k.upper().startswith(
        ('FIRE_', 'SPRING_', 'STATION_', 'SIMULATION_', 'SERVER_', 'PRODUCTION_', 'MYSQL_',
         'JDK_JAVA_OPTIONS', 'JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS'))}


def launch(args, name, env=None, managed=False):
    log = HOME / (name + '.log')
    if log.exists() and log.stat().st_size > 5_000_000:
        log.replace(log.with_suffix('.previous.log'))
    with log.open('ab') as out:
        return sp.Popen(args, cwd=HOME, env=env or environment(), creationflags=HIDDEN,
                        stdin=sp.PIPE if managed else sp.DEVNULL, stdout=out, stderr=sp.STDOUT)


def mysql_args(cfg):
    return [Path(cfg['bin']) / 'mysqld.exe', '--no-defaults', '--console', '--no-monitor',
            '--datadir=' + str(HOME / 'data'), '--pid-file=' + str(HOME / 'mysql.pid'),
            '--mysqlx=OFF', '--bind-address=' + HOST, '--port=' + str(cfg['port']),
            '--secure-file-priv=NULL', '--local-infile=OFF']


def sql(cfg, statement, user, password='', memory=False):
    # 初始化和停库走本实例独有的共享内存通道。口令和含凭据 SQL 不进入命令行或日志。
    channel = (['--protocol=MEMORY', '--shared-memory-base-name=' + cfg['channel']] if memory
               else ['--protocol=TCP', '-h', HOST, '-P', str(cfg['port'])])
    args = [Path(cfg['bin']) / 'mysql.exe', '--no-defaults', *channel,
            '--connect-timeout=2', '-BN', '--default-character-set=utf8mb4', '-u', user]
    env = dict(environment(), MYSQL_TEST_LOGIN_FILE=str(HOME / 'no-login.cnf'))
    if password:
        env['MYSQL_PWD'] = password
    result = sp.run(args, input=statement, capture_output=True, text=True, encoding='utf-8',
                    errors='replace', env=env, creationflags=HIDDEN, timeout=45)
    if result.returncode:
        raise RuntimeError('MySQL 执行失败 ' + result.stderr.partition(':')[0][:50])
    return result.stdout.strip()


def wait_for(probe, seconds=60, process=None):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if process and process.poll() is not None:
            raise RuntimeError(f'进程退出 {process.returncode}，请检查 {HOME} 下的日志')
        try:
            if result := probe():
                return result
        except (OSError, RuntimeError, http.client.HTTPException):
            if time.monotonic() >= deadline - .5:
                raise
        time.sleep(.5)
    raise RuntimeError(f'等待超时，请检查 {HOME} 下的日志')


def database(cfg, bootstrap=False):
    check_free(cfg['port'])
    args = mysql_args(cfg) + ['--shared-memory', '--shared-memory-base-name=' + cfg['channel'],
                              '--binlog-expire-logs-seconds=604800']
    if bootstrap:
        args.append('--skip-networking')
    return launch(args, 'mysql')


def initialize(cfg, keys, ddl):
    # 新目录只初始化一次。首次设置随机口令、建库、逐表授权期间不开 TCP。
    init = launch(mysql_args(cfg) + ['--initialize-insecure'], 'mysql')
    try:
        code = init.wait(timeout=120)
    except sp.TimeoutExpired as error:
        if init.poll() is None:
            init.terminate()
        try:
            init.wait(timeout=30)
        except sp.TimeoutExpired as pending:
            raise RuntimeError(f'初始化超时，进程 {init.pid} 退出未确认，请核对 {HOME} 下的 mysql.log，保留现场') from pending
        raise RuntimeError(f'初始化超时，进程已退出。请保留 {HOME} 并核对 mysql.log，勿覆盖安装') from error
    if code:
        raise RuntimeError(f'初始化失败（退出码 {code}），请保留 {HOME} 并核对 mysql.log')
    db = database(cfg, True)
    try:
        wait_for(lambda: sql(cfg, 'SELECT 1;', 'root', memory=True), process=db)
        sql(cfg, f"""ALTER USER 'root'@'localhost' IDENTIFIED BY '{keys['root']}';
CREATE USER 'station_stop'@'localhost' IDENTIFIED BY '{keys['stop']}';
GRANT SHUTDOWN ON *.* TO 'station_stop'@'localhost';
CREATE DATABASE {cfg['schema']} CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;
CREATE USER '{cfg['user']}'@'localhost' IDENTIFIED BY '{keys['db']}';
{ddl}""", 'root', memory=True)
        check_database(cfg, keys, True)
        sql(cfg, 'SHUTDOWN;', 'station_stop', keys['stop'], True)
        db.wait(timeout=30)
    finally:
        if db.poll() is None:
            db.terminate()
            db.wait(timeout=30)


def check_database(cfg, keys, initial=False):
    def query(statement):
        return sql(cfg, 'USE ' + cfg['schema'] + '; ' + statement, cfg['user'], keys['db'], initial)
    result = query('SELECT station_id,mode,simulation,schema_version FROM station;')
    if result != f"{cfg['site']}\t{cfg['mode']}\t0\t2":
        raise ValueError('正式站身份、模块或结构版本不符')
    if initial:
        for table in ('gateway', 'bus', 'device', 'sample_batch', 'station_user'):
            if query(f'SELECT count(*) FROM {table};') != '0':
                raise ValueError('新库并非空站')
    return True


def install(args):
    from prepare_station import installation
    ddl, properties = installation('mysql', args.site, args.mode)
    if sys.version_info < (3, 13):
        raise ValueError('需 Python 3.13 或以上，以便创建仅本用户和管理员可访问的目录')
    if (args.port == args.http_port or any(not 1024 <= p <= 65535 or p in (3306, 1883)
                                          for p in (args.port, args.http_port))):
        raise ValueError('请选择独立的 MySQL 和 HTTP 端口')
    if HOME.exists():
        raise ValueError(f'目录已存在，拒绝覆盖或再次初始化 {HOME}')
    check_free(args.http_port)
    check_free(args.port)
    jar = Path(__file__).resolve().parents[1] / 'target' / 'firestation-0.1.0.jar'
    java = args.java_home.resolve() / 'bin' / 'java.exe'
    mysql = Path(shutil.which('mysqld.exe') or 'missing').resolve()
    for path in (jar, java, mysql, mysql.with_name('mysql.exe'), PYTHONW):
        if not path.is_file():
            raise ValueError(f'缺少 {path}')
    if b'version "21.' not in sp.check_output([java, '-version'], stderr=sp.STDOUT):
        raise ValueError('请指定 JDK 21')
    site = args.site.lower()
    cfg = dict(site=args.site, mode=args.mode, port=args.port, http=args.http_port, bin=str(mysql.parent), java=str(java),
               channel='Firestation_' + secrets.token_hex(16), schema='firestation_prod_' + site,
               user='station_prod_' + site, mqtt='station_' + site)
    keys = {k: secrets.token_urlsafe(24) for k in ('root', 'db', 'stop', 'admin', 'mqtt')}
    HOME.mkdir(mode=0o700, parents=True)
    VAULT.write_bytes(protect(json.dumps(keys).encode()))
    if credentials() != keys:
        raise ValueError('Windows 本用户凭据保护自检失败')
    (HOME / 'install.sql').write_text(ddl, encoding='utf-8')
    (HOME / 'station.properties').write_text(
        properties.replace('station.db-port=3306', f'station.db-port={args.port}'), encoding='utf-8')
    shutil.copyfile(jar, HOME / 'station.jar')
    shutil.copyfile(__file__, HOME / 'windows_station.py')
    initialize(cfg, keys, ddl)
    # 只有停库成功且验过空库，才发布可启动标记。
    CONFIG.write_text(json.dumps(cfg, indent=2), encoding='utf-8')
    print(f"已安装 {args.site} {args.mode}，目录 {HOME}")


def live(cfg):
    conn = http.client.HTTPConnection(HOST, cfg['http'], timeout=3)
    try:
        conn.request('GET', '/api/v1/live/station')
        response = conn.getresponse()
        if response.status != 200:
            return None
        info = json.load(response)
        if (info.get('stationId') != cfg['site'] or info.get('mode') != cfg['mode']
                or info.get('simulation') is not False or info.get('operationsEnabled') is not False):
            raise ValueError('HTTP 站点身份或运行类型不符')
        return info
    finally:
        conn.close()


def java_station(cfg, keys):
    check_free(cfg['http'])
    env = dict(environment(), FIRE_DB_USER=cfg['user'], FIRE_DB_PASSWORD=keys['db'],
               FIRE_ADMIN_PASSWORD=keys['admin'], FIRE_MQTT_USER=cfg['mqtt'], FIRE_MQTT_PASSWORD=keys['mqtt'])
    return launch([cfg['java'], '-Dfirestation.managed=true', '-jar', 'station.jar', '--spring.profiles.active=production',
                   '--spring.config.location=classpath:/', '--spring.config.import=file:./station.properties',
                   '--server.address=' + HOST, f"--server.port={cfg['http']}", f"--station.db-port={cfg['port']}"],
                  'java', env, managed=True)


def stop_java(proc):
    if proc is None or proc.poll() is not None:
        return
    proc.stdin.close()
    try:
        proc.wait(timeout=30)
    except sp.TimeoutExpired:
        logging.warning('Java 未在 30 秒内结束')
        proc.terminate()
        proc.wait(timeout=10)


def lock():
    handle = LOCK.open('a+b')
    handle.seek(0)
    try:
        msvcrt.locking(handle.fileno(), msvcrt.LK_NBLCK, 1)
        return handle
    except OSError:
        handle.close()
        return None


def running():
    handle = lock()
    if handle is None:
        return True
    handle.close()
    return False


def publish(path, text):
    pending = path.with_name(path.name + '.' + secrets.token_hex(8))
    pending.write_text(text, encoding='utf-8')
    pending.replace(path)


def shutdown(cfg, app, db, keys):
    # 即使 Java 退出异常，也要尝试正常关闭本实例的数据库。
    try:
        stop_java(app)
    finally:
        if db and db.poll() is None:
            sql(cfg, 'SHUTDOWN;', 'station_stop', keys['stop'], True)
            db.wait(timeout=40)
    codes = {'java': app.poll() if app else None, 'mysql': db.poll() if db else None}
    if (app and codes['java'] != 0) or (db and codes['mysql'] != 0):
        raise RuntimeError(f'子进程未正常退出 {codes}')


def verify_stopped(cfg, request=None, *, starting=False):
    # 兼容首次启动前尚无状态文件的安装。收到停机请求后必须有本次回执。
    state = None
    if STATE.exists():
        state = json.loads(STATE.read_text(encoding='utf-8'))
        if not isinstance(state, dict):
            raise RuntimeError(f'停机记录无效，请核对 {STATE}')
    # 非停机期间系统掉电不会产生回执。只允许无未决停机请求的独立启动走端口检查。
    if starting and state == {'status': 'running'} and not STOP.exists():
        state = None
    if state is not None or request:
        if (not state or state.get('status') != 'stopped' or (request and state.get('request') != request)
                or any(key not in state or state[key] not in (0, None) for key in ('java', 'mysql'))):
            raise RuntimeError(f'未确认本站正常停机，请核对 {HOME} 下的 supervisor.log 和 mysql.log')
    check_free(cfg['http'])
    check_free(cfg['port'])


def stop_station(cfg):
    request = None
    if running():
        request = secrets.token_hex(16)
        publish(STOP, request)
        wait_for(lambda: not running(), 150)
    verify_stopped(cfg, request)


def finish_shutdown(cfg, app, db, keys):
    request = None
    status = 'failed'
    try:
        try:
            request = STOP.read_text(encoding='utf-8') if STOP.exists() else None
        finally:
            shutdown(cfg, app, db, keys)
    except Exception:
        logging.exception('停机失败 request=%s', request)
        raise
    else:
        status = 'stopped'
    finally:
        result = dict(status=status, request=request, java=app.poll() if app else None,
                      mysql=db.poll() if db else None)
        publish(STATE, json.dumps(result))
        logging.info('停机结果 %s', result)
    if request is not None:
        STOP.unlink(missing_ok=True)


def supervise(cfg):
    # 全生命周期持有文件锁。停止只走本目录标记，不按进程名或端口结束其他实例。
    guard = lock()
    if guard is None:
        return
    logging.basicConfig(filename=HOME / 'supervisor.log', format='%(asctime)s %(message)s',
                        encoding='utf-8', level=logging.INFO)
    db = app = keys = None
    try:
        verify_stopped(cfg, starting=True)
        # 旧安装的停机标记为空，新请求始终包含唯一编号。
        if STOP.exists() and STOP.stat().st_size == 0:
            STOP.unlink()
        publish(STATE, json.dumps({'status': 'running'}))
    except Exception:
        guard.close()
        raise
    try:
        keys = credentials()
        while not STOP.exists():
            if db is None or db.poll() is not None:
                stop_java(app)
                app = None
                db = database(cfg)
                logging.info('启动数据库 pid=%s', db.pid)
                wait_for(lambda: check_database(cfg, keys), process=db)
            if app is None or app.poll() is not None:
                app = java_station(cfg, keys)
                logging.info('启动站端 pid=%s', app.pid)
                info = wait_for(lambda: live(cfg), process=app)
                logging.info('正式站就绪 runId=%s', info['runId'])
            time.sleep(1)
    except Exception:
        logging.exception('启动或监护失败')
        raise
    finally:
        try:
            finish_shutdown(cfg, app, db, keys)
        finally:
            guard.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='command', required=True)
    setup = commands.add_parser('install')
    setup.add_argument('site')
    setup.add_argument('mode', choices=['SC', 'S', 'C'])
    setup.add_argument('--port', type=int, default=23306)
    setup.add_argument('--http-port', type=int, default=18080)
    setup.add_argument('--java-home', required=True, type=Path)
    for name in ('start', 'stop', 'restart', 'status', 'admin', 'serve'):
        commands.add_parser(name)
    args = parser.parse_args()
    action = args.command
    if action == 'install':
        return install(args)
    cfg = json.loads(CONFIG.read_text(encoding='utf-8'))
    if action == 'serve':
        return supervise(cfg)
    if action == 'admin':
        if not sys.stdout.isatty():
            raise ValueError('请在本机交互终端查看管理员口令')
        print('admin  ' + credentials()['admin'])
        return
    if action in ('stop', 'restart'):
        stop_station(cfg)
        if action == 'stop':
            print('常驻管理进程已停止')
            return
    if action in ('start', 'restart') and not running():
        verify_stopped(cfg, starting=True)
        worker = launch([PYTHONW, '-I', '-B', 'windows_station.py', 'serve'], 'startup')
        wait_for(running, 15, worker)
    if not running():
        raise RuntimeError('正式站未运行')
    info = wait_for(lambda: live(cfg) if running() else None, 5 if action == 'status' else 65)
    print(f"{info['stationId']} {info['mode']} 正式站 " + ('采集只读' if info['pollingEnabled'] else '建档停采'))
    print(f"http://{HOST}:{cfg['http']}/  MySQL {cfg['schema']}:{cfg['port']}  runId={info['runId']}")


if __name__ == '__main__':
    try:
        main()
    except (ValueError, RuntimeError, OSError, sp.SubprocessError) as exc:
        sys.exit(str(exc))

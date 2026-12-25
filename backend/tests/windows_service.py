"""在独立的临时用户目录和随机端口验证 Windows 常驻站，不创建自启项。"""
import http.client
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
TOOL = ROOT / 'tools' / 'windows_station.py'


def run(*args, success=True):
    result = subprocess.run([sys.executable, '-B', '-X', 'utf8', TOOL, *args],
                            capture_output=True, encoding='utf-8', timeout=120)
    assert (result.returncode == 0) == success, result.stderr
    return result.stdout


def test(folder):
    os.environ['LOCALAPPDATA'] = folder
    sys.path.insert(0, str(TOOL.parent))
    import windows_station as station
    from station_password import update
    assert station.HOME.is_relative_to(folder)
    with socket.socket() as db, socket.socket() as web:
        for endpoint in (db, web):
            endpoint.bind((station.HOST, 0))
        setup = ('install', 'T001', 'SC', '--java-home', os.environ['JAVA_HOME'],
                 '--port', str(db.getsockname()[1]), '--http-port', str(web.getsockname()[1]))
        run(*setup, success=False)
        assert not station.HOME.exists()
    run(*setup)
    run(*setup, success=False)
    run('admin', success=False)
    cfg = json.loads(station.CONFIG.read_text())
    keys = station.credentials()
    for key in ('admin', 'mqtt'):
        keys[key] = station.secrets.token_urlsafe(24)
        update(key, keys[key])
    assert station.credentials() == keys

    def query(statement):
        return station.sql(cfg, 'USE ' + cfg['schema'] + ';' + statement, cfg['user'], keys['db'])
    try:
        assert run('start') == run('start')
        info = station.live(cfg)
        assert not info['pollingEnabled'] and not info['plans']
        grants = query('SHOW GRANTS;')
        assert not any(p in grants for p in (' ALL ', 'CREATE', 'DROP', 'SHUTDOWN', 'GRANT OPTION'))
        conn = http.client.HTTPConnection(station.HOST, cfg['http'], timeout=5)
        conn.request('POST', '/api/v1/session', json.dumps(dict(account='admin', password=keys['admin'])),
                     {'Content-Type': 'application/json'})
        assert conn.getresponse().status == 204
        conn.close()
        count = 'SELECT COUNT(*) FROM station_log;'
        before = int(query(count))
        assert before > 0
        # 仅停止临时实例，验证管理进程在数据库退出后重建站端并继续使用原数据。
        station.sql(cfg, 'SHUTDOWN;', 'station_stop', keys['stop'], True)
        def recovered():
            current = station.live(cfg)
            return current if current and current['runId'] != info['runId'] else None
        info = station.wait_for(recovered)
        assert int(query(count)) >= before
        print('独立临时数据库退出后，后台管理进程恢复数据库及站端通过')
        run('restart')
        assert station.live(cfg)['runId'] != info['runId']
        assert int(query(count)) >= before
        assert query('SELECT COUNT(*) FROM sample_batch;') == '0'
        print('端口冲突保护、重复安装拒绝、单实例、正式身份、授权、登录及同库重启通过')
    finally:
        run('stop')
    receipt = json.loads(station.STATE.read_text())
    assert receipt['request'] and not station.STOP.exists()
    assert receipt == dict(status='stopped', request=receipt['request'], java=0, mysql=0)
    run('stop')
    for endpoint in (cfg['http'], cfg['port']):
        station.check_free(endpoint)
    for file in station.HOME.glob('*.log'):
        log = file.read_text(encoding='utf-8', errors='replace')
        assert not any(v in log for v in keys.values())
        assert '未在 30 秒内结束' not in log
    assert 'Shutdown complete' in (station.HOME / 'mysql.log').read_text(encoding='utf-8')
    print('停止释放两端口，MySQL 正常关闭，日志未出现本次生成的口令')


if __name__ == '__main__':
    with tempfile.TemporaryDirectory(dir=ROOT / 'target') as directory:
        test(directory)

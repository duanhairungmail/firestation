"""在回环地址启动临时 MySQL、JAR 和固定帧 MQTT 对端。--serve 用于人工联调。"""
import http.client
import json
import os
import socket
import subprocess
import sys
import webbrowser
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from p01 import HOST, REPLIES, app, mysql, subscribe, exchange, wait_for
from lab import ADMIN, ROOT, TARGET


def open_client(port):
    if '--desktop' in sys.argv:
        frontend = ROOT.parent / 'frontend'
        electron = frontend / 'node_modules/electron/dist/electron.exe'
        subprocess.Popen([electron, frontend], cwd=frontend,
                         env=dict(os.environ, FIRE_HTTP_PORT=str(port)))
    else:
        webbrowser.open(f'http://{HOST}:{port}/')


def station_running(port):
    # 只检查本站未登录响应，不提交密码或复用另一个客户端的会话。
    conn = http.client.HTTPConnection(HOST, port, timeout=2)
    try:
        conn.request('GET', '/api/v1/station')
        response = conn.getresponse()
        return response.status == 401 and bool(response.getheader('X-Request-Trace-Id'))
    except (OSError, http.client.HTTPException):
        return False
    finally:
        conn.close()


def launch():
    configured = os.environ.get('FIRE_HTTP_PORT')
    if configured:
        port = int(configured)
        if not 1 <= port <= 65535:
            raise ValueError('FIRE_HTTP_PORT 无效')
        open_client(port)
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
        if not (TARGET / 'firestation-0.1.0.jar').is_file():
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


def run(serve=False, on_ready=None):
    with mysql() as (db, _), socket.socket() as listener:
        listener.bind((HOST, 0))
        listener.listen()
        listener.settimeout(15)
        port = listener.getsockname()[1]
        # 固定帧逐条核对读请求，意外下行直接终止夹具。
        with app(db, port, period=3000 if serve else 250, name='integration.log') as api:
            api.login()
            with subscribe(listener, api) as conn:
                if serve:
                    print(f'本机临时模拟站 http://{HOST}:{api.port}/  账号 admin  临时口令 {ADMIN}', flush=True)
                    print('按 Ctrl+C 停止并释放临时实例。', flush=True)
                    if on_ready:
                        on_ready(api.port)
                with ThreadPoolExecutor(max_workers=1) as executor:
                    rounds = 0
                    live = None
                    while serve or rounds < 22 or (live and not live.done()):
                        for i, reply in enumerate(REPLIES):
                            exchange(conn, i, reply)
                        rounds += 1
                        if not serve and rounds == 2:
                            live = executor.submit(browser, api, 'live')
                    live.result()
                wait_for(lambda: all(p['freshSampleId'] for p in api.call('station')['plans']))
            # 主动断开模拟对端，确认站端仍能核对已入库历史，且不再把旧样本标为有效。
            wait_for(lambda: api.call('station')['brokerState'] == 'OFFLINE')
            listener.close()
            browser(api, 'sc')
        for mode in ('c', 's'):
            with app(db, port, mode, name=f'integration-{mode}.log',
                     extra=['--admin.session-lifetime=4s']) as api:
                browser(api, mode)


if __name__ == '__main__':
    try:
        if '--serve' in sys.argv and ('--open' in sys.argv or '--desktop' in sys.argv):
            launch()
        else:
            run('--serve' in sys.argv)
    except KeyboardInterrupt:
        print('临时联调结束')

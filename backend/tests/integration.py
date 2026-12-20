"""在回环地址启动临时 MySQL、JAR 和固定帧 MQTT 对端。--serve 用于人工联调。"""
import json
import socket
import subprocess
import sys
import webbrowser
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from p01 import HOST, REPLIES, app, mysql, subscribe, exchange, wait_for
from lab import ADMIN


def browser(api, mode):
    subprocess.run(['node', Path(__file__).with_suffix('.mjs')],
                   input=json.dumps(dict(port=api.port, password=ADMIN, mode=mode)),
                   text=True, check=True, timeout=90)


def run(serve=False):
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
                    if '--open' in sys.argv:
                        webbrowser.open(f'http://{HOST}:{api.port}/')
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
        run('--serve' in sys.argv)
    except KeyboardInterrupt:
        print('临时联调结束')

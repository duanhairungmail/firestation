"""麒麟 Electron 联调。使用独立 X11 显示、临时 openGauss 和真实应用入口。"""
import base64
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager, nullcontext
from itertools import count
import json
import os
from pathlib import Path
import socket
import subprocess
import tempfile
from threading import Event
from urllib.request import urlopen

import websocket

import kylin
import p01
from lab import ADMIN, HOST, ROOT, TARGET, wait_for

FRONTEND = ROOT.parent / 'frontend'


class Window:
    def __init__(self, ws):
        self.ws = ws
        self.ids = count(1)

    def call(self, method, **params):
        seq = next(self.ids)
        self.ws.send(json.dumps(dict(id=seq, method=method, params=params)))
        while True:
            msg = json.loads(self.ws.recv())
            if msg.get('method') == 'Runtime.exceptionThrown':
                raise AssertionError('渲染进程出现未捕获异常')
            if msg.get('id') == seq:
                assert 'error' not in msg, method
                return msg['result']

    def js(self, expression):
        result = self.call('Runtime.evaluate', expression=expression, returnByValue=True, awaitPromise=True)
        assert 'exceptionDetails' not in result, result.get('exceptionDetails', {}).get('text')
        return result['result'].get('value')

    def expect(self, expression):
        try:
            wait_for(lambda: self.js(expression))
        except TimeoutError:
            raise AssertionError(expression) from None

    def click(self, selector):
        element = f'document.querySelector({json.dumps(selector)})'
        self.expect(f'{element}?.offsetWidth && !{element}.disabled')
        self.js(element + '.click()')

    def button(self, text):
        element = "[...document.querySelectorAll('button')].find(b=>b.offsetWidth && !b.disabled && " \
                  f"b.innerText.trim()==={json.dumps(text)})"
        self.expect('!!' + element)
        self.js(element + '.click()')

    def fill(self, selector, value):
        self.expect(f'!!document.querySelector("{selector}")')
        self.js(f"""(()=>{{const el=document.querySelector("{selector}");
            el.value={json.dumps(value)}; el.dispatchEvent(new Event('input',{{bubbles:true}}))}})()""")

    def screenshot(self, name):
        data = self.call('Page.captureScreenshot', format='png')
        (TARGET / f'electron-{name}.png').write_bytes(base64.b64decode(data['data']))


@contextmanager
def desktop(api, label):
    # 不将数据库专用库注入桌面端。只附加到应用自行加载的页面，禁止测试另行导航。
    env = {k: v for k, v in os.environ.items() if k not in ('LD_PRELOAD', 'LD_LIBRARY_PATH')}
    env['FIRE_HTTP_PORT'] = str(api.port)
    expected = json.loads((FRONTEND / 'package.json').read_text(encoding='utf8'))['devDependencies']['electron']
    with tempfile.TemporaryDirectory() as profile, (TARGET / f'electron-{label}.log').open('w') as log:
        cmd = [env['KYLIN_ELECTRON'], '--user-data-dir=' + profile, '--remote-debugging-port=0', FRONTEND, '--simulation']
        proc = subprocess.Popen(cmd, env=env, stdout=log, stderr=log)
        try:
            active = Path(profile) / 'DevToolsActivePort'

            def page():
                assert proc.poll() is None, f'Electron 提前退出，查看 {log.name}'
                if active.exists() and active.stat().st_size:
                    port = active.read_text().splitlines()[0]
                    with urlopen(f'http://127.0.0.1:{port}/json/list', timeout=4) as response:
                        return next((p for p in json.load(response) if p['type'] == 'page'
                                     and p['url'] == f'http://127.0.0.1:{api.port}/'), None)

            ws = websocket.create_connection(wait_for(page, 35)['webSocketDebuggerUrl'], timeout=10,
                                             suppress_origin=True)
            try:
                w = Window(ws)
                w.call('Runtime.enable')
                w.expect("!!document.querySelector('[data-id]')")
                assert w.js("!document.querySelector('#login')")
                assert 'Electron/' + expected in w.js('navigator.userAgent').split()
                assert w.js("typeof require==='undefined' && typeof process==='undefined'")
                def maximized():
                    windows = subprocess.run(['xdotool', 'search', '--onlyvisible', '--pid', str(proc.pid)],
                                             env=env, stdout=subprocess.PIPE, text=True)
                    for window in windows.stdout.splitlines():
                        state = subprocess.check_output(['xprop', '-id', window, '_NET_WM_STATE'], env=env, text=True)
                        if all('_NET_WM_STATE_MAXIMIZED_' + axis in state for axis in ('HORZ', 'VERT')):
                            return True
                wait_for(maximized)
                print(label, 'Electron', expected, 'visible maximized', w.js('innerWidth+"x"+innerHeight'))
                try:
                    yield w
                except Exception:
                    w.screenshot('failure')
                    raise
                w.js('setTimeout(()=>window.close(),100)')
                assert proc.wait(timeout=12) == 0
                print(label, 'window closed, exit 0')
            finally:
                ws.close()
        finally:
            if proc.poll() is None:
                proc.kill()
                proc.wait(timeout=10)


@contextmanager
def live(listener, api, mode, indexes):
    # 登录和查询期间持续回应匹配的只读请求，确保卡片展示在线样本。
    topic = b'firetopic/sim-' + (b'a' if mode == 'sc' else mode.encode())
    done = Event()

    def collect(conn):
        rounds = 0
        while not done.is_set():
            for i in indexes:
                p01.exchange(conn, i, p01.REPLIES[i], up=topic + b'/up', down=topic + b'/down')
            rounds += 1
        return rounds

    with p01.subscribe(listener, api, up=topic + b'/up') as conn, ThreadPoolExecutor(1) as pool:
        task = pool.submit(collect, conn)
        try:
            wait_for(lambda: task.done() or all(p['freshSampleId'] for p in api.call('station')['plans']))
            if task.done():
                task.result()
            yield
        finally:
            done.set()
            print(mode, 'MQTT rounds', task.result())


def check_module(w, mode, module, restart, batches):
    smoke = module == 'smoke'
    device = 'S-A' if smoke else 'C-A'
    metric = 'temperature' if smoke else 'totalLeakage'
    value = '-3.25' if smoke else '80'
    w.click(f'[data-module={module}]')
    w.expect(f"""!!document.querySelector('[data-id="{device}"]')?.offsetWidth""")
    if smoke:
        w.expect("document.querySelector('.values b')?.innerText==='0' && "
                 "document.querySelector('[data-id]').innerText.includes('-3.25')")
    else:
        w.expect("Array.from(document.querySelectorAll('.loop-tile b'),b=>b.innerText).join()==='75,76,77,78,79,80'")
    if not restart:
        w.expect("document.querySelectorAll('[data-id] .stamps .FRESH').length===2")
        w.screenshot(mode + '-' + module)
    else:
        assert w.js("document.querySelectorAll('[data-id] .stamps .FRESH').length") == 0
    w.click('.device-heading' if smoke else '.loop-tile[data-loop="6"]')
    w.expect(f"document.querySelector('[data-metric={metric}]')?.innerText.includes('{value}')")
    if not smoke:
        assert w.js("document.querySelectorAll('[data-block=C72] tbody tr').length") == 8
        assert w.js("document.querySelector('[data-metric=statusWord4]').innerText.includes('0x0001')")
    w.click(f'[data-history={metric}]')
    # S14 第 2 列是原始字，第 3 列才是温度。C72 对照原始字。
    column = 3 if smoke else 2
    w.expect(f"document.querySelector('#records tbody td:nth-child({column})')?.innerText==='{value}'")
    if not smoke:
        assert w.js("document.querySelector('[aria-label=历史回路]').value") == '6'
    ids = w.js("Array.from(document.querySelectorAll('#records tbody .batch'),b=>b.title)")
    if not restart:
        batches[module] = ids[0]
    else:
        assert batches[module] in ids
    if restart and mode == 'sc':
        w.screenshot(mode + '-' + module + '-history')
    print(mode, module, metric, value, 'history OK', 'after restart' if restart else 'after MQTT')
    w.button('返回详情')
    w.button('返回首页')


def run_mode(db, mode, indexes, modules):
    name = '麒麟桌面站 K-' + mode.upper()
    batches = {}
    for restart in (False, True):
        label = mode + ('-restart' if restart else '-first')
        with socket.socket() as listener:
            listener.bind((HOST, 0))
            listener.listen()
            listener.settimeout(15)
            with kylin.launch(db, listener.getsockname()[1], mode, name=f'station-{label}.log') as api:
                state = api.login()
                assert state['modules'] == modules and state['stationId'] == 'K-' + mode.upper()
                if not restart:
                    first_run = state['runId']
                else:
                    # 第二轮不再发送帧，检查读到的是已保存的数据。
                    assert state['runId'] != first_run and state['name'] == name
                    assert all(p['freshSampleId'] is None for p in state['plans'])
                feed = nullcontext() if restart else live(listener, api, mode, indexes)
                with feed, desktop(api, label) as w:
                    w.click('#sign-in')
                    w.expect("!!document.querySelector('#pass')")
                    w.fill('#pass', ADMIN)
                    w.click('#login button')
                    w.expect("!!document.querySelector('#logout')")
                    w.expect("!!document.querySelector('[data-id]')")
                    assert w.js("Array.from(document.querySelectorAll('[data-module]'),b=>b.dataset.module)") == modules
                    if not restart:
                        w.click('#admin-nav')
                        w.button('编辑站点')
                        w.fill('#profile-name', name)
                        w.button('保存')
                        w.expect("document.body.innerText.includes('站点信息已保存')")
                        assert api.call('station/profile')['fields']['name'] == name
                        w.button('关闭')
                    w.expect("document.querySelector('.summary .site strong')?.innerText===" + json.dumps(name))
                    for module in modules:
                        check_module(w, mode, module, restart, batches)
                    w.click('#logout')
                    w.expect("!!document.querySelector('#sign-in') && !document.querySelector('#login')")
                    assert w.js("fetch('/api/v1/station').then(r=>r.status)") == 401
                    print(label, 'login, modules, profile, logout 401 OK')


if __name__ == '__main__':
    if not __debug__ or os.getenv('FIRE_SIM_CHECK') == '1':
        raise SystemExit('请启用断言并取消 FIRE_SIM_CHECK')
    with kylin.cluster() as (db, query, _, _):
        kylin.prepare(query)
        run_mode(db, 's', [0, 1], ['smoke'])
        run_mode(db, 'c', [2, 3], ['current'])
        run_mode(db, 'sc', [0, 1, 2, 3], ['smoke', 'current'])
    print('PASS Kylin Electron openGauss')

"""可选的麒麟 Chromium 无界面检查，使用独立临时配置和本机调试端口。"""
import base64
import itertools
import json
import os
from pathlib import Path
import subprocess
import tempfile
from urllib.request import urlopen

import websocket
from lab import ADMIN, TARGET, wait_for


def dashboard(api, mode):
    env = {k: v for k, v in os.environ.items() if k not in ('LD_PRELOAD', 'LD_LIBRARY_PATH')}
    with tempfile.TemporaryDirectory() as profile, (TARGET / f'browser-{mode}.log').open('w') as log:
        cmd = [os.environ['KYLIN_BROWSER'], '--headless=new', '--disable-background-networking',
               '--disable-gpu', '--no-first-run', '--remote-debugging-port=0',
               '--user-data-dir=' + profile, 'about:blank']
        proc = subprocess.Popen(cmd, env=env, stdout=log, stderr=log)
        try:
            active = Path(profile) / 'DevToolsActivePort'
            wait_for(lambda: active.exists() and active.stat().st_size)
            endpoint = 'http://127.0.0.1:' + active.read_text().splitlines()[0]
            with urlopen(endpoint + '/json/list', timeout=5) as response:
                page = next(p for p in json.load(response) if p['type'] == 'page')
            ws = websocket.create_connection(page['webSocketDebuggerUrl'], timeout=8, suppress_origin=True)
            try:
                capture(ws, api.port, mode)
            finally:
                ws.close()
        finally:
            proc.terminate()
            proc.wait(timeout=10)


def capture(ws, port, mode):
    ids = itertools.count(1)

    def call(method, **params):
        seq = next(ids)
        ws.send(json.dumps(dict(id=seq, method=method, params=params)))
        while True:
            message = json.loads(ws.recv())
            if message.get('id') == seq:
                assert 'error' not in message, method
                return message['result']

    def evaluate(expression):
        result = call('Runtime.evaluate', expression=expression, returnByValue=True)
        assert 'exceptionDetails' not in result
        return result['result'].get('value')

    call('Emulation.setDeviceMetricsOverride', width=1440, height=900, deviceScaleFactor=1, mobile=False)
    call('Page.navigate', url=f'http://127.0.0.1:{port}/')
    wait_for(lambda: evaluate("!!document.querySelector('[data-id]')"))
    assert evaluate("!document.querySelector('#login')")
    evaluate("document.querySelector('#sign-in').click()")
    wait_for(lambda: evaluate("!!document.querySelector('#pass')"))
    evaluate("const field=document.querySelector('#pass'); field.value=" + json.dumps(ADMIN) +
             "; field.dispatchEvent(new Event('input', {bubbles:true}));document.querySelector('#login button').click()")
    wait_for(lambda: evaluate("!!document.querySelector('#logout')"))
    for module, device in [('smoke', 'S-A'), ('current', 'C-A')]:
        if mode != 'sc' and mode != device[0].lower():
            continue
        if mode == 'sc' and module == 'current':
            evaluate("document.querySelector('[data-module=current]').click()")
        wait_for(lambda: evaluate(f"""!!document.querySelector('[data-id="{device}"]')?.offsetWidth"""))
        assert evaluate("document.body.innerText.includes('麒麟验证站 K-" + mode.upper() + "')")
        image = call('Page.captureScreenshot', format='png')
        (TARGET / f'k-{mode}-{module}.png').write_bytes(base64.b64decode(image['data']))
        print(mode, module, 'Chromium 1440x900 login and dashboard OK')

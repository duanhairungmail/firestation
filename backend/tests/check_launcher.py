"""用独立进程核对两个普通入口和重复启动联调时的端口选择，不打开额外窗口。"""
import os
import sys
from contextlib import redirect_stdout
from io import StringIO
from pathlib import Path
from unittest.mock import patch

import integration
import operations
from launcher import operations_slot

folder = Path(sys.argv[1])
os.environ.pop('FIRE_HTTP_PORT', None)
with operations_slot(folder) as owner:
    assert owner is None, '同一面板不应再建一个站'

with patch.object(integration, 'open_clients') as clients, patch.object(integration, 'run', side_effect=AssertionError):
    for option in ('--desktop', '--open'):
        with patch.object(sys, 'argv', ['integration.py', '--serve', option]), redirect_stdout(StringIO()):
            integration.launch(folder)
    desktop, browser = clients.call_args_list
    assert desktop.args == browser.args
    assert desktop.kwargs == dict(desktop=True, browser=False)
    assert browser.kwargs == dict(desktop=False, browser=True)
    port = desktop.args[0]

# 入口将站端地址交给默认浏览器，将同一端口通过环境变量传给 Electron。
for option, web, desk in [('--both', True, True), ('--desktop', False, True), ('--browser', True, False)]:
    with patch.object(sys, 'argv', ['operations.py', '--serve', option]), \
            patch('launcher.webbrowser.open') as browser_open, patch('launcher.subprocess.Popen') as electron:
        operations.open_client(port)
        assert browser_open.call_count == int(web)
        assert electron.call_count == int(desk)
        if web:
            browser_open.assert_called_once_with(f'http://127.0.0.1:{port}/')
        if desk:
            assert electron.call_args.kwargs['env']['FIRE_HTTP_PORT'] == str(port)
print(port)

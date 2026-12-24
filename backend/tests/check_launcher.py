"""独立进程验证联调站复用及两端的端口选择，不打开额外窗口。"""
from pathlib import Path
import sys
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'simulator'))
from launcher import HOST, open_clients, operations_port, operations_slot

folder = Path(sys.argv[1])
with operations_slot(folder) as owner:
    assert owner is None, '同一面板不应再建一个站'
port = operations_port(folder)
assert port, '未找到正在运行的联调站'
with patch('launcher.webbrowser.open') as browser, patch('launcher.subprocess.Popen') as electron:
    open_clients(port)
    browser.assert_called_once_with(f'http://{HOST}:{port}/')
    electron.assert_called_once()
    assert electron.call_args.args[0][-1] == '--simulation'
    assert electron.call_args.kwargs['env']['FIRE_HTTP_PORT'] == str(port)
print(port)

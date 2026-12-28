"""串行运行模拟站回归。每组测试建立自己的本机临时库，任一失败均返回非零状态。"""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import time
import zipfile

ROOT = Path(__file__).resolve().parents[1]
CASES = {
    'web-desktop': ['tests/integration.py'],
    'connected': ['tests/connected.py'],
    'network': ['tests/network.py'],
    'device-ids': ['tests/device_ids.py'],
    'operations': ['simulator/operations.py'],
    'partner': ['tests/partner.py'],
    'peripherals': ['tests/power.py', '--ui'],
    'floor': ['tests/floor.py', '--ui'],
    'maintenance': ['tests/maintenance.py', '--ui'],
    'operations-ui': ['simulator/operations.py', '--test-ui'],
}


def run():
    if 'JAVA_HOME' not in os.environ:
        raise SystemExit('请设置 JAVA_HOME，并先用 Maven verify 构建默认站端。')
    sys.path.insert(0, str(ROOT/'simulator'))
    from lab import station_archive
    jar = station_archive()
    if not jar.is_file():
        raise SystemExit('请设置 JAVA_HOME，并先用 Maven verify 构建默认站端。')
    with zipfile.ZipFile(jar) as package:
        files = package.namelist()
        if 'BOOT-INF/classes/static/index.html' not in files or any(
                name in files for name in ('BOOT-INF/classes/static/'+page+'.html'
                                           for page in ('demo','prototype','smoke','current'))):
            raise SystemExit('请使用正式站端构建，历史原型另行回归。')
    folder = ROOT / 'target' / time.strftime('simulation-%Y%m%d-%H%M%S')
    folder.mkdir()
    print(folder, flush=True)
    env = dict(os.environ, PYTHONPATH=str(ROOT/'target/py03'))
    env.pop('FIRE_SIM_CHECK', None)
    env.pop('PYTHONOPTIMIZE', None)
    results = {}
    report = dict(archive=jar.name, sha256=hashlib.sha256(jar.read_bytes()).hexdigest(), cases=results)
    for name, args in CASES.items():
        print('START', name, flush=True)
        start = time.monotonic()
        with (folder/(name+'.log')).open('wb') as log:
            code = subprocess.run([sys.executable,'-B','-X','utf8',*args], cwd=ROOT, env=env,
                                  stdout=log, stderr=subprocess.STDOUT).returncode
        results[name] = dict(status='PASS' if code==0 else 'FAIL', exitCode=code,
                             seconds=round(time.monotonic()-start, 2))
        print(name, results[name], flush=True)
        (folder/'results.json').write_text(json.dumps(report,indent=2), encoding='utf-8')
    if hashlib.sha256(jar.read_bytes()).hexdigest() != report['sha256']:
        raise SystemExit('测试期间构建产物已变化，需重新运行。')
    return int(any(item['exitCode'] for item in results.values()))


if __name__ == '__main__':
    sys.exit(run())

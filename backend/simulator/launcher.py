"""本机客户端共用联调站的入口。只发布回环端口，不保存登录口令或会话。"""
from contextlib import contextmanager
import http.client
import os
import subprocess
import webbrowser

from lab import HOST, ROOT, TARGET, wait_for


def open_clients(port, *, browser=True, desktop=True):
    """客户端只连接联调站刚发布的同一端口。"""
    if browser:
        webbrowser.open(f'http://{HOST}:{port}/')
    if not desktop:
        return
    frontend = ROOT.parent / 'frontend'
    electron = frontend / 'node_modules/electron/dist/electron.exe'
    if not electron.is_file():
        print('未安装 Electron，仅打开联调网页和模拟面板。', flush=True)
        return
    subprocess.Popen([electron, frontend, '--simulation'], cwd=frontend,
                     env=dict(os.environ, FIRE_HTTP_PORT=str(port)))


def station_running(port):
    # 不提交口令，只识别未登录的站端响应。
    conn = http.client.HTTPConnection(HOST, port, timeout=2)
    try:
        conn.request('GET', '/api/v1/station')
        response = conn.getresponse()
        return response.status == 401 and bool(response.getheader('X-Request-Trace-Id'))
    except (OSError, http.client.HTTPException):
        return False
    finally:
        conn.close()


def _claim(handle):
    # 约定持锁进程拥有模拟面板。进程意外退出时系统释放文件锁，旧端口随即失效。
    try:
        if os.name == 'nt':
            import msvcrt
            handle.seek(0)
            msvcrt.locking(handle.fileno(), msvcrt.LK_NBLCK, 1)
        else:
            import fcntl
            fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
        return True
    except (PermissionError, BlockingIOError):
        return False


@contextmanager
def operations_slot(folder=TARGET):
    """启动前占用联调槽位。重复启动时只打开客户端，不创建第二套库和模拟器。"""
    folder.mkdir(exist_ok=True)
    with (folder / 'operations.lock').open('a+b') as lock:
        if not _claim(lock):
            yield None
            return
        marker = folder / 'operations.port'
        marker.unlink(missing_ok=True)

        def publish(port):
            temp = marker.with_suffix('.tmp')
            temp.write_text(str(port), encoding='ascii')
            temp.replace(marker)

        try:
            yield publish
        finally:
            marker.unlink(missing_ok=True)


def operations_port(folder=TARGET):
    folder.mkdir(exist_ok=True)
    with (folder / 'operations.lock').open('a+b') as lock:
        def probe():
            if _claim(lock):
                return -1
            try:
                value = (folder / 'operations.port').read_text(encoding='ascii').strip()
            except (FileNotFoundError, UnicodeError):
                return None
            if value.isdigit() and len(value)<=5 and 0<int(value)<=65535 and station_running(int(value)):
                return int(value)
            return None

        try:
            port = wait_for(probe, timeout=90)
        except TimeoutError:
            raise SystemExit('联调面板已启动，但站端尚未就绪，请检查联调窗口。') from None
        return port if port>0 else None

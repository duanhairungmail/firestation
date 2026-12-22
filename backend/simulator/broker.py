"""只启动校验过的 Windows EMQX 独立副本。每次解压到新目录，退出即丢弃保留库。"""
from contextlib import contextmanager
from hashlib import sha256
from pathlib import Path
import os
import re
import secrets
import socket
import subprocess
import tempfile
import time
import zipfile

TARGET = Path(__file__).resolve().parents[1] / "target"
PACKAGE = TARGET / "emqx-4.4.19-otp24.3.4.6-windows-amd64.zip"
SHA256 = "a3ff0ef352c1847a64ddfc0fff17bc698850350bbad38ca6565a40608f54e395"
HOST = "127.0.0.1"


def free_port():
    with socket.socket() as probe:
        probe.bind((HOST, 0))
        return probe.getsockname()[1]


def configure(root, port):
    """去掉默认外网监听、集群发现、管理插件和遥测，仅启用 MQTT 与保留消息。"""
    conf = root / "etc/emqx.conf"
    content = conf.read_text(encoding="utf-8")
    # 连同相应的子项一起移除，避免配置生成器再次创建默认 SSL、WS 或内部监听器。
    content = re.sub(r"^listener\.(?!tcp\.external).*", "", content, flags=re.M)
    dist = free_port()
    for key, value in {
        "listener.tcp.external": f"{HOST}:{port}",
        "node.cookie": secrets.token_hex(24),
        "node.dist_use_interface": HOST,
        "node.dist_listen_min": dist,
        "node.dist_listen_max": dist,
        "rpc.port_discovery": "manual",
        "acl_nomatch": "deny",
    }.items():
        content, n = re.subn("^" + re.escape(key) + " = .*", f"{key} = {value}", content, flags=re.M)
        if n != 1:
            raise ValueError(key)
    conf.write_text(content + f"\nrpc.tcp_server_ip = {HOST}\nrpc.tcp_server_port = {free_port()}\n"
                    "telemetry.enabled = false\n", encoding="utf-8")
    (root / "data/loaded_plugins").write_text("{emqx_retainer, true}.\n")
    # M07 的未知主题只允许模拟端发布；外设专线和联调操作主题逐条授权。
    (root / "etc/acl.conf").write_text(
        '{allow, {client, "firestation-W-SC"}, subscribe, ["firetopic/sim-a/up","firetopic/sim-b/up","firetopic/sim_meter/up","firetopic/sim_io/up"]}.\n'
        '{allow, {client, "firestation-W-SC"}, publish, ["firetopic/sim-a/down","firetopic/sim-b/down","firetopic/sim_meter/down","firetopic/sim_io/down"]}.\n'
        '{allow, {client, "gateway-03"}, subscribe, ["firetopic/sim-a/down","firetopic/sim-b/down","firetopic/sim_meter/down","firetopic/sim_io/down"]}.\n'
        '{allow, {client, "gateway-03"}, publish, ["firetopic/sim-a/up","firetopic/sim-b/up","firetopic/sim-x/up","firetopic/sim_meter/up","firetopic/sim_io/up"]}.\n'
        '{allow, {client, "firestation-W-SC"}, subscribe, ["firetopic/sim-a/ops/up","firetopic/sim-b/ops/up"]}.\n'
        '{allow, {client, "firestation-W-SC"}, publish, ["firetopic/sim-a/ops/down","firetopic/sim-b/ops/down"]}.\n'
        '{allow, {client, "gateway-03"}, subscribe, ["firetopic/sim-a/ops/down","firetopic/sim-b/ops/down"]}.\n'
        '{allow, {client, "gateway-03"}, publish, ["firetopic/sim-a/ops/up","firetopic/sim-b/ops/up"]}.\n'
        '{deny, all}.\n')
    # 对照发行包 bin/emqx.cmd 的 console 路径，直接持有 erl 子进程句柄。
    # 测试结束只回收自己的进程，不调用系统服务、全局 taskkill 或远端管理接口。
    binary = root / "erts-12.3.2.6/bin"
    (binary / "erl.ini").write_text(
        f"[erlang]\nBindir={binary}\nProgname=erl.exe\nRootdir={root}\n".replace("\\", "\\\\"))
    return binary


@contextmanager
def broker():
    if sha256(PACKAGE.read_bytes()).hexdigest() != SHA256:
        raise ValueError("EMQX 发行包校验失败")
    port = free_port()
    with tempfile.TemporaryDirectory(dir=TARGET, prefix="emqx03-") as folder:
        with zipfile.ZipFile(PACKAGE) as package:
            package.extractall(folder)
        root = Path(folder) / "emqx"
        binary = configure(root, port)
        env = {k: v for k, v in os.environ.items() if not k.startswith(("EMQX_", "ERL_", "FIRE_"))}
        env["ERL_FLAGS"] = "-start_epmd false -epmd_module ekka_epmd -proto_dist ekka +S 2:2"
        rel = "releases/4.4.19/emqx"
        subprocess.run([binary / "escript.exe", "bin/cuttlefish", "-i", rel + ".schema",
                        "-c", "etc/emqx.conf", "-d", "data/configs", "generate"],
                       cwd=root, env=env, check=True, stdout=subprocess.DEVNULL)
        config = next((root / "data/configs").glob("*.config"))
        args = next((root / "data/configs").glob("*.args"))
        log = TARGET / "broker03.log"
        with log.open("wb") as output:
            process = subprocess.Popen([binary / "erl.exe", "-noshell", "-boot", "releases/4.4.19/start", "-config", config,
                                        "-args_file", args, "-mnesia", "dir", "'data/mnesia'"],
                                       cwd=root, env=env, stdout=output, stderr=output)
            try:
                until = time.monotonic() + 20
                while process.poll() is None and time.monotonic() < until:
                    try:
                        if b"EMQX 4.4.19 is running now!" not in log.read_bytes():
                            time.sleep(.1)
                            continue
                        with socket.create_connection((HOST, port), .3):
                            break
                    except OSError:
                        time.sleep(.1)
                else:
                    raise RuntimeError(f"独立 EMQX 未能就绪，请检查 {log}")
                yield port, process.pid
            finally:
                if process.poll() is None:
                    process.terminate()
                process.wait(timeout=10)


if __name__ == "__main__":
    with broker() as (port, pid):
        print("EMQX", port, pid, flush=True)
        time.sleep(2)

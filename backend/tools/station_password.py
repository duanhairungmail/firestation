"""仅在本机交互终端设置本站 admin 或预留的 MQTT 账号口令。"""
import argparse
from getpass import getpass
import json
import sys

from windows_station import CONFIG, VAULT, credentials, lock, protect


def update(key, password):
    if key not in ('admin', 'mqtt') or not 16 <= len(password) <= 128 or not password.strip():
        raise ValueError('请使用 16～128 位非空口令')
    guard = lock()
    if guard is None:
        raise ValueError('请先停止本站，再设置口令')
    with guard:
        keys = credentials()
        keys[key] = password
        # 先验证加密副本，再原子替换，保留数据库和其他账号的原凭据。
        pending = VAULT.with_suffix('.new')
        pending.write_bytes(protect(json.dumps(keys).encode()))
        if json.loads(protect(pending.read_bytes(), True)) != keys:
            raise ValueError('凭据自检失败，原文件未修改')
        pending.replace(VAULT)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('key', choices=['admin', 'mqtt'])
    key = parser.parse_args().key
    if not (sys.stdin.isatty() and sys.stdout.isatty()):
        sys.exit('请使用本机交互终端')
    cfg = json.loads(CONFIG.read_text(encoding='utf-8'))
    account = 'admin' if key == 'admin' else cfg['mqtt']
    print(f"仅修改 {cfg['site']} 站端保存的 {account} 口令，MQTT Broker 需另行配置。")
    password = getpass('新口令（16～128 位） ')
    if password != getpass('重复新口令 '):
        sys.exit('两次输入不一致')
    try:
        update(key, password)
    except ValueError as error:
        sys.exit(str(error))
    print('口令已更新，下次启动生效。')

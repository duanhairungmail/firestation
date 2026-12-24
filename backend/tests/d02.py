"""阶段 02 真 MySQL 回归。临时实例由 p01.mysql 创建。本脚本不接受外部地址和口令。"""
import os
import select
import socket
import subprocess
import time
import xml.etree.ElementTree as ET

from p01 import (DB_SECRET, HOST, JAVA, REPLIES, TARGET, app, exchange, mysql, subscribe, wait_for)

# C72 地址 75~77 分别为 0、32768、65535，其余字和 CRC 独立固定。
HIGH = ('02038200480049004a00008000ffff004e004f0050005100520053005400550056005700580059005a005b005c'
        '005d005e005f0060006100620063006400650066006700680069006a006b006c006d006e006f007000710072'
        '0073007400750076007700780079007a007b007c007d007e007f008000810082008300840085008600870088481c')


def cases(port):
    # 复用本次 verify 的精确测试类路径，无需把测试代码或 JUnit 打进生产 JAR。
    report = ET.parse(TARGET / 'surefire-reports/TEST-cn.firestation.StationCatalogTest.xml')
    cp = report.find(".//property[@name='java.class.path']").attrib['value']
    env = dict(os.environ, FIRE_DB_USER='p01', FIRE_DB_PASSWORD=DB_SECRET)
    subprocess.run([JAVA, '-cp', cp, 'cn.firestation.DatabaseCases', str(port), *REPLIES, HIGH],
                   env=env, check=True)


def run():
    with mysql(allow_restart=True) as (db_port, sql, offline, resume), socket.socket() as listener:
        def query(statement):
            return sql('USE firestation_sim_sc; ' + statement).stdout.strip()

        print('MySQL', query('SELECT VERSION()'), flush=True)
        cases(db_port)
        explain(query)
        outage(db_port, listener, query, offline, resume, app)


def explain(query):
    ids = ",".join("'" + key + "'" for key in query("SELECT sample_id FROM latest_block").split())
    for statement in (
        "SELECT * FROM sample_batch WHERE device_id='C-A' AND block_code='C72' "
        "AND received_at>=1797673000000 AND received_at<1797673000020 AND block_seq<=5 "
        "ORDER BY received_at DESC,block_seq DESC,sample_id DESC LIMIT 2",
        "SELECT * FROM sample_batch WHERE sample_id IN (SELECT sample_id FROM latest_block "
        "WHERE device_id IN ('S-A','C-A')) ORDER BY device_id,block_code",
        f"SELECT * FROM sample_value WHERE sample_id IN ({ids}) ORDER BY sample_id,address",
        "SELECT * FROM sample_batch b WHERE device_id='C-A' AND block_code='C72' "
        "AND received_at>=1797673000000 AND received_at<1797673000020 AND block_seq<=5 "
        "AND EXISTS (SELECT 1 FROM sample_value v WHERE v.sample_id=b.sample_id AND v.scope_no=6) "
        "ORDER BY received_at DESC,block_seq DESC,sample_id DESC LIMIT 2"
    ):
        print(query('EXPLAIN ' + statement), flush=True)


def outage(db_port, listener, query, offline, resume, launch):
    # 打包应用在已有 D01~06 历史的库上启动。收到 S01 后停掉临时实例，
    # 让下一笔 S14 落在停库窗口。恢复沿用同一数据目录，缺失的 S14 永远不能补造。
    listener.bind((HOST, 0))
    listener.listen()
    listener.settimeout(12)
    with launch(db_port, listener.getsockname()[1]) as client:
        client.login()
        with subscribe(listener, client) as conn:
            exchange(conn, 0, REPLIES[0])
            wait_for(lambda: client.call('station')['plans'][0]['freshSampleId'])
            print('D07 before', query("SELECT block_code,block_seq FROM latest_block"), flush=True)
            # 同站两块之间有 G。确认 S14 已下发才断库，避免提前触发发送前的序号查询失败。
            exchange(conn, 1, REPLIES[1], before_reply=offline)
            wait_for(lambda: client.call('station')['pausedBuses'] == ['L1'])
            assert all(p['freshSampleId'] is None for p in client.call('station')['plans'])
            client.call('devices/S-A/frames', status=503)
            assert not select.select([conn], [], [], .5)[0], '断库仍在下发'
            print('D07 paused', int(time.time()*1000), flush=True)
            resume()
            exchange(conn, 0, REPLIES[0])
            wait_for(lambda: client.call('station')['plans'][0]['freshSampleId'])
            rows = client.call('devices/S-A/frames')
            assert rows[0]['block'] == 'S01' and rows[0]['blockSeq'] == 4
            assert query("SELECT block_seq FROM latest_block WHERE block_code='S14'") == '3'
            assert query("SELECT COUNT(*) FROM sample_batch") == '11'
            assert query("SELECT COUNT(*) FROM sample_value") == '162'
            assert query("SELECT COUNT(*) FROM latest_block") == '4'
            gap = query("SELECT started_at,ended_at FROM acquisition_event e WHERE reason='STORAGE_GAP' "
                        "AND NOT EXISTS(SELECT 1 FROM sample_batch b WHERE b.request_id=e.request_id)")
            start, end = map(int, gap.split())
            assert start < rows[0]['sentAt'] <= rows[0]['receivedAt'] <= end
            assert client.call('station')['lines']['L1']['recoveredAt'] == end
            print('D07 gap', start, end, 'new', rows[0]['receivedAt'], '11/162/4 OK', flush=True)


if __name__ == '__main__':
    run()

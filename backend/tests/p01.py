"""阶段 01 的进程级回归。仅使用 Python 标准库和本机已有的 MySQL、Java 21。
每次在 target 下创建新的临时实例。MQTT 对端仅实现本用例所需的报文子集。
"""
import base64
import json
from pathlib import Path
import select
import socket
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'simulator'))
from lab import DB_SECRET, HOST, JAVA, TARGET, app, mysql, wait_for


# 固定帧来自分册 03。测试端不调用站端的 CRC、编码或点表逻辑。
REQUESTS = ['010400010001600a', '0104000e0004900a', '02030048004105df', '020300000006c5fb']
REPLIES = ['0104020000b930', '0104080001014500000960feab',
           '02038200480049004a004b004c004d004e004f0050005100520053005400550056005700580059005a005b005c005d005e005f0060006100620063006400650066006700680069006a006b006c006d006e006f0070007100720073007400750076007700780079007a007b007c007d007e007f008000810082008300840085008600870088694c',
           '02030c0000000000000000000100020070']
UP = b'firetopic/sim-a/up'
DOWN = b'firetopic/sim-a/down'


def packet(conn):
    def take(count):
        buf = bytearray()
        while len(buf) < count:
            chunk = conn.recv(count - len(buf))
            if not chunk:
                raise EOFError('MQTT 连接提前关闭')
            buf.extend(chunk)
        return bytes(buf)
    kind, size = take(2)
    assert size < 128  # 站端本用例的 CONNECT、SUBSCRIBE、PUBLISH 均为短包
    return kind, take(size)


def subscribe(listener, client, *, up=UP):
    conn, _ = listener.accept()
    conn.settimeout(6)
    kind, body = packet(conn)
    assert kind == 0x10 and body[7] == 2  # clean session，无遗嘱
    conn.sendall(bytes.fromhex('20020000'))
    kind, body = packet(conn)
    assert kind == 0x82 and body[4:] == up + b'\x00'
    assert client.call('station')['brokerState'] == 'OFFLINE'
    conn.sendall(b'\x90\x03' + body[:2] + b'\x00')
    wait_for(lambda: client.call('station')['brokerState'] == 'SUBSCRIBED')
    assert all(p['freshSampleId'] is None for p in client.call('station')['plans'])
    return conn


def exchange(conn, index, response, retained=False, *, before_reply=None, up=UP, down=DOWN):
    kind, payload = packet(conn)
    assert kind == 0x30 and payload == len(down).to_bytes(2, 'big') + down + bytes.fromhex(REQUESTS[index])
    # D07 需要区分发送前读库失败和已发出请求的提交失败。下行逐字核实后才注入断库。
    if before_reply is not None:
        before_reply()
    data = len(up).to_bytes(2, 'big') + up + bytes.fromhex(response)
    size = len(data)
    length = bytes([size]) if size < 128 else bytes([size % 128 + 128, size // 128])
    conn.sendall(bytes([0x31 if retained else 0x30]) + length + data)


def run():
    history = 'devices/S-A/frames'
    with mysql() as (db_port, sql), socket.socket() as listener:
        listener.bind((HOST, 0))
        mqtt_port = listener.getsockname()[1]
        listener.settimeout(10)
        for mode, module, hidden in [('s', 'smoke', 'C-A'), ('c', 'current', 'S-A')]:
            with app(db_port, mqtt_port, mode) as client:
                state = client.login()
                assert state['modules'] == [module] and len(state['plans']) == 2
                client.call(f'devices/{hidden}/frames', status=404)
                client.call('session', 'DELETE', status=204)
                client.call('station', status=401)
                print('P01', state['stationId'], module, 'OK', flush=True)

        def update(version):
            sql(f'UPDATE firestation_sim_sc.station SET schema_version={version};')
        update(3)
        with app(db_port, mqtt_port, failure='schema_version=2'):
            print('P02 schema_version=3 rejected', flush=True)
        update(2)

        with app(db_port, mqtt_port) as client:
            state = client.login()
            assert state['brokerState'] == 'OFFLINE' and client.call(history) == []
            assert [p['block'] for p in state['plans']] == ['S01', 'S14', 'C72', 'C00']
            listener.listen()
            with subscribe(listener, client) as conn:
                for index, response in enumerate(REPLIES):
                    exchange(conn, index, response)
                wait_for(lambda: all(p['freshSampleId'] for p in client.call('station')['plans']))
                rows = client.call(history) + client.call('devices/C-A/frames')
                assert len(rows) == 4
                for row in rows:
                    frame = base64.b64decode(row['rawFrame']).hex()
                    assert frame == REPLIES[['S01', 'S14', 'C72', 'C00'].index(row['block'])]
                    assert row['runId'] == state['runId'] and row['busId'] == 'L1'
                    stored = sql("SELECT HEX(raw_frame) FROM firestation_sim_sc.sample_batch WHERE sample_id='"
                                 + row['sampleId'] + "';").stdout.strip()
                    assert stored.lower() == frame
                print('P01 P04 W-SC', [r['block'] for r in rows], 'OK', flush=True)
                print('TRACE', json.dumps(rows[0]), flush=True)
            wait_for(lambda: client.call('station')['brokerState'] == 'OFFLINE')
            assert len(client.call(history)) == 2
            with subscribe(listener, client) as conn:
                exchange(conn, 0, REPLIES[0])
                wait_for(lambda: len(client.call(history)) == 3)
                # 用临时库的触发器制造真实 INSERT 失败。保留前三条，不能用失败帧续期。
                sql("USE firestation_sim_sc; CREATE TRIGGER reject_insert BEFORE INSERT ON sample_batch "
                    "FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='p01_test';")
                exchange(conn, 1, REPLIES[1])
                wait_for(lambda: client.call('station')['pausedBuses'] == ['L1'])
                assert all(p['freshSampleId'] is None for p in client.call('station')['plans'])
                assert len(client.call(history)) == 3
                assert not select.select([conn], [], [], .4)[0], '存储故障期间出现下行'
                sql('DROP TRIGGER firestation_sim_sc.reject_insert;')
                exchange(conn, 0, REPLIES[0])
                wait_for(lambda: len(client.call(history)) == 4)
                assert client.call(history)[0]['block'] == 'S01'
                assert client.call('station')['pausedBuses'] == []
                print('SQL rollback -> paused -> new poll OK', flush=True)
                # 对下一笔请求只给保留帧。既不能提交，也不能刷新 S14。
                exchange(conn, 1, REPLIES[1], retained=True)
                # 等到真实截止点，验证超时仅产生异常事件。此时 S01 仍是已提交新批次。
                wait_for(lambda: sql("SELECT COUNT(*) FROM firestation_sim_sc.acquisition_event "
                                     "WHERE reason='TIMEOUT';").stdout.strip() == '1')
                assert client.call('station')['plans'][0]['freshSampleId']
                assert sql("SELECT block_seq FROM firestation_sim_sc.latest_block WHERE block_code='S14';").stdout.strip() == '1'
                print('D05 retained frame -> timeout, S14 unchanged OK', flush=True)
                assert len(client.call(history)) == 4
                assert client.call('station')['plans'][1]['freshSampleId'] is None
        listener.close()
        with app(db_port, mqtt_port) as client:
            restart = client.login()
            assert restart['runId'] != state['runId'] and restart['brokerState'] == 'OFFLINE'
            assert all(p['freshSampleId'] is None for p in restart['plans'])
            assert len(client.call(history)) == 4
            print('P03 offline -> SUBACK -> disconnect -> SUBACK -> restart OK', flush=True)


if __name__ == '__main__':
    run()

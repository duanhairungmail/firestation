"""在线联调。独立 EMQX + 模拟网关 + 站端 JAR + 临时 MySQL，使用两个独立客户端。"""
import csv
import json
import re
import subprocess
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from threading import Event

from p01 import app, mysql, TARGET
from lab import ADMIN
from broker import broker
from gateway import Gateway, TraceRecorder
from scenario import LINES, REQUESTS, FrameFactory, seal


class Rack:
    """只接受测试接线表中四种读块。同址跨线用不同原始字，能从页面和数据库辨别串线。"""
    def __init__(self):
        self.pending = []
        self.expected = {}
        for bus, smoke, meters in [('L1', [1], [2]), ('L2', [1, *range(3, 18)], [2, *range(18, 23)])]:
            for block, request in REQUESTS.items():
                for slave in smoke if block.startswith('S') else meters:
                    address = bytes([slave])
                    frame = seal(address + bytes.fromhex(request)[1:-2])
                    body = bytearray(address + FrameFactory.response(bus, block)[1:-2])
                    if block == 'C72' and bus == 'L2':
                        # 总泄漏电流在地址 75～80，每台表用不同的高位。
                        for n in range(6):
                            offset = 3 + (3 + n) * 2
                            body[offset:offset+2] = (slave * 100 + n + 1).to_bytes(2, 'big')
                    self.expected[LINES[bus]+'down', frame] = (bus, block, seal(body))

    def receive(self, topic, frame):
        if (topic, frame) not in self.expected:
            raise ValueError('非预期下行')
        bus, block, reply = self.expected[topic, frame]
        meta = dict(bus=bus, slave=frame[0], block=block)
        self.pending.append((LINES[bus]+'up', reply, meta))
        return meta

    def due(self):
        while self.pending:
            yield self.pending.pop(0)


def check(folder, db, sql, port, trace):
    def query(statement):
        return sql('USE firestation_sim_sc; ' + statement).stdout.strip().splitlines()

    # 独立 EMQX 测试的 ACL 只允许 sim-a 和 sim-b。补齐旧网关的串口，验证主题保持不变。
    query("INSERT INTO gateway VALUES ('GW2','W-SC','sim-b','firetopic/sim-b/up','firetopic/sim-b/down')")
    with app(db, port, name='connected.log', period=800, extra=['--station.expiry-ms=12000']) as api:
        state = api.login()
        assert state['simulation'] and not state['operationsEnabled']
        subprocess.run(['node', Path(__file__).with_suffix('.mjs'), folder], check=True, timeout=150,
                       input=json.dumps(dict(port=api.port, password=ADMIN)), text=True)
        ui = json.loads((folder/'ui.json').read_text(encoding='utf-8'))
        inventory = api.call('network')
        cid = next(d['id'] for d in inventory['devices'] if d['code']=='C-B')
        assert len(inventory['devices']) == 24 and len(api.call('current/loops')) == 42
        assert api.call('station')['name'] == '双线模拟站'
        assert api.call(f'devices/{cid}/loops/3')['location'] == '东楼三层'
        assert api.call('devices/C-A/loops/3')['location'] == ''
        # 每次保存追踪号必须与实际事务一一对应，包括由桌面端提交的位置。
        writes = query('SELECT request_id FROM network_change UNION ALL SELECT request_id FROM station_profile')
        assert sorted(writes) == sorted(ui['writes']) and len(set(writes)) == len(writes)
        with (folder/'history.csv').open(encoding='utf-8-sig', newline='') as stream:
            rows = list(csv.reader(stream))[1:]
        assert rows and len(rows) == len(ui['samples'])
        for row, sample in zip(rows, ui['samples']):
            assert re.fullmatch('[a-f0-9-]{36}', sample)
            assert row[:3] == ['C-B','C72','3'] and row[6] == ui['historyTrace'] and row[15] == sample
            assert row[8] == '203'
            assert query("SELECT b.device_id,d.gateway_id,b.slave_addr,v.raw_uint16 FROM sample_batch b JOIN device d ON d.device_id=b.device_id "
                         "JOIN sample_value v ON b.sample_id=v.sample_id WHERE b.sample_id='" + sample +
                         "' AND v.scope_no=3 AND v.metric_key='totalLeakage'") == [f'{cid}\tGW2\t2\t203']
        assert not any(r['event']=='FAIL' for r in trace.rows)
        requests = {(r['bus'], r['slave'], r['block']) for r in trace.rows if r['event']=='down'}
        assert len(requests) == 48, requests
        print('PASS 实时双线、跨端冲突重读、17 台极早期和 42 路分页、审计及历史 CSV 对账', len(writes), len(rows), flush=True)
    with app(db, port, name='connected-restart.log') as api:
        restored = api.login()
        assert restored['runId'] != state['runId'] and restored['name'] == '双线模拟站'
        assert restored['networkRevision'] == inventory['revision'] and len(restored['plans']) == 48
        assert api.call(f'devices/{cid}/loops/3')['alias'] == '照明'
        assert api.call(f'devices/{cid}/loops/3')['location'] == '东楼三层'
        result = dict(mysql=query('SELECT VERSION()')[0], mqtt='EMQX 4.4.19', station=restored['stationId'],
                      revision=restored['networkRevision'], blocks=len(requests), writes=len(writes),
                      historyRows=len(rows), restart=True, result='PASS')
        (folder/'result.json').write_text(json.dumps(result, indent=2), encoding='utf-8')
        print('PASS 重启后站名、线路、采集计划和回路资料一致', flush=True)


def run():
    if not __debug__:
        raise RuntimeError('请保留 Python 断言')
    folder = TARGET / time.strftime('connected-%Y%m%d-%H%M%S')
    folder.mkdir()
    print(folder, flush=True)
    trace = TraceRecorder(folder/'mqtt.jsonl')
    with mysql() as (db, sql), broker() as (port, _), Gateway(port, 'M08', trace, runner=Rack()) as gw:
        stop = Event()
        def serve():
            while not stop.is_set():
                gw.tick()
        with ThreadPoolExecutor(1) as pool:
            job = pool.submit(serve)
            try:
                check(folder, db, sql, port, trace)
            finally:
                stop.set()
                job.result()


if __name__ == '__main__':
    run()

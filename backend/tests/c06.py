"""阶段 06。只通过回环 MQTT 注入，使用独立地址表比对 MySQL、站端 HTTP 和浏览器 DOM。"""
import csv
import json
import socket
import struct
import subprocess
import time
from contextlib import contextmanager
from decimal import Decimal

from p01 import packet
from lab import ROOT, TARGET, HOST, ADMIN, app, mysql, wait_for
from scenario import REQUESTS, seal

# 分册 B02 逐行抄录。这里不能调用站端映射或用 n 计算基波起点。
MATRIX = [[75,81,87,93,94,95,96,97], [76,82,88,98,99,100,101,102],
          [77,83,89,103,104,105,106,107], [78,84,90,108,109,110,111,112],
          [79,85,91,113,114,115,116,117], [80,86,92,118,119,120,121,122]]
KEYS = ['totalLeakage','resistiveLeakage','powerFactor','fundamental','h3','h5','h7','h9']
WAVE = [(0,0,'0.000','0.00'),(1000,1000,'1.000','10.00'),(32767,32767,'32.767','327.67'),
        (32768,-32768,'-32.768','327.68'),(65535,-1,'-0.001','655.35')]
BASE = list(range(72,137))
STATUS = [0,0,0,0,1,2]
EXCEPTION = seal(bytes.fromhex('028302'))


def frame(words, slave=2):
    return seal(bytes([slave,3,len(words)*2]) + struct.pack(f'>{len(words)}H', *words))


def trace(case, **fields):
    with (folder/'trace.jsonl').open('a', encoding='utf-8') as output:
        print(json.dumps(dict(case=case, utcMs=time.time_ns()//1_000_000, **fields), ensure_ascii=False), file=output)


def report(name, header, rows):
    with (folder/name).open('w', encoding='utf-8-sig', newline='') as output:
        writer = csv.writer(output, delimiter='\t')
        writer.writerow(header.split())
        writer.writerows(rows)


def latest(api, device='C-A'):
    data = api.call(f'devices/{device}/latest')
    assert data['deviceId'] == device
    return data['blocks']


def history(api, block='C72', device='C-A'):
    return api.call(f'devices/{device}/history?limit=50&block={block}')['items']


@contextmanager
def connect(listener):
    listener.listen()
    conn, _ = listener.accept()
    with conn:
        conn.settimeout(8)
        assert packet(conn)[0] == 0x10
        conn.sendall(bytes.fromhex('20020000'))
        kind, body = packet(conn)
        assert kind == 0x82 and body[4:] == b'firetopic/sim-c/up\x00'
        conn.sendall(b'\x90\x03' + body[:2] + b'\x00')
        yield conn


def exchange(conn, case, block, data, slave=2):
    kind, body = packet(conn)
    request = bytes.fromhex(REQUESTS[block])
    if slave == 3:
        request = seal(b'\x03' + request[1:-2])
    down = b'firetopic/sim-c/down'
    assert kind == 0x30 and body == len(down).to_bytes(2) + down + request, (case,block,body.hex())
    up = b'firetopic/sim-c/up'
    payload = len(up).to_bytes(2) + up + data
    # C72 报文跨过 MQTT 单字节剩余长度上限。不能将 RTU 的 0x82 当作 MQTT 长度。
    n = len(payload)
    size = bytes([n]) if n < 128 else bytes([128+n%128,n//128])
    conn.sendall(b'\x30'+size+payload)
    trace(case, block=block, request=request.hex(), response=data.hex())


def raw(reading):
    return {p['address']:p['raw'] for p in reading['points']}


def run(db, sql):
    def query(statement):
        return sql('USE firestation_sim_c; '+statement+';').stdout.strip()

    # 禁用第三路验证标记，不删映射。仅写临时库的配置，所有有效批次必须由实际调度产生。
    query('UPDATE device_loop SET enabled=0 WHERE loop_no=3; UPDATE bus SET timeout_ms=850,guard_ms=130')
    extra = ['--station.timeout-ms=850','--station.guard-ms=130','--station.expiry-ms=60000']
    with socket.socket() as listener:
        listener.bind((HOST,0))
        listener.settimeout(10)
        with app(db,listener.getsockname()[1],'c',period=1150,extra=extra,name='c06.log') as api:
            api.call('devices/C-A/latest',status=401)
            api.call('devices/C-A/history?block=C72',status=401)
            info = api.login()
            api.call('devices/S-A/latest',status=404)
            api.call('devices/C-A/history?block=S14',status=403)
            assert [p['block'] for p in info['plans']] == ['C72','C00']
            trace('station',mysql=query('SELECT VERSION()'),runId=info['runId'],timings=[1150,850,130,60000])
            before = latest(api)
            assert all(v['freshness']=='UNKNOWN' and all(p['raw'] is None for p in v['reading']['points']) for v in before)
            assert [len(v['reading']['points']) for v in before] == [48,2]
            with connect(listener) as conn:
                def cycle(case, loops, status, fault=None):
                    nonlocal before
                    # 每轮两笔下行。无效响应必须保持原批次、全量明细与接收时间完全不变。
                    inputs = [loops,status]
                    count = int(query('SELECT COUNT(*) FROM sample_batch'))
                    def events():
                        return int(query(f"SELECT COUNT(*) FROM acquisition_event WHERE reason='{fault}'"))
                    previous = events() if fault else 0
                    exchange(conn,case,'C72',loops if isinstance(loops,bytes) else frame(loops))
                    exchange(conn,case,'C00',status if isinstance(status,bytes) else frame(status))
                    def done():
                        rows = latest(api)
                        for i,data in enumerate(inputs):
                            if isinstance(data,bytes):
                                if rows[i]['freshness'] != 'LAST_KNOWN': return False
                            elif rows[i]['reading']['sampleId'] == before[i]['reading']['sampleId']: return False
                        if fault and events() != previous+1:
                            return False
                        return rows
                    # 反向注入损坏 C00 时须等本次超时，不能把上轮 LAST_KNOWN 当作新结果。
                    if isinstance(status,bytes):
                        expected = 'EXCEPTION_2' if status == EXCEPTION else 'TIMEOUT'
                        wait_for(lambda: latest(api)[1]['reason']==expected,3)
                    rows = wait_for(done,3)
                    accepted = 0
                    for i,data in enumerate(inputs):
                        reading = rows[i]['reading']
                        if isinstance(data,bytes):
                            assert reading == before[i]['reading']
                            continue
                        accepted += 1
                        assert rows[i]['freshness']=='FRESH'
                        assert reading['ruleVersion']=='CURRENT-RAW-R1'
                        assert len(reading['points']) == (48 if i==0 else 2)
                        assert raw(reading) == (dict(zip(range(75,123),data[3:51])) if i==0 else {4:data[4],5:data[5]})
                        if i:
                            assert all(p['scopeNo']==0 and p['hex']==f"0x{p['raw']:04X}" and
                                       p['legacyValue'] is None and p['protocolValue'] is None for p in reading['points'])
                        assert history(api,reading['block'])[0] == reading
                    assert int(query('SELECT COUNT(*) FROM sample_batch')) == count+accepted
                    trace(case, outcome=[dict(id=v['reading']['sampleId'],time=v['reading']['receivedAt'],
                          state=v['freshness'],reason=v['reason'],raw=raw(v['reading'])) for v in rows])
                    before = rows
                    return [v['reading'] for v in rows]

                first,a = cycle('C-T01',BASE,STATUS)
                same,b = cycle('C-T02',EXCEPTION,[0,0,0,0,2,1],'EXCEPTION_2')
                assert same == first and history(api,'C00') == [b,a]
                assert [p['metric'] for p in b['points']] == ['statusWord4','statusWord5']
                assert query("SELECT COUNT(*) FROM sample_value WHERE scope_no=0") == '4'
                print('C-T02 PASS',flush=True)
                waves = []
                for expected in WAVE:
                    words = BASE.copy()
                    words[21] = expected[0]
                    reading,_ = cycle('C-T03',words,STATUS)
                    waves.append(reading['sampleId'])
                for r in history(api)[:5]:
                    p = next(p for p in r['points'] if p['scopeNo']==1 and p['metric']=='fundamental')
                    assert (p['raw'],p['legacyShort'],format(p['legacyValue'],'.3f'),format(p['protocolValue'],'.2f')) == WAVE[waves.index(r['sampleId'])]
                assert history(api) == history(api)
                baseline,_ = cycle('C-T04',BASE,STATUS)
                words = BASE.copy()
                words[46] = 60001
                sixth,_ = cycle('C-T04',words,STATUS)
                assert [k for k,v in raw(sixth).items() if raw(baseline)[k]!=v] == [118]
                assert next(p for p in sixth['points'] if p['raw']==60001)['scopeNo']==6
                words[51:53] = [30001,30002]
                holes,_ = cycle('C-T04',words,STATUS)
                assert raw(sixth)==raw(holes) and history(api)[:3]==[holes,sixth,baseline]
                for r,hidden in [(sixth,(123,124)),(holes,(30001,30002))]:
                    binary = bytes.fromhex(query(f"SELECT HEX(raw_frame) FROM sample_batch WHERE sample_id='{r['sampleId']}'"))
                    assert binary[2]==0x82 and len(binary)==135 and binary[95:97]==struct.pack('>H',60001)
                    # 帧头占三字节。122 是下标 50，从帧内偏移 103 起，接下来才是两处空位。
                    assert binary[103:111]==struct.pack('>HHHH',122,*hidden,125)
                print('C-T04 PASS',flush=True)

                def faults(words):
                    good = frame(words)
                    return [(frame(words[:-1]),'BYTE_COUNT'),(good[:-1]+bytes([good[-1]^1]),'BAD_CRC'),(EXCEPTION,'EXCEPTION_2')]
                for n,(payload,reason) in enumerate(faults(BASE)):
                    cycle('C-T05',payload,[0,0,0,0,7,n],reason)
                for n,(payload,reason) in enumerate(faults(STATUS)):
                    cycle('C-T05',[*BASE[:3],800+n,*BASE[4:]],payload,reason)
                events = query('SELECT reason,SUM(event_count) FROM acquisition_event GROUP BY reason')
                counts = {name:int(total) for name,total in (line.split() for line in events.splitlines())}
                assert counts == dict(BYTE_COUNT=2,BAD_CRC=2,EXCEPTION_2=3,DAMAGED_C72=2,TIMEOUT=2),counts
                trace('C-T05',events=counts)
                print('C-T05 PASS',flush=True)
                _,unknown = cycle('C-T07',BASE,[0,0,0,0,32768,16384])
                sample,full = cycle('C-T07',BASE,[0,0,0,0,65535,65535])
            listener.close()
            wait_for(lambda: api.call('station')['brokerState']=='OFFLINE')
            offline = latest(api)
            assert [v['reading'] for v in offline] == [sample,full] and history(api,'C00')[:2]==[full,unknown]
            assert all(v['freshness']=='LAST_KNOWN' and v['reason']=='OFFLINE' for v in offline)
            trace('C-T07',offline=[v['reason'] for v in offline],status=full)
            print('C-T07 PASS',flush=True)
            compare(api,query,sample,waves)
    two_devices(db,query,extra)


def compare(api,query,sample,waves):
    # 断线后固定数据库与页面快照，最后一个标准地址批次可同时核对 B02 和最后有效时间。
    result = subprocess.run(['node',ROOT/'tests/current-browser.mjs',folder],check=True,
        input=json.dumps(dict(port=api.port,password=ADMIN,sample=sample['sampleId'],waves=waves)),
        stdout=subprocess.PIPE,text=True,encoding='utf-8')
    dom = json.loads(result.stdout)
    (folder/'browser.json').write_text(json.dumps(dom,ensure_ascii=False,indent=2),encoding='utf-8')
    sid = sample['sampleId']
    assert history(api)[0]==sample
    sql = query("SELECT b.device_id,v.scope_no,v.metric_key,v.address,v.raw_uint16,v.rule_version,HEX(b.raw_frame) "
                f"FROM sample_value v JOIN sample_batch b USING(sample_id) WHERE v.sample_id='{sid}'")
    db = [line.split() for line in sql.splitlines()]
    assert len(db)==48 and len(dom['matrix'])==6
    rows = []
    for n,expected in enumerate(MATRIX,1):
        for i,(key,address) in enumerate(zip(KEYS,expected,strict=True)):
            p = next(p for p in sample['points'] if p['scopeNo']==n and p['metric']==key)
            device,scope,metric,addr,value,version,frame_hex = next(r for r in db if int(r[3])==address)
            assert [device,int(scope),metric,version] == ['C-A',n,key,'CURRENT-RAW-R1']
            assert p['enabled'] == (n!=3)
            assert bytes.fromhex(frame_hex)==frame(BASE)
            cell = dom['matrix'][n-1][i+1]
            fields = dom['details'][n-1][i]
            assert address==p['address']==p['raw']==int(value)==int(cell)==int(fields[1])==int(fields[2])
            legacy = str(address) if i<2 else format(Decimal(address)/1000,'.3f')
            unit = '' if i==2 else ' mA'
            protocol = format(Decimal(address)/100,'.2f') if i>=3 else '—'
            assert Decimal(str(p['legacyValue']))==Decimal(legacy) and p['legacyShort']==address
            assert p['legacyUnit']==(None if i==2 else 'mA')
            assert (p['protocolValue'] is None if i<3 else Decimal(str(p['protocolValue']))==Decimal(protocol))
            assert fields[4:6]==[legacy+unit,protocol]
            rows.append([device,n,key,address,address,sid,version,legacy+unit,protocol,value,p['raw'],cell,'通过'])
    report('B02.tsv','设备 回路 指标 地址 预期原始字 批次 规则版本 旧链路 协议_单位待核 SQL实测 API实测 页面实测 结论',rows)
    print('C-T01 PASS 48/48',flush=True)
    actual = []
    for sid,expected in zip(waves,WAVE,strict=True):
        fields = dom['waves'][sid]
        assert fields[1:6]==['93',str(expected[0]),str(expected[1]),expected[2]+' mA',expected[3]]
        assert int(query(f"SELECT raw_uint16 FROM sample_value WHERE sample_id='{sid}' AND address=93"))==expected[0]
        actual.append(['C-A',1,93,sid,'CURRENT-RAW-R1',*fields[2:6],'通过'])
    report('B04.tsv','设备 回路 地址 批次 规则版本 原始字 旧short 旧链路 协议_单位待核 结论',actual)
    print('C-T03 PASS 5/5',flush=True)
    rows = query("SELECT b.block_code,b.sample_id,b.request_id,b.received_at,COUNT(*),HEX(b.raw_frame) "
                 "FROM sample_batch b JOIN sample_value v USING(sample_id) GROUP BY b.sample_id ORDER BY b.received_at")
    report('batches.tsv','区块 批次 请求 接收毫秒 明细数 原帧',[r.split() for r in rows.splitlines()])


def two_devices(db,query,extra):
    # 同线不同从站、同回路同地址。复用上轮数据库，检查 C-A 历史不会被新装置继承。
    query("INSERT INTO device VALUES ('C-B','L1',3,'current','B','CURRENT-RAW-R1','GW1');"
          "INSERT INTO device_loop SELECT 'C-B',loop_no,NULL,1 FROM device_loop WHERE device_id='C-A'")
    config = folder/'dual.yml'
    config.write_text((ROOT/'src/main/resources/application-w-c.yml').read_text(encoding='utf-8').rstrip()+"""
        - id: C-B
          module: current
          slave: 3
          model: SIM-C6
          profile: CURRENT-RAW-R1
          loops: [1, 2, 3, 4, 5, 6]
""",encoding='utf-8')
    with socket.socket() as listener:
        listener.bind((HOST,0))
        listener.settimeout(10)
        with app(db,listener.getsockname()[1],'c',period=4000,name='dual06.log',
                 extra=extra+['--spring.config.additional-location='+config.as_uri()]) as api:
            api.login()
            assert history(api,device='C-B')==[]
            with connect(listener) as conn:
                for slave in [2,3]:
                    words = BASE.copy()
                    words[46] = slave*1000
                    exchange(conn,'C-T06','C72',frame(words,slave),slave)
                    exchange(conn,'C-T06','C00',frame([0,0,0,0,slave,1],slave),slave)
                wait_for(lambda: all(v['freshness']=='FRESH' for v in latest(api,'C-B')))
                for device,expected in [('C-A',2000),('C-B',3000)]:
                    r = latest(api,device)[0]['reading']
                    assert r==history(api,device=device)[0]
                    p = next(p for p in r['points'] if p['scopeNo']==6 and p['metric']=='fundamental')
                    assert p['raw']==expected and p['address']==118
                    assert all(p['enabled']==(device=='C-B') for p in r['points'] if p['scopeNo']==3)
                    trace('C-T06',device=device,sample=r['sampleId'],point=p)
                assert len(history(api,device='C-B'))==1
                print('C-T06 PASS',flush=True)


if __name__=='__main__':
    if not __debug__:
        raise RuntimeError('请保留 Python 断言')
    folder = TARGET / time.strftime('c06-%Y%m%d-%H%M%S')
    folder.mkdir()
    print(folder,flush=True)
    with mysql() as (db,sql):
        run(db,sql)
    print('C-T01..C-T07 PASS')

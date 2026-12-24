"""阶段 05 的隔离验收。复用 P01 的 MQTT 短包读取与临时 MySQL，不依赖现场网关。
每个应答都先比对站端下行；不直接写采样表、不向应用增加用于测试的控制接口。
"""
from contextlib import contextmanager
import json
import socket
import struct
import subprocess
import time

from p01 import packet
from lab import ADMIN, HOST, ROOT, TARGET, app, mysql, wait_for
from scenario import REQUESTS, seal

NEGATIVE = bytes.fromhex('0104080001014500000960feab')
EXCEPTION = seal(bytes.fromhex('018402'))


def frame(*words, function=4):
    return seal(bytes([1, function, len(words)*2]) + struct.pack(f'>{len(words)}H', *words))


def record(case, **fields):
    with (folder / 'trace.jsonl').open('a', encoding='utf-8') as output:
        print(json.dumps(dict(case=case, utcMs=time.time_ns()//1_000_000, **fields), ensure_ascii=False), file=output)


@contextmanager
def browser(api):
    # 临时口令走子进程标准输入，不进入命令行、截图、URL 和验收轨迹。
    with subprocess.Popen(['node', ROOT/'tests/smoke-browser.mjs', folder], text=True, encoding='utf-8',
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE) as proc:
        def send(**data):
            print(json.dumps(data), file=proc.stdin, flush=True)
            assert proc.stdout.readline().strip() == 'OK', '浏览器核验失败'

        def capture(name, sample, values, state='有效', device='S-A'):
            send(device=device, block=sample['block'], sampleId=sample['sampleId'],
                 state=[0 if sample['block'] == 'S01' else 1, state], name=name, values=values)
        try:
            send(port=api.port, password=ADMIN)
            yield capture
        finally:
            proc.stdin.close()
            assert proc.wait(timeout=10) == 0


@contextmanager
def station(db, sql, case, period, timeout, expiry, dual=False):
    # 订阅确认由测试端逐步释放。允许先查询冷启动快照和启动浏览器，再放开第一轮。
    mode = 'sc' if dual else 's'
    guard = 180

    def query(statement):
        return sql('USE firestation_sim_' + mode + '; ' + statement + ';').stdout.strip()

    extra = [f'--station.timeout-ms={timeout}', f'--station.guard-ms={guard}', f'--station.expiry-ms={expiry}']
    if dual:
        extra.append('--spring.config.additional-location=file:./simulator/two-lines.yml')
        query((ROOT/'db/03-line2.sql').read_text(encoding='utf-8'))
    query(f'UPDATE bus SET timeout_ms={timeout},guard_ms={guard}')
    with socket.socket() as listener:
        listener.bind((HOST, 0))
        listener.settimeout(9)
        with app(db, listener.getsockname()[1], mode, period=period, extra=extra, name=case+'.log') as api:
            api.call('devices/S-A/latest', status=401)
            api.call('devices/S-A/history?block=S14', status=401)
            station_info = api.login()
            # W-SC 双线站包含 C-A。阶段 06 起可以查询该设备，纯烟雾站仍必须拒绝。
            api.call('devices/C-A/latest', status=200 if dual else 404)
            api.call('devices/S-A/history?block=C72', status=400 if dual else 403)
            record(case, runId=station_info['runId'], timings=[period, timeout, guard, expiry],
                   mysql=query('SELECT VERSION()'))
            yield api, query, listener


@contextmanager
def connect(listener, dual=False):
    listener.listen()
    conn, _ = listener.accept()
    with conn:
        conn.settimeout(7)
        assert packet(conn)[0] == 0x10
        conn.sendall(bytes.fromhex('20020000'))
        for gateway in ('a', 'b') if dual else ('s',):
            kind, body = packet(conn)
            assert kind == 0x82 and body[4:] == f'firetopic/sim-{gateway}/up'.encode() + b'\x00'
            conn.sendall(b'\x90\x03' + body[:2] + b'\x00')
        yield conn


def exchange(conn, case, block, response, duplicate=False, dual=False):
    kind, body = packet(conn)
    size = int.from_bytes(body[:2])
    topic = body[2:2+size].decode()
    request = body[2+size:].hex()
    assert kind == 0x30 and request == REQUESTS[block], (topic, request, block)
    if dual:
        assert topic in ('firetopic/sim-a/down', 'firetopic/sim-b/down')
        response = frame(777 if topic.endswith('b/down') else 0)
    else:
        assert topic == 'firetopic/sim-s/down'
    if response is not None:
        up = topic.removesuffix('down').encode() + b'up'
        data = len(up).to_bytes(2) + up + response
        conn.sendall((bytes([0x30, len(data)]) + data) * (2 if duplicate else 1))
    record(case, topic=topic, block=block, request=request, response=response.hex() if response else None,
           copies=2 if duplicate else 1 if response else 0)
    return topic


def counts(query):
    return [int(n) for n in query('SELECT (SELECT COUNT(*) FROM sample_batch),'
                                  '(SELECT COUNT(*) FROM sample_value),(SELECT COUNT(*) FROM latest_block)').split()]


def latest(api, device='S-A'):
    return api.call('devices/' + device + '/latest')['blocks']


def history(api, block='S14', device='S-A'):
    return api.call('devices/' + device + '/history?limit=50&block=' + block)['items']


def values(reading):
    return [point['value'] for point in reading['points']]


def timeline(db, sql):
    with station(db, sql, 'B01', 3000, 1500, 3600) as (api, query, listener), browser(api) as capture:
        def check(step, expected, temperatures):
            assert counts(query) == expected
            rows = latest(api)
            s01, s14 = [v['reading'] for v in rows]
            past = history(api)
            assert [values(r)[0] for r in past] == temperatures
            assert past == [] if not step or step == 1 else past[0] == s14
            assert values(s01) == [0 if step else None]
            assert values(s14) == ([temperatures[0], 0, 0 if step == 5 else 24] if temperatures else [None]*3)
            assert len(s14['points']) == 3
            record('B01', step=step, counts=expected, blocks=rows, history=past)
            print('B01', step, expected, [r['freshness'] for r in rows], temperatures, flush=True)
            return rows

        assert all(r['freshness'] == 'UNKNOWN' for r in check(0, [0, 0, 0], []))
        with connect(listener) as conn:
            exchange(conn, 'B01', 'S01', frame(0))
            wait_for(lambda: latest(api)[0]['freshness'] == 'FRESH')
            first = check(1, [1, 1, 1], [])
            assert first[1]['freshness'] == 'UNKNOWN'
            exchange(conn, 'B01', 'S14', NEGATIVE)
            wait_for(lambda: latest(api)[1]['freshness'] == 'FRESH')
            negative = check(2, [2, 5, 2], [-3.25])[1]['reading']
            assert [p['unit'] for p in negative['points']] == ['°C', '%', 'V']
            assert negative['points'][0]['raw'] == 325
            capture('B01-2', negative, ['0', '-3.25', '0.00', '24.00'])

            # 生产轮询始终先发 S01。明确的异常应答结束这一块并允许同轮继续 S14，
            # 不增加有效烟雾样本。对比时固定第一步的完整 S01，防止被其他块续期。
            exchange(conn, 'B01', 'S01', EXCEPTION)
            exchange(conn, 'B01', 'S14', frame(0, 325, 0, 2400))
            wait_for(lambda: len(history(api)) == 2)
            positive = check(3, [3, 9, 2], [3.25, -3.25])[1]['reading']
            capture('B01-3', positive, ['0', '3.25', '0.00', '24.00'])
            exchange(conn, 'B01', 'S01', EXCEPTION)
            exchange(conn, 'B01', 'S14', None)
            wait_for(lambda: query("SELECT COUNT(*) FROM acquisition_event WHERE reason='TIMEOUT'") == '1', 4)
            stale = check(4, [3, 9, 2], [3.25, -3.25])[1]
            assert stale['freshness'] == 'STALE' and stale['reading'] == positive
            capture('B01-4', positive, ['0', '3.25', '0.00', '24.00'], '已过期')

            exchange(conn, 'B01', 'S01', EXCEPTION)
            exchange(conn, 'B01', 'S14', frame(1, 0, 0, 0))
            wait_for(lambda: len(history(api)) == 3)
            last = check(5, [4, 13, 2], [0, 3.25, -3.25])
            assert last[0]['reading'] == first[0]['reading'] and last[1]['freshness'] == 'FRESH'
            zero = last[1]['reading']
            assert zero['diagnostics'][0]['rawUint16'] == 1
            capture('B01-5', zero, ['0', '0.00', '0.00', '0.00'])

            # 五项逐字核对。按实际 SQL 原帧取高低字节，与期望地址、明细、HTTP 诊断三方比较。
            rows = query('SELECT b.sample_id,b.request_id,b.received_at,HEX(b.raw_frame),v.address,v.metric_key,'
                         'v.raw_uint16,v.rule_version FROM sample_batch b JOIN sample_value v USING(sample_id) '
                         'ORDER BY b.received_at,v.address')
            (folder/'B01.tsv').write_text('sampleId\trequestId\treceivedAt\tframe\taddress\tmetric\traw\tversion\n'
                                          + rows + '\n', encoding='utf-8')
            readings = [first[0]['reading'], negative, positive, zero]
            expected = [(1, 'smokeline', 0)] + [(14+i, metric, raw) for words in
                        [(1, 325, 0, 2400), (0, 325, 0, 2400), (1, 0, 0, 0)]
                        for i, (metric, raw) in enumerate(zip(['tempsign', 'temperature', 'humidity', 'voltage'], words))]
            diagnostics = [(r, v) for r in readings for v in r['diagnostics']]
            for line, (r, v), (addr, key, number) in zip(rows.splitlines(), diagnostics, expected, strict=True):
                sid, rid, stamp, raw_frame, address, metric, raw, version = line.split()
                assert sid == r['sampleId'] == v['sampleId'] and rid == r['requestId'] and int(stamp) == r['receivedAt']
                assert version == v['ruleVersion'] == r['ruleVersion'] == 'SMOKE-V15-R1'
                offset = 3 + 2*(addr - (1 if addr == 1 else 14))
                assert int(address) == v['address'] == addr and metric == v['metricKey'] == key
                assert int(raw) == v['rawUint16'] == number == int(raw_frame[2*offset:2*offset+4], 16)
            assert counts(query) == [4, 13, 2]
            print('B01 PASS', flush=True)


def boundaries(db, sql):
    with station(db, sql, 'S-T01-05', 1200, 850, 3000) as (api, query, listener), connect(listener) as conn:
        def event(reason):
            return int(query(f"SELECT COALESCE(SUM(event_count),0) FROM acquisition_event WHERE reason='{reason}'"))

        def accepted(case, block, words, expected, duplicate=False):
            index = 0 if block == 'S01' else 1
            before = latest(api)[index]['reading']['sampleId']
            exchange(conn, case, block, frame(*words), duplicate)
            def committed():
                row = latest(api)[index]
                return row['freshness'] == 'FRESH' and row['reading']['sampleId'] != before and row['reading']
            r = wait_for(committed, 3)
            assert values(r) == expected and history(api, block)[0] == r
            assert [v['rawUint16'] for v in r['diagnostics']] == words
            record(case, accepted=r)
            return r

        def refused(case, block, payload, reason):
            before = latest(api)
            count = counts(query)
            previous = event(reason)
            exchange(conn, case, block, payload)
            wait_for(lambda: event(reason) == previous + 1, 3)
            after = latest(api)
            assert counts(query) == count
            assert [r['reading'] for r in before] == [r['reading'] for r in after]
            record(case, reason=reason, unchanged=count, blocks=after)
            return after

        # 同一临时库内交错执行两块的上下界，每次只比较当前请求产生的增量。
        for sign, smoke in enumerate([0, 1000]):
            accepted('S-T01', 'S01', [smoke], [smoke])
            row = accepted('S-T02', 'S14', [sign, 9999, 9999, 9999],
                           [-99.99 if sign else 99.99, 99.99, 99.99])
            assert [p['unit'] for p in row['points']] == ['°C', '%', 'V']
        bad = refused('S-T01', 'S01', frame(1001), 'SMOKE_RANGE_1')
        assert bad[0]['freshness'] == 'LAST_KNOWN' and values(bad[0]['reading']) == [1000]
        print('S-T01 S-T02 PASS', flush=True)
        for i, invalid in enumerate([2, 10000, 10000, 65535]):
            if i:
                accepted('S-T03', 'S01', [0], [0])
            words = [1, 325, 0, 2400]
            words[i] = invalid
            result = refused('S-T03', 'S14', frame(*words), 'SMOKE_RANGE_' + str(14+i))
        assert [r['freshness'] for r in result] == ['FRESH', 'STALE']
        print('S-T03 PASS', flush=True)

        # 截去末字并重新封 CRC，保留声明长度。03 帧也带正确 CRC，确保失败发生在预期层。
        for payload, reason in [(seal(NEGATIVE[:-4]), 'SHORT_FRAME'),
                                (frame(1, 325, 0, 2400, function=3), 'WRONG_FUNCTION'),
                                (frame(325, 1, 0, 2400), 'SMOKE_RANGE_14')]:
            accepted('S-T04', 'S01', [0], [0])
            refused('S-T04', 'S14', payload, reason)
        assert event('TIMEOUT') == 2
        print('S-T04 PASS', flush=True)

        before = history(api)
        for second in [False, True]:
            accepted('S-T05', 'S01', [0], [0])
            accepted('S-T05', 'S14', [1, 325, 0, 2400], [-3.25, 0, 24], second)
        wait_for(lambda: event('ALREADY_ENDED') + event('NO_REQUEST') == 1, 1)
        past = history(api)
        assert past[2:] == before and past[0]['requestId'] != past[1]['requestId']
        assert past[0]['sampleId'] != past[1]['sampleId']
        record('S-T05', history=past, duplicateRejected=1, counts=counts(query))
        print('S-T05 PASS', flush=True)

    # 只重启 JAR，复用原 MySQL。长有效期使“无本次运行的证明”与“已过期”可分别验证。
    with station(db, sql, 'S-T07', 2000, 1200, 60000) as (api, query, listener):
        old = latest(api)[1]
        assert old['reading'] == past[0] and old['freshness'] == 'LAST_KNOWN'
        with connect(listener) as conn:
            exchange(conn, 'S-T07', 'S01', frame(0))
            wait_for(lambda: latest(api)[0]['freshness'] == 'FRESH')
            pending = latest(api)[1]
            assert pending['reading'] == past[0] and pending['freshness'] == 'LAST_KNOWN'
            exchange(conn, 'S-T07', 'S14', frame(0, 325, 0, 2400))
            wait_for(lambda: latest(api)[1]['freshness'] == 'FRESH')
            new = latest(api)[1]
            assert values(new['reading']) == [3.25, 0, 24] and history(api) == [new['reading'], *past]
            record('S-T07', offline=old, pending=pending, recovered=new, history=history(api))
            print('S-T07 PASS', flush=True)


def two_lines(db, sql):
    with station(db, sql, 'S-T06', 5000, 3600, 8000, dual=True) as (api, query, listener), browser(api) as capture:
        with connect(listener, dual=True) as conn:
            topics = {exchange(conn, 'S-T06', 'S01', None, dual=True) for _ in range(2)}
            assert len(topics) == 2
            wait_for(lambda: counts(query) == [2, 2, 2])
            for device, bus, smoke in [('S-B', 'L2', 777), ('S-A', 'L1', 0)]:
                view = api.call('devices/' + device + '/latest')
                r = view['blocks'][0]['reading']
                assert view['busId'] == bus and view['slaveAddr'] == 1 and values(r) == [smoke]
                assert history(api, 'S01', device) == [r]
                record('S-T06', latest=view, history=[r])
                capture('S-T06-' + bus, r, [str(smoke), '缺测', '缺测', '缺测'], device=device)
            assert counts(query) == [2, 2, 2]
            print('S-T06 PASS', flush=True)


if __name__ == '__main__':
    if not __debug__:
        raise RuntimeError('请保留 Python 断言')
    folder = TARGET / time.strftime('s05-%Y%m%d-%H%M%S')
    folder.mkdir()
    print(folder, flush=True)
    with mysql() as (db, sql):
        timeline(db, sql)
    with mysql() as (db, sql):
        boundaries(db, sql)
        two_lines(db, sql)

"""阶段 07 的进程级验证。只复用隔离 MySQL 与回环协议探针，不读取外部站点配置。"""
from concurrent.futures import ThreadPoolExecutor
import json
import select
import socket
import time
from urllib.parse import quote
from uuid import UUID

from p01 import DOWN, REPLIES, REQUESTS, exchange, packet, subscribe
from lab import ADMIN, DB_SECRET, HOST, TARGET, app, mysql, wait_for
from scenario import seal

folder = TARGET / time.strftime('q07-%Y%m%d-%H%M%S')
history = 'devices/C-A/history?block=C72'
latest = 'devices/C-A/latest'
smoke = 'devices/S-A/history?block=S14'
secrets = [ADMIN, DB_SECRET, 'bad-login-Q07']


def save(name, data):
    # 响应与访问日志均不得包含测试口令、会话标识。游标仅用来续页，不提供登录能力。
    content = json.dumps(data, ensure_ascii=False, indent=2)
    assert not any(key in content for key in secrets)
    (folder / (name + '.json')).write_text(content + '\n', encoding='utf-8')


def access(api):
    errors = [api.call('devices?limit=oops', status=401)]
    for account in ('admin', 'unknown'):
        errors.append(api.call('session', 'POST', {'account': account, 'password': secrets[2]}, 401))
    assert len({e['message'] for e in errors}) == 1
    state = api.login()
    assert state['timeZone'] == 'Asia/Shanghai' and state['name'] and state['simulation']
    secrets.append(api.cookie.split('=', 1)[1])
    api.call('session', 'DELETE', status=204)
    api.cookie = 'JSESSIONID=' + secrets[-1]
    errors.append(api.call('devices', status=401))
    assert all(e['reason'] == 'UNAUTHORIZED' for e in errors)
    api.cookie = ''
    api.login()
    secrets.append(api.cookie.split('=', 1)[1])
    save('session', [state, *errors])
    print('Q-T01 PASS', flush=True)


def checks(api, disabled):
    errors = [disabled, api.call('devices/unknown/latest', status=404)]
    for path in ('devices/C-A/history', history + '&loopNo=0', history + '&loopNo=7',
                 history + '&metric=temperature', smoke + '&loopNo=1', latest + '?loopNo=0',
                 'devices/C-A/history?block=C00&loopNo=1', 'devices/S-A/latest?loopNo=1',
                 history + '&limit=0', history + '&limit=101', history + '&from=2&to=2',
                 history + '&from=-1', history + '&to=9223372036854775808', history + '&block=C00',
                 history + '&metric=', history + '&typo=1', 'devices?module=x', 'devices?cursor=bad'):
        errors.append(api.call(path, status=400))
    assert all(e['reason'] and e['serverTime'] and UUID(e['requestTraceId']) for e in errors)
    assert len({e['requestTraceId'] for e in errors}) == len(errors)
    save('failures', errors)
    first = api.call('devices?limit=1')
    second = api.call('devices?limit=1&cursor=' + first['nextCursor'])
    assert [p['items'][0]['deviceId'] for p in (first, second)] == ['C-A', 'S-A']
    assert second['nextCursor'] is None
    api.call('devices?module=current&cursor=' + first['nextCursor'], status=400)
    assert api.call('devices?module=smoke&keyword=' + quote('极早期'))['items'][0]['deviceId'] == 'S-A'
    assert api.call('devices?keyword=%25')['items'] == []
    print('Q-T02 PASS', flush=True)


def waveform(value):
    # 只改变地址 93 的基波，其余 64 个字置零。CRC 使用模拟器，与 Java 解码器独立。
    words = bytearray(130)
    words[42:44] = value.to_bytes(2)
    return seal(bytes.fromhex('020382') + words).hex()


def samples(api):
    devices = api.call('devices')
    current = api.call(latest + '?loopNo=1')
    temperature = api.call('devices/S-A/latest')
    for device, detail in zip(devices['items'], (current, temperature)):
        assert device['name'] == detail['name']
        for summary, full in zip(device['blocks'], detail['blocks']):
            for key in ('block', 'sampleId', 'ruleVersion', 'freshness', 'receivedAt', 'lastValidAt'):
                assert summary[key] == full[key]
    assert [len(b['reading']['points']) for b in current['blocks']] == [8, 2]
    s = temperature['blocks'][1]['reading']
    c = api.call(latest)['blocks'][0]['reading']
    assert s == api.call(smoke)['items'][0] and c == api.call(history)['items'][0]
    assert s['points'][1]['value'] == 0 and s['points'][1]['quality'] == 'VALID'
    temp = api.call(smoke + '&metric=temperature')
    row = temp['items'][0]
    assert row['points'] == s['points'][:1] and row['diagnostics'] == s['diagnostics'][:2]
    assert [v['rawUint16'] for v in row['diagnostics']] == [1, 325]
    point = row['points'][0]
    assert (point['raw'], point['value'], point['unit'], point['scopeNo']) == (325, -3.25, '°C', 0)
    wave = api.call(history + '&loopNo=1&metric=fundamental')
    p, = wave['items'][0]['points']
    assert p in c['points'] and p['ruleVersion'] == 'CURRENT-RAW-R1'
    assert (p['raw'], p['legacyValue'], p['legacyUnit'], p['comparisonValue']) == (1000, 1, 'mA', 10)
    assert p['quality'] == 'RAW_ONLY' and p['unit'] is p['value'] is p['comparisonUnit'] is None
    assert len(wave['items'][0]['diagnostics']) == 1 and len(c['points']) == 48
    assert wave['requestTraceId'] != c['requestId']
    save('success', dict(devices=devices, latestSmoke=temperature, latestCurrent=current, B01=temp, B04=wave))
    print('Q-T03 PASS', flush=True)


def live(api, listener):
    timeline = []

    def snapshot(label, state):
        blocks = api.call(latest)['blocks']
        assert blocks[0]['freshness'] == state, (label, blocks[0]['freshness'])
        timeline.append(dict(step=label, blocks=[{k:v for k,v in b.items() if k != 'reading'} for b in blocks]))
        return blocks

    def skip(conn, i):
        kind, body = packet(conn)
        assert kind == 0x30 and body == len(DOWN).to_bytes(2) + DOWN + bytes.fromhex(REQUESTS[i])

    def timed_out():
        return api.call(latest)['blocks'][0]['lastResult'] == 'TIMEOUT'

    # 首轮无响应。超时跳过同站剩余块，沿用阶段 04 的安全隔离机制。
    with subscribe(listener, api) as conn:
        skip(conn, 0)
        skip(conn, 2)
        wait_for(timed_out)
        cold = snapshot('首次超时', 'UNKNOWN')[0]
        assert cold['sampleId'] is None and all(p['raw'] is None for p in cold['reading']['points'])
        for i, reply in enumerate([REPLIES[0], REPLIES[1], waveform(1000), REPLIES[3]]):
            exchange(conn, i, reply)
        wait_for(lambda: api.call(latest)['blocks'][1]['freshness'] == 'FRESH')
        before = snapshot('成功提交', 'FRESH')
        samples(api)
        # 下一轮更新 S01，S14、C72 不应被续期。C00 保留上一轮成功提交，时效单独计算。
        exchange(conn, 0, REPLIES[0])
        skip(conn, 1)
        skip(conn, 2)
        snapshot('请求在途', 'FRESH')
        wait_for(timed_out)
        pair = snapshot('C72 超时', 'LAST_KNOWN')
        assert pair[0]['reason'] == 'TIMEOUT' and pair[1]['freshness'] == 'FRESH'
        assert [b['reading'] for b in pair] == [b['reading'] for b in before]
        smoke_blocks = api.call('devices/S-A/latest')['blocks']
        assert [b['freshness'] for b in smoke_blocks] == ['FRESH', 'LAST_KNOWN']
        # 另取一笔成功后立即断线，单独覆盖 B08 的断线路径。
        for i, reply in enumerate([REPLIES[0], REPLIES[1], waveform(1000), REPLIES[3]]):
            exchange(conn, i, reply)
        wait_for(lambda: api.call(latest)['blocks'][1]['sampleId'] != pair[1]['sampleId'])
        good = snapshot('断线前', 'FRESH')[0]
    wait_for(lambda: api.call('station')['brokerState'] == 'OFFLINE')
    assert snapshot('断线', 'LAST_KNOWN')[0]['reason'] == 'OFFLINE'
    wait_for(lambda: api.call(latest)['blocks'][0]['freshness'] == 'STALE')
    snapshot('达到 E', 'STALE')
    with subscribe(listener, api) as conn:
        old = snapshot('重连未回包', 'STALE')[0]
        assert old['reading'] == good['reading'] == api.call(history)['items'][0]
        for i, reply in enumerate([REPLIES[0], REPLIES[1], waveform(0), REPLIES[3]]):
            exchange(conn, i, reply)
        wait_for(lambda: api.call(latest)['blocks'][1]['freshness'] == 'FRESH')
        zero = snapshot('有效零', 'FRESH')[0]
        assert zero['sampleId'] != old['sampleId'] and all(p['raw'] == 0 for p in zero['reading']['points'])
    save('freshness', timeline)
    print('Q-T06 PASS', flush=True)


def paging(api, query):
    # 确定性边界仅写入当前临时库。复制同一真实回包的整批与 48 条明细，使用全新主键，
    # 同时按序号推进指针。时间刻意回拨，确保页序不依赖自增时间或 latest_block。
    def insert(times):
        commands = ['START TRANSACTION;', "SET @src=(SELECT sample_id FROM latest_block WHERE block_code='C72');",
                    "SET @n=(SELECT MAX(block_seq) FROM sample_batch WHERE block_code='C72');"]
        for t in times:
            commands.append(f"""SET @id=UUID(); SET @n=@n+1;
                INSERT INTO sample_batch SELECT @id,UUID(),run_id,bus_id,device_id,slave_addr,module,
                profile_version,block_code,@n,function_code,start_addr,word_count,{t},{t},raw_frame
                FROM sample_batch WHERE sample_id=@src;
                INSERT INTO sample_value SELECT @id,scope_no,metric_key,address,raw_uint16,rule_version,
                quality,profile_version,block_code FROM sample_value WHERE sample_id=@src;
                UPDATE latest_block SET sample_id=@id,block_seq=@n WHERE block_code='C72';""")
        query('\n'.join(commands) + 'COMMIT;')

    insert([999, 1000, 1999, 2000])
    times = [[r['receivedAt'] for r in api.call(history + f'&from={n}&to={n+1000}')['items']]
             for n in (0, 1000, 2000)]
    assert times == [[999], [1999, 1000], [2000]]
    save('windows', times)
    print('Q-T04 PASS', flush=True)
    insert([3000] * 5)
    path = history + '&from=3000&to=3001'
    head = api.call(path + '&limit=2')
    insert([3000])
    pages = [head]
    while pages[-1]['nextCursor']:
        pages.append(api.call(path + '&limit=2&cursor=' + pages[-1]['nextCursor']))
        assert len(pages) <= 3
    assert [len(p['items']) for p in pages] == [2, 2, 1]
    for item in [r for p in pages for r in p['items']]:
        assert len(item['points']) == len(item['diagnostics']) == 48
    fresh = api.call(path)['items']
    ids = [r['sampleId'] for p in pages for r in p['items']]
    sql_ids = query('SELECT sample_id FROM sample_batch WHERE received_at=3000 ORDER BY block_seq DESC').split()
    assert len(fresh) == 6 and ids == sql_ids[1:] and [r['sampleId'] for r in fresh] == sql_ids
    cursor = '&cursor=' + head['nextCursor']
    for changed in (path + '&metric=h3', path + '&loopNo=1', history, smoke):
        api.call(changed + cursor, status=400)
    api.call(path + cursor + 'x', status=400)
    save('pagination', dict(oldPages=[[r['blockSeq'] for r in p['items']] for p in pages],
                            newPage=[r['blockSeq'] for r in fresh], oldIds=ids, sqlIds=sql_ids))
    # 另插入一笔更高序号、时间落在剩余页中的记录。仅靠严格排序键无法排除这笔新增。
    head = api.call(history + '&limit=2')
    insert([2999])
    tail = api.call(history + '&cursor=' + head['nextCursor'])
    assert 2999 not in [r['receivedAt'] for r in tail['items']]
    insert(range(4000, 4020))
    assert len(api.call(history)['items']) == 20
    print('Q-T05 PASS', flush=True)


def readonly(api, listener, query):
    def counts():
        return list(map(int, query('SELECT (SELECT COUNT(*) FROM sample_batch),'
                                   '(SELECT COUNT(*) FROM sample_value),(SELECT COUNT(*) FROM latest_block)').split()))
    metrics = []
    with subscribe(listener, api) as conn:
        before = counts()
        start = time.monotonic()
        api.call('session', 'DELETE', status=204)
        api.login()
        for path in ('station', 'devices', latest, history + '&limit=2', history + '&limit=20'):
            def measure(_):
                start_ns = time.perf_counter_ns()
                data = api.call(path)
                return (time.perf_counter_ns() - start_ns) / 1e6, len(data.get('items', [data]))
            measure(0)
            for workers in (1, 4):
                with ThreadPoolExecutor(max_workers=workers) as pool:
                    rows = sorted(pool.map(measure, range(20)))
                metrics.append(dict(path=path, concurrency=workers, requests=len(rows), rows=rows[0][1],
                                    p50Ms=round(rows[9][0], 3), p95Ms=round(rows[18][0], 3), maxMs=round(rows[-1][0], 3)))
        # 覆盖至少一个本应到期的周期，保持订阅。任何 PUBLISH、断线或非预期流量均失败。
        assert not select.select([conn], [], [], max(.1, 2.1-(time.monotonic()-start)))[0]
        assert api.call('station')['brokerState'] == 'SUBSCRIBED'
        after = counts()
        assert before == after
        save('readonly', dict(before=before, after=after, downlinks=0, durationMs=int((time.monotonic()-start)*1000),
                              performance=metrics))
    print('Q-T08 PASS', flush=True)


def run():
    folder.mkdir()
    print(folder, flush=True)
    with mysql(allow_restart=True) as (db, sql, offline, resume), socket.socket() as listener:
        def query(statement):
            return sql('USE firestation_sim_sc; ' + statement).stdout.strip()

        print('MySQL', query('SELECT VERSION()'), flush=True)
        listener.bind((HOST, 0))
        listener.settimeout(12)
        port = listener.getsockname()[1]
        with app(db, port, 's', name='q07-s.log') as api:
            api.login()
            disabled = api.call('devices?module=current', status=403)
            assert disabled['reason'] == 'MODULE_DISABLED'
            api.call('devices/S-A/history?block=C72', status=403)
        query('UPDATE bus SET timeout_ms=650,guard_ms=150')
        extra = ['--station.timeout-ms=650','--station.guard-ms=150','--station.expiry-ms=6000']
        with app(db, port, extra=extra, name='q07-live.log') as api:
            access(api)
            checks(api, disabled)
            listener.listen()
            live(api, listener)
        with app(db, port, extra=extra+['--simulation.polling-enabled=false'], name='q07-read.log') as api:
            api.login()
            paging(api, query)
            readonly(api, listener, query)
            offline()
            failures = [api.call(path, status=503) for path in ('devices', latest, history)]
            assert all(r['reason'] == 'STORAGE_UNAVAILABLE' for r in failures)
            resume()
            empty = api.call(history + '&from=10&to=20')
            assert empty['items'] == [] and empty['nextCursor'] is None
            save('recovery', dict(unavailable=failures, recovered=empty))
            print('Q-T07 PASS', flush=True)
    logs = []
    for file in ('q07-s.log', 'q07-live.log', 'q07-read.log'):
        text = (TARGET / file).read_text(encoding='utf-8')
        assert all(secret not in text for secret in secrets)
        logs.extend(line for line in text.splitlines() if 'API requestTraceId=' in line)
    assert len(logs) >= 200 and not any('cursor=' in line or 'JSESSIONID' in line for line in logs)
    (folder/'access.txt').write_text('\n'.join(logs)+'\n', encoding='utf-8')
    print('Q-T01..Q-T08 PASS', len(logs), 'access records', flush=True)


if __name__ == '__main__':
    if not __debug__:
        raise RuntimeError('验收依赖断言，请勿使用 -O')
    run()

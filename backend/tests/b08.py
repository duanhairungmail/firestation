"""第二阶段 08 进程级验收。仅使用新建的临时 MySQL、随机端口和回环 MQTT 对端。
运行 python -X utf8 tests/b08.py。可追加用例组名重跑，历史目录不会被覆盖。
"""
from contextlib import contextmanager
from pathlib import Path
import json
import os
import platform
import socket
import subprocess
import sys
import time
import traceback

from p01 import packet
from lab import ADMIN, HOST, ROOT, TARGET, app, mysql, wait_for
from scenario import REQUESTS, FrameFactory, WAVE, seal
from s05 import frame, counts

OUT = TARGET / time.strftime('b08-%Y%m%d-%H%M%S')
STATES = dict(UNKNOWN='首次未采', FRESH='有效', LAST_KNOWN='上次有效', STALE='已过期')
normal = FrameFactory.response


def now():
    return time.time_ns() // 1_000_000


def save(path, data):
    raw = json.dumps(data, ensure_ascii=False, indent=2)
    assert ADMIN not in raw and 'JSESSIONID' not in raw
    path.write_text(raw + '\n', encoding='utf-8')


class Rig:
    """一个试验组独占数据库、站端和浏览器。用例之间记录起始指针，不凭累计批次数推断成功。"""
    def __init__(self, folder, api, query, listener, gateways, proc):
        self.folder, self.api, self.query = folder, api, query
        self.listener, self.gateways, self.proc = listener, gateways, proc
        self.log = folder/'station.txt'
        self.sent = 0
        self.frames = []

    def ui(self, **args):
        print(json.dumps(args), file=self.proc.stdin, flush=True)
        line = self.proc.stdout.readline()
        if not line:
            raise RuntimeError('页面断言失败，见 browser-errors.txt')
        data = json.loads(line)
        save(self.folder/(args.get('name','login')+'.json'), data)
        return data

    def latest(self, device):
        return self.api.call('devices/'+device+'/latest')['blocks']

    def snap(self, name, device, expected=None, **options):
        blocks = self.latest(device)
        self.evidence(name, blocks)
        if expected:
            assert counts(self.query) == expected, (name,counts(self.query))
        self.ui(name=name, device=device, blocks=blocks, states=STATES, **options)
        return blocks

    def evidence(self, name, blocks):
        save(self.folder/(name+'-check.json'),dict(time=now(), blocks=blocks, counts=counts(self.query),
             latest=self.query('SELECT device_id,block_code,block_seq,sample_id FROM latest_block ORDER BY 1,2').splitlines(),
             events=self.query('SELECT bus_id,reason,event_count,started_at,ended_at FROM acquisition_event ORDER BY started_at').splitlines()))

    @contextmanager
    def link(self):
        self.listener.listen()
        conn, _ = self.listener.accept()
        with conn:
            self.conn = conn
            conn.settimeout(9)
            assert packet(conn)[0] == 0x10
            conn.sendall(bytes.fromhex('20020000'))
            for gateway in self.gateways:
                kind, body = packet(conn)
                assert kind == 0x82 and body[4:] == f'firetopic/sim-{gateway}/up'.encode()+b'\0'
                conn.sendall(b'\x90\x03'+body[:2]+b'\x00')
            yield
        wait_for(lambda:self.api.call('station')['brokerState']=='OFFLINE')

    def receive(self):
        kind, body = packet(self.conn)
        length = int.from_bytes(body[:2])
        topic = body[2:2+length].decode()
        raw = body[2+length:]
        assert kind == 0x30 and topic in [f'firetopic/sim-{g}/down' for g in self.gateways]
        # 对多台极早期负载，只允许改变从站地址并重算 CRC，功能码、起点、字数仍逐字比对。
        slave = raw[0]
        assert slave in self.slaves[topic] and seal(raw[:-2]) == raw
        block, = [b for b,r in REQUESTS.items() if raw[1:-2]==bytes.fromhex(r)[1:-2]]
        assert block.startswith(self.slaves[topic][slave])
        self.sent += 1
        self.frames.append(dict(at=now(), topic=topic, request=raw.hex(), slave=slave, block=block, responses=[]))
        return topic,block,slave

    def reply(self, response):
        if response is None:
            return
        event = self.frames[-1]
        up = event['topic'].removesuffix('down').encode()+b'up'
        data = len(up).to_bytes(2)+up+response
        size = len(data)
        length = bytes([size]) if size<128 else bytes([128+size%128,size//128])
        event['responses'].append([now(),response.hex()])
        self.conn.sendall(b'\x30'+length+data)

    def finished(self):
        wait_for(lambda:self.log.read_text(encoding='utf-8').count('BUS_END ') >= self.sent, 6)

    def cycle(self, actions, skip=(), after=None):
        # 其他块用明确的异常应答占位，避免产生无关批次。完全无响应时站端会跳过同站剩余块。
        for code in self.plan:
            if code in skip:
                continue
            assert self.receive()[1] == code
            action = actions.get(code,'exception')
            if isinstance(action,list):
                for raw in action:
                    self.reply(raw)
            elif isinstance(action,str) or isinstance(action,int):
                self.reply(normal('L1',code,action))
            else:
                self.reply(action)
            if after:
                after(code)
        self.finished()


@contextmanager
def rig(mode, name, period=2800, timeout=1300, guard=160, expiry=4200, dual=False, smoke_count=None):
    folder = OUT / ('W-'+mode.upper()) / name
    folder.mkdir(parents=True)
    print(folder,flush=True)
    with mysql(allow_restart=True) as (db,sql,offline,resume), socket.socket() as listener:
        def query(stmt):
            return sql('USE firestation_sim_'+mode+'; '+stmt+';').stdout.strip()
        query(f'UPDATE bus SET timeout_ms={timeout},guard_ms={guard}')
        query("UPDATE device_loop SET location='模拟配电间' WHERE loop_no=6")
        extra = [f'--station.timeout-ms={timeout}',f'--station.guard-ms={guard}',f'--station.expiry-ms={expiry}',
                 '--logging.level.cn.firestation.acquisition=DEBUG']
        gateways = ['a' if mode=='sc' else mode]
        if dual:
            query((ROOT/'db/03-line2.sql').read_text(encoding='utf-8'))
            extra.append('--spring.config.additional-location=file:./simulator/two-lines.yml')
            gateways.append('b')
        if smoke_count:
            configure_load(folder,mode,smoke_count,query,extra)
        listener.bind((HOST,0))
        listener.settimeout(12)
        with app(db,listener.getsockname()[1],mode,extra=extra,period=period,name=folder/'station.txt') as api, \
             (folder/'browser-errors.txt').open('w',encoding='utf-8') as err, \
             subprocess.Popen(['node',ROOT/'tests/station-browser.mjs',folder],text=True,encoding='utf-8',
                              stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=err) as proc:
            r = Rig(folder,api,query,listener,gateways,proc)
            r.offline, r.resume = offline,resume
            info = api.login()
            r.plan = [p['block'] for p in info['plans'] if p['busId']=='L1']
            r.slaves = {f'firetopic/sim-{g}/down':{p['slave']:p['block'][0] for p in info['plans']
                        if p['busId']==f'L{i}'} for i,g in enumerate(gateways,1)}
            if mode!='sc':
                disabled,hidden = ('current','C-A') if mode=='s' else ('smoke','S-A')
                assert all(p['module']!=disabled for p in info['plans'])
                save(folder/'isolation.json',[api.call('devices?module='+disabled,status=403),
                     api.call('devices/'+hidden+'/latest',status=404)])
            save(folder/'station.json',dict(station=info,timingMs=[period,timeout,guard,expiry],
                 mysql=query('SELECT VERSION()'),system=platform.platform(),start=counts(query)))
            try:
                r.ui(port=api.port,password=ADMIN,device=info['plans'][0]['deviceId'],modules=info['modules'])
                yield r
            finally:
                proc.stdin.close()
                proc.wait(timeout=12)
                save(folder/'frames.json',r.frames)
                for table in ('sample_batch','sample_value','latest_block','acquisition_event'):
                    select = ('device_id,block_code,block_seq,request_id,sample_id,received_at,HEX(raw_frame)'
                              if table=='sample_batch' else '*')
                    (folder/(table+'.tsv')).write_text(query(f'SELECT {select} FROM {table}')+'\n',encoding='utf-8')
            assert proc.returncode==0
            # 发现站端已经发出但探针没有读取的请求也要失败，确保下行逐笔受检。
            assert r.log.read_text(encoding='utf-8').count('BUS_BEGIN ')==r.sent

def single():
    with rig('sc','single') as r:
        with r.link():
            r.cycle(dict.fromkeys(r.plan,'normal'))
            assert r.sent==4
            r.snap('single','S-A',[4,55,4],words=True)
            r.snap('single-current','C-A',[4,55,4],expand=True)


def smoke(mode):
    with rig(mode,'B01',period=3400,timeout=1400,expiry=3900) as r:
        r.snap('B01-0','S-A',[0,0,0])
        def first(code):
            if code=='S01':
                r.finished()
                r.snap('B01-1','S-A',[1,1,1])
        with r.link():
            r.cycle(dict(S01='normal',S14='normal'),after=first)
            b=r.snap('B01-2','S-A',[2,5,2],words=True,narrow=True)
            assert [p['value'] for p in b[1]['reading']['points']]==[-3.25,0,24]
            r.cycle(dict(S14='positive'))
            good=r.snap('B01-3','S-A',[3,9,2])[1]
            assert good['reading']['points'][0]['value']==3.25
            r.cycle(dict(S14=None))
            old=r.snap('B01-4','S-A',[3,9,2])[1]
            assert old['reading']==good['reading'] and old['freshness']=='STALE'
            r.cycle(dict(S14=frame(1,0,0,0)))
            r.snap('B01-5','S-A',[4,13,2])
        rows=r.api.call('devices/S-A/history?block=S14&metric=temperature')['items']
        assert [s['points'][0]['value'] for s in rows]==[0,3.25,-3.25]
        r.ui(name='B01-history',history='temperature',ids=[s['sampleId'] for s in rows])


def current(mode):
    with rig(mode,'B02-B04') as r:
        with r.link():
            r.cycle(dict(C72='normal',C00='normal'))
            a,b=r.snap('B02','C-A',[2,50,2],expand=True,narrow=True)
            raw=bytes.fromhex(r.query("SELECT HEX(raw_frame) FROM sample_batch WHERE block_code='C72'"))
            assert len(raw)==135 and raw[2]==130 and int.from_bytes(raw[109:111])==125
            chart=['loop\tmetric\taddress\tindex\tframe\tdb\tapi\tpage']
            rows=r.query("SELECT scope_no,address,raw_uint16 FROM sample_value WHERE block_code='C72'").splitlines()
            sql={(int(n),int(addr)):int(v) for n,addr,v in (row.split() for row in rows)}
            ui=json.loads((r.folder/'B02.json').read_text(encoding='utf-8'))['matrix']
            for n in range(1,7):
                points=[p for p in a['reading']['points'] if p['scopeNo']==n]
                addresses=[74+n,80+n,86+n,*range(88+5*n,93+5*n)]
                assert [p['address'] for p in points]==addresses
                for j,p in enumerate(points):
                    addr=addresses[j]
                    idx=addr-72
                    values=[int.from_bytes(raw[3+2*idx:5+2*idx]),sql[n,addr],p['raw'],int(ui[n-1][j])]
                    assert values==[addr]*4
                    chart.append('\t'.join(map(str,[n,p['metric'],addr,idx,*values])))
            (r.folder/'48.tsv').write_text('\n'.join(chart)+'\n',encoding='utf-8')
            assert [p['raw'] for p in b['reading']['points']]==[1,2]
            r.cycle(dict(C00=seal(bytes.fromhex('02030c000000000000000000020001'))))
            unchanged,swap=r.snap('B03','C-A',[3,52,2])
            assert unchanged['reading']==a['reading'] and swap['receivedAt']>b['receivedAt']
            assert [p['raw'] for p in swap['reading']['points']]==[2,1]
            for i,(v,old,protocol) in enumerate(WAVE,1):
                r.cycle(dict(C72=v))
                batch=r.snap('B04-'+str(v),'C-A',[3+i,52+48*i,2])[0]['reading']
                p=next(p for p in batch['points'] if p['address']==93)
                assert (p['raw'],p['legacyValue'],p['comparisonValue'])==(v,float(old),float(protocol))
                assert '单位待核' in p['source'] and p['value'] is None
        rows=r.api.call('devices/C-A/history?block=C72&loopNo=1&metric=fundamental')['items']
        assert [s['points'][0]['raw'] for s in rows]==[65535,32768,32767,1000,0,93]
        r.ui(name='B04-history',history='fundamental',ids=[s['sampleId'] for s in rows])



def faults(mode):
    # 每个坏包独占一笔，等待该笔最终裁决。四种结构故障及异常码均不得替换基准。
    with rig(mode,'B05',period=2300,timeout=620,guard=120,expiry=20000) as r:
        block,device,second,width=('C72','C-A','C00',48) if mode=='c' else ('S01','S-A','S14',1)
        with r.link():
            r.cycle({block:'normal'})
            base=r.snap('baseline',device,[1,width,1])[0]
            raw=normal('L1',block)
            timeline=[]
            for name,payload,reason in [
                    ('slave',normal('L1',block,'slave'),'WRONG_SLAVE'),
                    ('function',seal(bytes([raw[0],7])+raw[2:-2]),'WRONG_FUNCTION'),
                    ('short',raw[:-3],'SHORT_FRAME'),('crc',normal('L1',block,'crc'),'BAD_CRC'),
                    ('exception',normal('L1',block,'exception'),'EXCEPTION_2')]:
                start=now()
                r.cycle({block:payload},skip=[second] if name!='exception' and not (name=='crc' and mode=='c') else [])
                current=r.snap(name,device,[1,width,1])[0]
                assert current['reading']==base['reading'] and current['freshness']!='FRESH'
                assert int(r.query(f"SELECT COUNT(*) FROM acquisition_event WHERE reason='{reason}'"))>=1
                timeline.append([start,name,reason,current['sampleId'],current['receivedAt'],0])
            r.cycle({block:[raw,raw]})
            current=r.snap('duplicate',device,[2,width*2,1])[0]
            assert current['sampleId']!=base['sampleId']
            reasons=r.query("SELECT reason FROM acquisition_event WHERE reason IN ('ALREADY_ENDED','NO_REQUEST','ISOLATED')")
            assert reasons
            timeline.append([now(),'duplicate',reasons,current['sampleId'],current['receivedAt'],1])
            save(r.folder/'timeline.json',timeline)


def disconnect(mode):
    with rig(mode,'B08',period=3000,timeout=1450,guard=120,expiry=4200) as r:
        code,device,second,width=('C72','C-A','C00',48) if mode=='c' else ('S01','S-A','S14',1)
        timeline=[]
        def step(name,state,n):
            b=r.snap(name,device,[n,n*width,min(1,n)])[0]
            assert b['freshness']==state,(name,b['freshness'])
            timeline.append([now(),name,state,b['sampleId'],b['receivedAt'],b['reason']])
            return b
        with r.link():
            r.cycle({code:None},skip=[second])
            step('cold','UNKNOWN',0)
            r.cycle({code:'normal' if mode=='c' else 'nonzero'})
            before=step('online','FRESH',1)
        start=now()
        assert step('offline','LAST_KNOWN',1)['reading']==before['reading']
        wait_for(lambda:r.latest(device)[0]['freshness']=='STALE')
        step('expired','STALE',1)
        with r.link():
            wait_for(lambda:r.api.call('station')['brokerState']=='SUBSCRIBED')
            assert step('reconnected','STALE',1)['reading']==before['reading']
            zero=seal(bytes.fromhex('020382')+bytes(130)) if mode=='c' else frame(0)
            r.cycle({code:zero})
            recovered=step('zero','FRESH',2)
            assert all(p['raw']==0 for p in recovered['reading']['points'])
            save(r.folder/'timeline.json',dict(states=timeline,gapMs=recovered['receivedAt']-before['receivedAt'],
                                              recoveryMs=recovered['receivedAt']-start))


def records(r, marker):
    for line in r.log.read_text(encoding='utf-8').splitlines():
        if marker+' ' in line:
            yield dict(pair.split('=',1) for pair in line.split(marker+' ',1)[1].split())


def dual():
    with rig('sc','B07-U',dual=True,period=3100,timeout=850,guard=150,expiry=9000) as r:
        with r.link():
            for turn in range(2):
                received=[]
                for _ in range(6-turn):
                    topic,block,slave=r.receive()
                    bus='L2' if topic.endswith('b/down') else 'L1'
                    received.append((bus,block))
                    if turn and (bus,block)==('L1','S01'):
                        continue
                    r.reply(normal(bus,block,0 if block=='C72' else 'normal'))
                r.finished()
                assert ('L2','S14') in received and ('L1','C00') in received
                if not turn:
                    first=r.snap('baseline','S-A',[6,60,6])[0]
            a=r.snap('B07-A','S-A',[10,115,6])[0]
            b=r.snap('B07-B','S-B')[0]
            assert a['reading']==first['reading'] and a['lastResult']=='TIMEOUT'
            assert [v['reading']['points'][0]['raw'] for v in (a,b)]==[0,777]
        ends={d['request']:int(d['end']) for d in records(r,'BUS_END')}
        lines={bus:[(d['block'],int(d['start']),ends[d['request']]) for d in records(r,'BUS_BEGIN')
                    if d['bus']==bus] for bus in ['L1','L2']}
        for rows in lines.values():
            assert all(p[2]<=q[1] for p,q in zip(rows,rows[1:]))
        assert lines['L2'][-1][2]<lines['L1'][4][2]<lines['L1'][5][1]
        save(r.folder/'parallel.json',lines)
        r.ui(name='U01',race=b['sampleId'])
        r.ui(name='U02',loops=True)
        # 与 07 一致，只在一次性库复制真实整批。跨日两侧插入边界，午夜五笔使用相同毫秒。
        midnight=1797609600000
        for i,ms in enumerate([-2,-1,0,0,0,0,0,1],10):
            t=midnight+ms
            r.query(f"""START TRANSACTION; SET @id=UUID();
                SET @src=(SELECT sample_id FROM latest_block WHERE block_code='C72');
                INSERT INTO sample_batch SELECT @id,UUID(),run_id,bus_id,device_id,slave_addr,module,
                profile_version,block_code,{i},function_code,start_addr,word_count,{t},{t},raw_frame
                FROM sample_batch WHERE sample_id=@src;
                INSERT INTO sample_value SELECT @id,scope_no,metric_key,address,raw_uint16,rule_version,
                quality,profile_version,block_code FROM sample_value WHERE sample_id=@src;
                UPDATE latest_block SET sample_id=@id,block_seq={i} WHERE block_code='C72'; COMMIT""")
        ids=r.query(f"SELECT sample_id FROM sample_batch WHERE block_code='C72' AND received_at BETWEEN {midnight-1} AND {midnight} ORDER BY received_at DESC,block_seq DESC").split()
        assert len(ids)==6
        r.ui(name='U04',window=ids)
        r.ui(name='U03-network',failure='net')
        r.ui(name='U03-restored',recover=True)
        r.offline()
        try:
            r.ui(name='U03-mysql',failure='db')
        finally:
            r.resume()
        r.ui(name='U03-resumed',recover=True)
        r.ui(name='U05',logout=True)



def configure_load(folder,mode,count,query,extra):
    """负载配置只追加模拟设备，保留从站 2 给 C-A，避免改变已有地址语义。"""
    gateway='a' if mode=='sc' else 's'
    devices=[dict(id='S-A',module='smoke',slave=1,profile='SMOKE-V15-R1',loops=[])]
    if mode=='sc':
        devices.append(dict(id='C-A',module='current',slave=2,model='SIM-C6',profile='CURRENT-RAW-R1',loops=list(range(1,7))))
    for n in range(2,count+1):
        query(f"INSERT INTO device VALUES ('S-{n}','L1',{n+1},'smoke','模拟极早期{n}','SMOKE-V15-R1','GW1')")
        devices.append(dict(devices[0],id=f'S-{n}',slave=n+1))
    bus=dict(id='L1',gateway='sim-'+gateway,port=1,up=f'firetopic/sim-{gateway}/up',
             down=f'firetopic/sim-{gateway}/down',devices=devices)
    config=folder/'load.yml'
    save(config,dict(station=dict(buses=[bus])))
    extra.append('--spring.config.additional-location='+config.as_uri())


def load_test(count,mode):
    with rig(mode,'Q6-'+str(count),period=2300,timeout=700,guard=70,expiry=6500,smoke_count=count) as r:
        # 连续 4 轮后主动断开回环对端。恢复的第一轮独立计时，避免把主动停机算入正常周期。
        starts=[]
        refresh=[]
        def rounds(n):
            with r.link():
                for seq in range(n):
                    for i,expected in enumerate(r.plan):
                        _,block,slave=r.receive()
                        if i==0:
                            starts.append(now())
                        assert block==expected
                        base=normal('L1',block)
                        r.reply(seal(bytes([slave])+base[1:-2]))
                    r.finished()
                    blocks=r.latest('S-A')
                    data=r.ui(name='refresh-'+str(len(starts)),device='S-A',blocks=blocks,states=STATES)
                    refresh.append(data['refreshMs'])
        rounds(4)
        last=r.latest('S-A')[0]['receivedAt']
        dropped=now()
        rounds(1)
        recovered=r.latest('S-A')[0]['receivedAt']
        durations=[int(d['duration'])/1e6 for d in records(r,'BUS_COMMIT')]
        outcomes=[d['outcome'] for d in records(r,'BUS_END')]
        assert len(durations)==len(r.plan)*5==counts(r.query)[0]
        assert outcomes==['COMMITTED']*len(durations)
        result=dict(smoke=count,current=int(mode=='sc'),elapsedMs=now()-starts[0],
            cyclesMs=[b-a for a,b in zip(starts[:3],starts[1:4])],
            success=len(durations),timeouts=outcomes.count('TIMEOUT'),commitMs=durations,
            pageMs=refresh,restartToFirstSampleMs=recovered-dropped,gapMs=recovered-last)
        save(r.folder/'metrics.json',result)
        print({k:v for k,v in result.items() if k!='commitMs'},flush=True)



def isolation():
    """75/81 等长计划只在 RequestSlotTest.t04EqualLengths 运行。
    在打包站补做对应旧帧的端到端拒收。绝不把测试专用起点注册到正式读计划。
    """
    with rig('sc','B06',period=4800,timeout=750,guard=500,expiry=18000) as r:
        old=bytes.fromhex('02030c004b00007fff8000ffff002a76c4')
        with r.link():
            r.cycle(dict(C72='normal',C00='normal'))
            baseline=r.snap('baseline','C-A',[2,50,2])
            r.cycle(dict(C72=None),skip=['C00'])
            timeout_at=now()
            r.reply(old)
            time.sleep(.61)
            assert r.log.read_text(encoding='utf-8').count('BUS_BEGIN ')==r.sent
            r.reply(old)
            unchanged=r.snap('late','C-A',[2,50,2])
            assert [b['reading'] for b in unchanged]==[b['reading'] for b in baseline]
            r.cycle(dict(C72='normal'))
            result=r.snap('recovery','C-A',[3,98,2])
            assert result[0]['sampleId']!=baseline[0]['sampleId'] and result[1]['reading']==baseline[1]['reading']
            assert result[0]['reading']['points'][0]['raw']==75
            reasons=r.query('SELECT reason FROM acquisition_event').split()
            assert {'TIMEOUT','ISOLATED','NO_REQUEST'}<=set(reasons),reasons
            save(r.folder/'late.json',dict(timeoutObservedAt=timeout_at,events=reasons,late=r.frames[6]))


if __name__=='__main__':
    if not __debug__:
        raise RuntimeError('验收依赖断言，请勿使用 -O')
    OUT.mkdir()
    tests={'single':single,'B01':lambda:smoke('sc'),'S01':lambda:smoke('s'),
           'B02':lambda:current('sc'),'C02':lambda:current('c')}
    tests['dual']=dual
    for prefix,mode in [('B','sc'),('S','s'),('C','c')]:
        tests[prefix+'05']=lambda m=mode:faults(m)
        tests[prefix+'08']=lambda m=mode:disconnect(m)
    for count in [1,3,12]:
        tests['Q'+str(count)]=lambda n=count:load_test(n,'s')
    tests['Qmix']=lambda:load_test(3,'sc')
    tests['B06']=isolation
    results={}
    for key in sys.argv[1:] or tests:
        try:
            tests[key]()
            results[key]='PASS'
        except Exception:
            results[key]=traceback.format_exc()
        print(key,results[key],flush=True)
        save(OUT/'results.json',results)
    if set(results.values())!={'PASS'}:
        sys.exit(1)

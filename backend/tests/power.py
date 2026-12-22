"""C07 · 临时库、MQTT、站端接口与页面。仅使用模拟专线。"""
import json
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "simulator"))
from operations import station, pumping
from lab import ADMIN, ROOT, TARGET, mysql, wait_for
from broker import broker
from gateway import Gateway, TraceRecorder
from devices import DeviceRunner


def check(api, rack, trace):
    api.call('io/latest?module=smoke',status=401)
    api.call('io/bindings','PUT',{},401)
    assert api.login()['peripheralsEnabled']

    def latest(module='smoke'):
        return {r['type']: r for r in api.call('peripherals?module='+module)}

    def sample(key):
        return latest()[key]['batch']

    wait_for(lambda: all(r['batch'] and r['batch']['seq']>=3 for r in latest().values()))
    reads = [r for r in trace.rows if r['event']=='down' and r.get('device') in rack.states]
    rounds = [[r['hex'] for r in reads if r['device']==key][:3] for key in rack.states]
    assert all(len(set(x))==1 and len(x)==3 for x in rounds)
    assert [x[0][:12] for x in rounds] == ['02030000000e','010300000011','010100000004']
    ac = sample('ac')
    assert ac['values']['voltage']==228.3 and ac['comparisons']['energy']['legacy']==256
    assert ac['comparisons']['energy']['unsigned']==65536 and ac['comparisons']['forward']['legacy']==-32768
    assert sample('dc')['values']['peak']==8.09
    assert sample('io')['words']==[0,0,1,0]
    io = api.call('io/latest?module=current')['batch']
    assert io['channels'][0]==dict(number=1,coil=0,coilAt=io['receivedAt'],input=None,inputAt=None,feedback=None,feedbackAt=None)
    api.call('reports/meters?type=io',status=400)
    api.call('reports/meters?type=dc&from=3&to=3',status=400)
    api.call('reports/meters?type=dc&order=invalid',status=400)
    api.call('devices/S-A/io?loop=1',status=400)
    api.call('peripherals?module=invalid',status=400)
    args = dict(networkRevision=api.call('network')['revision'], revision=0, channel=1, signal='alarm',
                targets=[dict(deviceId='S-A',loop=0),dict(deviceId='C-A',loop=3)])
    api.call('io/bindings/preview','POST',args)
    assert not api.call('io/bindings')['links']
    saved = api.call('io/bindings','PUT',args)
    assert api.call('io/bindings')==saved
    api.call('io/bindings','PUT',args,409)
    api.call('io/bindings/preview','POST',dict(args,revision=1,channel=2),409)
    api.call('io/bindings/preview','POST',dict(args,revision=1,targets=args['targets']*2),409)
    assert not api.call('devices/C-A/io?loop=2')['links']
    for device in ['S-A/io','C-A/io?loop=3']:
        obj = api.call('devices/'+device)
        assert obj['links'][0]['channel']==1 and obj['io']['batch']['words'][0]==0
    rack.states.update(ac='low',dc='low')
    wait_for(lambda: all(sample(k)['lowCount']>=5 for k in ['ac','dc']))
    for key, threshold in [('ac',2),('dc',4)]:
        alarm = latest()[key]['alarm']
        assert alarm['trigger']['lowCount']==threshold and alarm['trigger']['beforeCount']==threshold-1
        assert api.call('meters/alarms/history?type='+key)['total']==1
    rack.states['ac']='offline'
    wait_for(lambda: latest()['ac']['quality']=='TIMEOUT')
    before = latest()['ac']
    assert before['alarm'] and latest()['dc']['quality']=='FRESH'
    for mask in [1,2,4,8,0]:
        rack.mask = mask
        wait_for(lambda: sample('io')['words']==[(mask>>i)&1 for i in range(4)])
    rack.states['io']='offline'
    wait_for(lambda: latest()['io']['quality']=='TIMEOUT')
    assert sample('io')['words']==[0]*4
    assert sample('ac')==before['batch']
    shared = latest('current')['ac']
    assert shared['batch']==before['batch'] and shared['alarm']==before['alarm']
    page = api.call('reports/meters?type=ac&limit=2&order=asc')
    next_page = api.call('reports/meters?type=ac&limit=2&order=asc&page=2&ceiling='+str(page['ceiling']))
    assert page['total']==next_page['total'] and page['items'][-1]['seq'] < next_page['items'][0]['seq']
    row = page['items'][0]
    snap = api.call(f"reports/meters?type=ac&from={row['receivedAt']}&to={row['receivedAt']+1}")
    assert snap['items']==[row]
    aid = before['alarm']['alarmId']
    confirmed = api.call('meters/ac/alarms/confirm','POST',dict(alarmId=aid))
    assert confirmed['confirmedAt'] and latest('current')['ac']['alarm']==confirmed
    assert api.call('meters/ac/alarms/confirm','POST',dict(alarmId=aid))==confirmed
    api.call('meters/dc/alarms/confirm','POST',dict(alarmId=aid),404)
    assert api.call('reports/meters?type=ac&limit=1')['items'][0]==sample('ac')
    api.call('peripherals/dc','PUT',dict(revision=0,view='off',module='smoke'))
    assert latest()['dc']['batch'] is None and latest('current')['dc']['batch']
    api.call('peripherals/dc','PUT',dict(revision=1,view='bound',module='smoke'))
    rack.states.update(io='normal',ac='normal',dc='normal')
    wait_for(lambda: all(r['quality']=='FRESH' and not r['alarm'] for r in latest().values()))
    event = api.call('meters/alarms/history?type=ac')['items'][0]
    assert event['confirmedAt'] and event['recoveredAt']
    if '--ui' in sys.argv:
        subprocess.run(['node','tests/power-ui.mjs'],input=json.dumps(dict(port=api.port,password=ADMIN)),
                       text=True,check=True,timeout=100)
    writes = [r for r in trace.rows if r['event']=='down' and r.get('device') in rack.states and r['function'] not in (1,3)]
    assert not writes
    counts = {}
    for k in ('dc','ac'):
        batches = api.call('reports/meters?type='+k+'&limit=100&order=asc')['items']
        counts[k] = [[b['seq'],b['beforeCount'],b['lowCount'],b['opened'],b['interruption']] for b in batches]
    evidence = dict(counts=counts,rounds=list(zip(*rounds)), shared=before['batch']['sampleId'], links=saved['links'],
                    event=event, coils=sample('io'), writes=len(writes))
    (TARGET/'power-c07.json').write_text(json.dumps(evidence,indent=2),encoding='utf-8')
    print('PASS C07 双模块、双字对照、独立低压、失联、确认、恢复、绑定、四路读回、写帧 0',flush=True)


if __name__=='__main__':
    runner = DeviceRunner()
    trace = TraceRecorder(TARGET/'power-mqtt.jsonl')
    with mysql() as (db,sql), broker() as (port,_), Gateway(port,'LIVE',trace,runner=runner) as gw:
        sql('USE firestation_sim_sc;\n'+(ROOT/'db/03-line2.sql').read_text(encoding='utf-8'))
        with pumping(gw):
            with station(db,port) as api:
                check(api,runner.peripherals,trace)
                runner.peripherals.states['dc']='low'
                wait_for(lambda: api.call('reports/meters?type=dc&limit=1')['items'][0]['lowCount']>=1)
                runner.peripherals.states['dc']='offline'
                wait_for(lambda: api.call('peripherals?module=current')[0]['quality']=='TIMEOUT')
                last = api.call('reports/meters?type=dc&limit=1')['items'][0]
            runner.peripherals.states['dc']='low'
            with station(db,port) as api:
                api.login()
                batch = wait_for(lambda: next((b for b in api.call('reports/meters?type=dc')['items']
                                               if b['seq']==last['seq']+1),None))
                assert batch['beforeCount']==last['lowCount'] and 'RESTART' in batch['interruption']
                assert api.call('io/bindings')['links']
                print('PASS 同库重启保持计数、中断与绑定')
